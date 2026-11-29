# shellcheck shell=bash
# scripts/lib/evidence-metrics.sh -- the CloudWatch get-metric-data query list that
# scripts/archive-evidence.sh exports. Owner: infra-engineer. Sourced, never executed; covered by
# scripts/tests/test-scripts.sh.
#
# Phase 14 retrieval repair, step 5: the query list used to be an inline jq program in one
# single-quoted bash string that itself contained single quotes (SEARCH('...')). Bash ended the
# quoting at the first of them and expanded jq's `$p` as a shell variable, so archive-evidence.sh
# failed with "p: unbound variable" under set -u whenever metrics were collected. The three SEARCH
# expressions are now built with printf and handed to jq with --arg; the jq program below contains
# no single quote, so bash expands nothing inside it.

# sc_alb_search METRIC STAT PREFIX -- one CloudWatch SEARCH expression over the ALBs whose metric
# dimensions contain PREFIX.
sc_alb_search() {
  printf "SEARCH('{AWS/ApplicationELB,LoadBalancer} MetricName=\"%s\" %s', '%s', 60)" "$1" "$3" "$2"
}

# sc_metric_queries CLUSTER QUEUE DLQ PREFIX -- prints the MetricDataQueries JSON array (ECS CPU,
# memory and running tasks per service; SQS jobs and dead-letter depth; ALB requests, target 5xx
# and p95 latency). Returns 2 if PREFIX holds a quote or a backslash, which would break the SEARCH
# syntax (the Terraform name prefix is lower case letters, digits and hyphens).
sc_metric_queries() {
  local cluster=$1 queue=$2 dlq=$3 prefix=$4
  case $prefix in
    *\'* | *\"* | *\\*)
      sc_err "name prefix '${prefix}' contains a quote or a backslash; cannot build the ALB SEARCH expressions"
      return 2
      ;;
  esac
  jq -n --arg c "$cluster" --arg q "$queue" --arg d "$dlq" \
    --arg xreq "$(sc_alb_search RequestCount Sum "$prefix")" \
    --arg x5xx "$(sc_alb_search HTTPCode_Target_5XX_Count Sum "$prefix")" \
    --arg xp95 "$(sc_alb_search TargetResponseTime p95 "$prefix")" '
    def svc_metrics($s; $i):
      [{Id: ("cpu" + $i), Label: ($s + " CPUUtilization"), MetricStat: {Metric: {Namespace: "AWS/ECS", MetricName: "CPUUtilization",
         Dimensions: [{Name: "ClusterName", Value: $c}, {Name: "ServiceName", Value: $s}]}, Period: 60, Stat: "Average"}},
       {Id: ("mem" + $i), Label: ($s + " MemoryUtilization"), MetricStat: {Metric: {Namespace: "AWS/ECS", MetricName: "MemoryUtilization",
         Dimensions: [{Name: "ClusterName", Value: $c}, {Name: "ServiceName", Value: $s}]}, Period: 60, Stat: "Average"}},
       {Id: ("run" + $i), Label: ($s + " RunningTaskCount"), MetricStat: {Metric: {Namespace: "ECS/ContainerInsights", MetricName: "RunningTaskCount",
         Dimensions: [{Name: "ClusterName", Value: $c}, {Name: "ServiceName", Value: $s}]}, Period: 60, Stat: "Average"}}];
    svc_metrics("query-api"; "qa") + svc_metrics("evidence-graph-api"; "eg") + svc_metrics("job-worker"; "jw") +
    [{Id: "sqsdepth", Label: "jobs queue visible", MetricStat: {Metric: {Namespace: "AWS/SQS", MetricName: "ApproximateNumberOfMessagesVisible",
       Dimensions: [{Name: "QueueName", Value: $q}]}, Period: 60, Stat: "Maximum"}},
     {Id: "dlqdepth", Label: "dead-letter queue visible", MetricStat: {Metric: {Namespace: "AWS/SQS", MetricName: "ApproximateNumberOfMessagesVisible",
       Dimensions: [{Name: "QueueName", Value: $d}]}, Period: 60, Stat: "Maximum"}},
     {Id: "albreq", Label: "ALB RequestCount", Expression: $xreq},
     {Id: "alb5xx", Label: "ALB target 5XX", Expression: $x5xx},
     {Id: "albp95", Label: "ALB TargetResponseTime p95", Expression: $xp95}]'
}
