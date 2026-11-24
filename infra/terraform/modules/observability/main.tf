# Observability: log-derived metrics, one CloudWatch dashboard, alarms, an alarm topic, and the
# budget behind its switch.
#
# Log-derived metrics come from the services' structured JSON logs (one object per line with ts,
# level, service, event, traceId; modules/services http/Observability.scala):
#   - event "workflow" (query-api, job-worker; WorkflowEngine.scala): abstained (boolean),
#     abstentionReasons, verifiedClaims, labelledClaims, removedClaims (counts), latencyMs.
#     Verification status mapping: VERIFIED = verifiedClaims, PARTIALLY_SUPPORTED = labelledClaims,
#     UNSUPPORTED and CONFLICTING = removedClaims (removed from the answer).
#   - event "workflow-failed" and "workflow-exception": workflow failures.
#   - event "llm-disabled": the LLM provider could not be built (for example a missing key).
#   - event "request" (all services; ServiceServer.scala): method, route, status, latencyMs.
# LLM call and token counts are NOT in the logs: the services expose them only in GET /metrics
# (llm.calls, llm.inputTokens, llm.outputTokens) and in the per-process spend ledger. No metric
# filter is defined for them; a per-call log event is a service-engineer change (see the step 2
# report).

locals {
  workflow_filters = {
    WorkflowAnswers  = { pattern = "{ $.event = \"workflow\" }", value = "1" }
    Abstentions      = { pattern = "{ ($.event = \"workflow\") && ($.abstained IS TRUE) }", value = "1" }
    VerifiedClaims   = { pattern = "{ $.event = \"workflow\" }", value = "$.verifiedClaims" }
    LabelledClaims   = { pattern = "{ $.event = \"workflow\" }", value = "$.labelledClaims" }
    RemovedClaims    = { pattern = "{ $.event = \"workflow\" }", value = "$.removedClaims" }
    WorkflowFailures = { pattern = "{ ($.event = \"workflow-failed\") || ($.event = \"workflow-exception\") }", value = "1" }
    LlmDisabled      = { pattern = "{ $.event = \"llm-disabled\" }", value = "1" }
  }

  request_filters = {
    Requests5xx = { pattern = "{ ($.event = \"request\") && ($.status >= 500) }", value = "1" }
  }

  metric_filters = merge(
    { for pair in setproduct(var.workflow_services, keys(local.workflow_filters)) :
      "${pair[0]}-${pair[1]}" => merge(local.workflow_filters[pair[1]], { service = pair[0], metric = pair[1] })
    },
    { for pair in setproduct(var.service_names, keys(local.request_filters)) :
      "${pair[0]}-${pair[1]}" => merge(local.request_filters[pair[1]], { service = pair[0], metric = pair[1] })
    },
  )
}

resource "aws_cloudwatch_log_metric_filter" "this" {
  for_each = local.metric_filters

  name           = "${var.name_prefix}-${each.key}"
  log_group_name = var.log_group_names[each.value.service]
  pattern        = each.value.pattern

  metric_transformation {
    name       = each.value.metric
    namespace  = var.metric_namespace
    value      = each.value.value
    unit       = "Count"
    dimensions = { Service = "$.service" }
  }
}

# ------------------------------------------------------------------------------------------------
# Alarm topic. Not encrypted: CloudWatch alarms cannot publish to a topic encrypted with the
# AWS-managed aws/sns key, and customer-managed keys are excluded by the fixed facts. Alarm
# notifications carry alarm names and metric values only, never secrets or request data.
# ------------------------------------------------------------------------------------------------

resource "aws_sns_topic" "alarms" {
  name = "${var.name_prefix}-alarms"

  tags = { Name = "${var.name_prefix}-alarms" }
}

resource "aws_sns_topic_subscription" "alarm_email" {
  for_each = toset(var.alert_email_addresses)

  topic_arn = aws_sns_topic.alarms.arn
  protocol  = "email"
  endpoint  = each.value
}

# ------------------------------------------------------------------------------------------------
# Alarms
# ------------------------------------------------------------------------------------------------

resource "aws_cloudwatch_metric_alarm" "alb_5xx_rate" {
  alarm_name          = "${var.name_prefix}-alb-5xx-rate"
  alarm_description   = "ALB 5xx responses (target and ELB) above ${var.alarm_5xx_rate_percent} % of requests in 2 of 3 minutes (evaluated when at least ${var.alarm_5xx_min_requests} requests per minute)."
  comparison_operator = "GreaterThanThreshold"
  threshold           = var.alarm_5xx_rate_percent
  evaluation_periods  = 3
  datapoints_to_alarm = 2
  treat_missing_data  = "notBreaching"
  alarm_actions       = [aws_sns_topic.alarms.arn]
  ok_actions          = [aws_sns_topic.alarms.arn]

  metric_query {
    id          = "rate"
    expression  = "IF(requests >= ${var.alarm_5xx_min_requests}, 100 * (FILL(target5xx, 0) + FILL(elb5xx, 0)) / requests, 0)"
    label       = "5xx rate (%)"
    return_data = true
  }

  metric_query {
    id = "requests"
    metric {
      namespace   = "AWS/ApplicationELB"
      metric_name = "RequestCount"
      dimensions  = { LoadBalancer = var.alb_arn_suffix }
      period      = 60
      stat        = "Sum"
    }
  }

  metric_query {
    id = "target5xx"
    metric {
      namespace   = "AWS/ApplicationELB"
      metric_name = "HTTPCode_Target_5XX_Count"
      dimensions  = { LoadBalancer = var.alb_arn_suffix }
      period      = 60
      stat        = "Sum"
    }
  }

  metric_query {
    id = "elb5xx"
    metric {
      namespace   = "AWS/ApplicationELB"
      metric_name = "HTTPCode_ELB_5XX_Count"
      dimensions  = { LoadBalancer = var.alb_arn_suffix }
      period      = 60
      stat        = "Sum"
    }
  }

  tags = { Name = "${var.name_prefix}-alb-5xx-rate" }
}

resource "aws_cloudwatch_metric_alarm" "dlq_depth" {
  alarm_name          = "${var.name_prefix}-jobs-dlq-depth"
  alarm_description   = "At least one message is in the jobs dead-letter queue."
  namespace           = "AWS/SQS"
  metric_name         = "ApproximateNumberOfMessagesVisible"
  dimensions          = { QueueName = var.jobs_dlq_name }
  statistic           = "Maximum"
  period              = 60
  evaluation_periods  = 1
  comparison_operator = "GreaterThanThreshold"
  threshold           = 0
  treat_missing_data  = "notBreaching"
  alarm_actions       = [aws_sns_topic.alarms.arn]
  ok_actions          = [aws_sns_topic.alarms.arn]

  tags = { Name = "${var.name_prefix}-jobs-dlq-depth" }
}

resource "aws_cloudwatch_metric_alarm" "running_below_desired" {
  for_each = toset(var.service_names)

  alarm_name          = "${var.name_prefix}-${each.key}-running-below-desired"
  alarm_description   = "${each.key}: running task count below the desired count for 5 consecutive minutes (deployments and scale-out normally converge sooner)."
  comparison_operator = "GreaterThanThreshold"
  threshold           = 0
  evaluation_periods  = 5
  datapoints_to_alarm = 5
  treat_missing_data  = "notBreaching"
  alarm_actions       = [aws_sns_topic.alarms.arn]
  ok_actions          = [aws_sns_topic.alarms.arn]

  metric_query {
    id          = "gap"
    expression  = "desired - running"
    label       = "desired minus running tasks"
    return_data = true
  }

  metric_query {
    id = "desired"
    metric {
      namespace   = "ECS/ContainerInsights"
      metric_name = "DesiredTaskCount"
      dimensions  = { ClusterName = var.cluster_name, ServiceName = each.key }
      period      = 60
      stat        = "Maximum"
    }
  }

  metric_query {
    id = "running"
    metric {
      namespace   = "ECS/ContainerInsights"
      metric_name = "RunningTaskCount"
      dimensions  = { ClusterName = var.cluster_name, ServiceName = each.key }
      period      = 60
      stat        = "Minimum"
    }
  }

  tags = { Name = "${var.name_prefix}-${each.key}-running-below-desired", Service = each.key }
}

# ------------------------------------------------------------------------------------------------
# Budget (behind budgets_enabled; the human enables it only if the Budgets API works for the
# account). Account-wide monthly cost budget; e-mail notifications at each actual-spend threshold
# and at a forecast above the limit.
# ------------------------------------------------------------------------------------------------

resource "aws_budgets_budget" "monthly" {
  count = var.budgets_enabled ? 1 : 0

  name         = "${var.name_prefix}-monthly"
  budget_type  = "COST"
  limit_amount = format("%.2f", var.budget_limit_usd)
  limit_unit   = "USD"
  time_unit    = "MONTHLY"

  dynamic "notification" {
    for_each = toset([for t in var.budget_alert_thresholds_usd : tostring(t)])
    content {
      comparison_operator        = "GREATER_THAN"
      notification_type          = "ACTUAL"
      threshold                  = tonumber(notification.value)
      threshold_type             = "ABSOLUTE_VALUE"
      subscriber_email_addresses = var.alert_email_addresses
    }
  }

  notification {
    comparison_operator        = "GREATER_THAN"
    notification_type          = "FORECASTED"
    threshold                  = 100
    threshold_type             = "PERCENTAGE"
    subscriber_email_addresses = var.alert_email_addresses
  }

  tags = { Name = "${var.name_prefix}-monthly" }
}

# ------------------------------------------------------------------------------------------------
# Dashboard
# ------------------------------------------------------------------------------------------------

locals {
  alb = var.alb_arn_suffix
  tgs = var.target_group_arn_suffixes

  emr_search = { for m in ["IsIdle", "AppsRunning", "AppsPending", "YARNMemoryAvailablePercentage", "ContainerPending", "HDFSUtilization"] :
    m => "SEARCH('{AWS/ElasticMapReduce,JobFlowId} MetricName=\"${m}\"', 'Average', 300)"
  }

  widget_defs = [
    {
      title   = "ECS CPU utilization (%) per service"
      metrics = [for s in var.service_names : ["AWS/ECS", "CPUUtilization", "ClusterName", var.cluster_name, "ServiceName", s, { label = s, stat = "Average" }]]
    },
    {
      title   = "ECS memory utilization (%) per service"
      metrics = [for s in var.service_names : ["AWS/ECS", "MemoryUtilization", "ClusterName", var.cluster_name, "ServiceName", s, { label = s, stat = "Average" }]]
    },
    {
      title = "ECS running and desired task count per service"
      metrics = concat(
        [for s in var.service_names : ["ECS/ContainerInsights", "RunningTaskCount", "ClusterName", var.cluster_name, "ServiceName", s, { label = "${s} running", stat = "Average" }]],
        [for s in var.service_names : ["ECS/ContainerInsights", "DesiredTaskCount", "ClusterName", var.cluster_name, "ServiceName", s, { label = "${s} desired", stat = "Average" }]],
      )
    },
    {
      title = "ALB request count (total and per target)"
      metrics = concat(
        [["AWS/ApplicationELB", "RequestCount", "LoadBalancer", local.alb, { label = "total", stat = "Sum" }]],
        [for s, tg in local.tgs : ["AWS/ApplicationELB", "RequestCountPerTarget", "TargetGroup", tg, "LoadBalancer", local.alb, { label = "${s} per target", stat = "Sum" }]],
      )
    },
    {
      title = "ALB target response time p50 / p95 / p99 (s)"
      metrics = [for p in ["p50", "p95", "p99"] :
        ["AWS/ApplicationELB", "TargetResponseTime", "LoadBalancer", local.alb, { label = p, stat = p }]
      ]
    },
    {
      title = "ALB 5xx (target and ELB) and healthy targets"
      metrics = concat(
        [
          ["AWS/ApplicationELB", "HTTPCode_Target_5XX_Count", "LoadBalancer", local.alb, { label = "target 5xx", stat = "Sum" }],
          ["AWS/ApplicationELB", "HTTPCode_ELB_5XX_Count", "LoadBalancer", local.alb, { label = "ELB 5xx", stat = "Sum" }],
        ],
        [for s, tg in local.tgs : ["AWS/ApplicationELB", "HealthyHostCount", "TargetGroup", tg, "LoadBalancer", local.alb, { label = "${s} healthy", stat = "Minimum" }]],
      )
    },
    {
      title = "SQS jobs queue depth, oldest message age (s), and DLQ depth"
      metrics = [
        ["AWS/SQS", "ApproximateNumberOfMessagesVisible", "QueueName", var.jobs_queue_name, { label = "jobs visible", stat = "Maximum" }],
        ["AWS/SQS", "ApproximateNumberOfMessagesNotVisible", "QueueName", var.jobs_queue_name, { label = "jobs in flight", stat = "Maximum" }],
        ["AWS/SQS", "ApproximateAgeOfOldestMessage", "QueueName", var.jobs_queue_name, { label = "oldest message age (s)", stat = "Maximum", yAxis = "right" }],
        ["AWS/SQS", "ApproximateNumberOfMessagesVisible", "QueueName", var.jobs_dlq_name, { label = "DLQ visible", stat = "Maximum" }],
      ]
    },
    {
      title = "DynamoDB consumed read and write capacity units"
      metrics = concat(
        [for k, t in var.dynamodb_table_names : ["AWS/DynamoDB", "ConsumedReadCapacityUnits", "TableName", t, { label = "${k} read", stat = "Sum" }]],
        [for k, t in var.dynamodb_table_names : ["AWS/DynamoDB", "ConsumedWriteCapacityUnits", "TableName", t, { label = "${k} write", stat = "Sum" }]],
      )
    },
    {
      title = "DynamoDB read and write throttle events"
      metrics = concat(
        [for k, t in var.dynamodb_table_names : ["AWS/DynamoDB", "ReadThrottleEvents", "TableName", t, { label = "${k} read throttles", stat = "Sum" }]],
        [for k, t in var.dynamodb_table_names : ["AWS/DynamoDB", "WriteThrottleEvents", "TableName", t, { label = "${k} write throttles", stat = "Sum" }]],
      )
    },
    {
      title = "Neptune CPU (%) and CPU credit balance"
      metrics = [
        ["AWS/Neptune", "CPUUtilization", "DBClusterIdentifier", var.neptune_cluster_identifier, { label = "CPU %", stat = "Average" }],
        ["AWS/Neptune", "CPUCreditBalance", "DBClusterIdentifier", var.neptune_cluster_identifier, { label = "CPU credits", stat = "Minimum", yAxis = "right" }],
      ]
    },
    {
      title = "Neptune queries: requests/s, errors/s, pending requests"
      metrics = [
        ["AWS/Neptune", "TotalRequestsPerSec", "DBClusterIdentifier", var.neptune_cluster_identifier, { label = "requests/s", stat = "Average" }],
        ["AWS/Neptune", "TotalClientErrorsPerSec", "DBClusterIdentifier", var.neptune_cluster_identifier, { label = "client errors/s", stat = "Average" }],
        ["AWS/Neptune", "TotalServerErrorsPerSec", "DBClusterIdentifier", var.neptune_cluster_identifier, { label = "server errors/s", stat = "Average" }],
        ["AWS/Neptune", "MainRequestQueuePendingRequests", "DBClusterIdentifier", var.neptune_cluster_identifier, { label = "pending", stat = "Maximum", yAxis = "right" }],
      ]
    },
    {
      title   = "EMR transient cluster (shown only while a cluster exists)"
      metrics = [for i, m in keys(local.emr_search) : [{ expression = local.emr_search[m], id = "emr${i}", label = m }]]
    },
    {
      title = "Workflow answers, abstentions, failures, LLM disabled (from logs)"
      metrics = concat([for s in var.workflow_services : [
        for m in ["WorkflowAnswers", "Abstentions", "WorkflowFailures", "LlmDisabled"] :
        [var.metric_namespace, m, "Service", s, { label = "${s} ${m}", stat = "Sum" }]
      ]]...)
    },
    {
      title = "Claims by verification status (from logs): verified, labelled, removed"
      metrics = concat([for s in var.workflow_services : [
        for m in ["VerifiedClaims", "LabelledClaims", "RemovedClaims"] :
        [var.metric_namespace, m, "Service", s, { label = "${s} ${m}", stat = "Sum" }]
      ]]...)
    },
    {
      title   = "Service 5xx responses (from logs)"
      metrics = [for s in var.service_names : [var.metric_namespace, "Requests5xx", "Service", s, { label = s, stat = "Sum" }]]
    },
  ]

  # The two log-metric widgets join per-service row lists with concat(...) instead of flatten(),
  # because flatten() would also flatten each metric row.

  metric_widgets = [for i, w in local.widget_defs : {
    type   = "metric"
    x      = (i % 2) * 12
    y      = 2 + floor(i / 2) * 6
    width  = 12
    height = 6
    properties = {
      title   = w.title
      region  = var.region
      view    = "timeSeries"
      stacked = false
      period  = 60
      metrics = w.metrics
    }
  }]

  header_widget = {
    type   = "text"
    x      = 0
    y      = 0
    width  = 24
    height = 2
    properties = {
      markdown = "## ${var.name_prefix}\nECS Fargate services, ALB, SQS jobs queue, DynamoDB, Neptune, transient EMR. Elasticity subject: evidence-graph-api. Log-derived metrics in namespace `${var.metric_namespace}`. LLM calls and tokens are in each service's GET /metrics (not in logs)."
    }
  }

  alarm_widget = {
    type   = "alarm"
    x      = 0
    y      = 2 + ceil(length(local.widget_defs) / 2) * 6
    width  = 24
    height = 4
    properties = {
      title = "Alarms"
      alarms = concat(
        [aws_cloudwatch_metric_alarm.alb_5xx_rate.arn, aws_cloudwatch_metric_alarm.dlq_depth.arn],
        [for a in aws_cloudwatch_metric_alarm.running_below_desired : a.arn],
      )
    }
  }
}

resource "aws_cloudwatch_dashboard" "this" {
  dashboard_name = var.name_prefix
  dashboard_body = jsonencode({
    widgets = concat([local.header_widget], local.metric_widgets, [local.alarm_widget])
  })
}
