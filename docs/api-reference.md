# ScholarChain REST route reference

Owner: `documentation-engineer`. Date: 2026-11-29. Sources: `modules/services/src/main/scala/scholarchain/services/app/Routes.scala`,
`modules/services/src/main/scala/scholarchain/services/http/ServiceServer.scala`, `modules/core/src/main/scala/scholarchain/core/api/ApiErrors.scala`,
`modules/services/src/main/scala/scholarchain/services/app/GraphProbeService.scala`, the request and response contracts in `modules/core/src/main/scala/scholarchain/core/api/`,
and the course spec section "REST API contract" in `docs/course-spec.md`. The deployed API is not available (torn down 2026-11-29 20:36 CST);
the local start commands are in the README, "Starting the three services locally".

Every response carries `X-Trace-Id` and `X-Request-Id`. Every route except `/healthz` and `/readyz` needs `Authorization: Bearer <token>`.
The token comes from the environment variable `SCHOLARCHAIN_API_TOKEN`; this file never shows a value.

## Services and routes

| Service | Port | Method and path | Purpose | Auth |
|---|---|---|---|---|
| query-api | 8080 | `POST /v1/query` | submit a collaboration question; header `Idempotency-Key` required; modes `sync` or `async` | token |
| query-api | 8080 | `GET /v1/jobs/{jobId}` | job state | token |
| query-api | 8080 | `GET /v1/jobs/{jobId}/result` | job result (409 `JOB_NOT_FINISHED` until done) | token |
| query-api | 8080 | `GET /v1/explain/{queryId}` | `explain-view-v2`: plan, templates, evidence IDs, versions, removed and labelled claims | token |
| query-api | 8080 | `GET /v1/queries/{queryId}/evidence` | evidence bundle of a query | token |
| query-api | 8080 | `GET /v1/query/graph-probe?researcherId=<id>[&windowId=<id>]` | operator probe: runs the graph read templates once and reports `name`, `ok`, `rows`, `latencyMs`, `errorClass`, `allOk` per read (added in the Phase 14 retrieval repair) | token |
| evidence-graph-api | 8081 | `GET /v1/evidence/{evidenceId}?queryId=<id>` | one evidence record (evidence is stored per query, so `queryId` is required) | token |
| evidence-graph-api | 8081 | `GET /v1/graph/nodes/{nodeId}` | one node | token |
| evidence-graph-api | 8081 | `GET /v1/graph/nodes/{nodeId}/neighbors?depth=1..3&limit=<n>&edgeTypes=<types>` | `neighbors-page-v1`; `depth=4` returns 400 `INVALID_FIELD` | token |
| job-worker | 8082 | none (consumes the job queue) | runs the workflow for queued jobs | health routes only |
| all three | | `GET /healthz`, `GET /readyz` | liveness and readiness; status words only | none |
| all three | | `GET /metrics` | counters and latency snapshot | token |

Through the ALB the paths are routed as in the table of `infra/terraform/README.md` ("Compute and ingress"): `/v1/query*`, `/v1/jobs*`,
`/v1/explain*`, `/v1/queries*` go to query-api; `/v1/evidence*` and `/v1/graph*` go to evidence-graph-api; anything else is a fixed 404.

## Query request (summary)

`POST /v1/query` accepts a JSON body no larger than 65,536 bytes. A natural-language `question` is planned by the LLM planner. A request
with a `structured` section (operations such as `DIRECT_COAUTHORS`, `researcherNames`, `windowId`, `k`) skips the planner call. `"dryRun": true`
makes no LLM call. Example (placeholders only):

```text
curl -s https://<ALB DNS name>/v1/query -k -X POST \
  -H "Authorization: Bearer $SCHOLARCHAIN_API_TOKEN" -H "Content-Type: application/json" -H "Idempotency-Key: <unique key>" \
  -d '{"question":"Who are Eric Anterrieu most frequent coauthors?","mode":"async","dryRun":true,
       "structured":{"operations":["DIRECT_COAUTHORS"],"researcherNames":["Eric Anterrieu"],"windowId":"all-years","k":5}}'
```

The ALB certificate was self-signed, so the AWS examples need `-k`. Local examples use `http://127.0.0.1:8080`.

Behaviour recorded in the evidence:

- A synchronous request not finished before the synchronous deadline returns HTTP 202 and is completed as a job (window 2: d01 returned 202, then an answer).
- The same `Idempotency-Key` and body returns the stored response with a replay marker; a different body with the same key returns 409 `IDEMPOTENCY_CONFLICT`
  (window-2 smoke test: repeat 202/200, conflicting repeat 409, no token 401; `docs/agent-runs/phase-14/human-gate.md`).
- The answer (`answer-response-v2`) holds verified claims, each with evidence IDs, claims labelled `PARTIALLY_SUPPORTED`, and a typed abstention reason when
  nothing can be supported (for example `AMBIGUOUS_NAME` with candidates, `INVALID_LLM_OUTPUT`, `EMPTY_EVIDENCE`, `RETRIEVAL_STAGE_FAILED`). Claims the verifier
  cannot support are removed and listed in the explain view.

## Error model

Body (`api-error-v1`): `{"error": "<CODE>", "message": "...", "traceId": "...", "retryable": true|false}`. Codes and statuses, from `ApiErrors.scala`:

| HTTP | Codes (retryable codes marked R) |
|---|---|
| 400 | `MALFORMED_REQUEST`, `INVALID_FIELD`, `REQUEST_TOO_LARGE` |
| 401 | `UNAUTHENTICATED` |
| 403 | `FORBIDDEN` |
| 404 | `NOT_FOUND` |
| 409 | `IDEMPOTENCY_CONFLICT`, `IDEMPOTENCY_IN_PROGRESS`, `JOB_NOT_FINISHED`, `INCOMPATIBLE_STATE` |
| 422 | `UNSUPPORTED_CONSTRAINT`, `UNSUPPORTED_RETRIEVAL_MODE` |
| 429 | `RATE_LIMITED` (R), `LLM_BUDGET_EXCEEDED` (R) |
| 500 | `INTERNAL` |
| 502 | `DOWNSTREAM_FAILURE` (R) |
| 503 | `NOT_READY` (R), `CIRCUIT_OPEN` (R) |
| 504 | `WORKFLOW_TIMEOUT` (R), `DOWNSTREAM_TIMEOUT` (R) |

Deviations from `docs/course-spec.md`, recorded as facts:

- The spec lists `GET /v1/graph/nodes/{nodeId}/neighbors`, `GET /v1/evidence/{evidenceId}`, `GET /v1/jobs/{jobId}` and `GET /v1/explain/{queryId}`. This repository adds
  `GET /v1/jobs/{jobId}/result`, `GET /v1/queries/{queryId}/evidence`, `GET /v1/graph/nodes/{nodeId}` and `GET /v1/query/graph-probe`.
- The evidence route needs `?queryId=` (known deviation, Phase 10 step 4 report, risk 2).
- A graph probe was first placed under `/v1/admin` and moved to `/v1/query/graph-probe`, because the ALB did not route `/v1/admin`
  (`docs/agent-runs/phase-14/human-gate.md`, retrieval repair).

## Evidence for these routes

Route and error tests: `modules/services/src/test` (suites such as QueryApiSuite) and `tests/adversarial/scholarchain/tests/runtime/ApiInputValidationSuite.scala`.
Live behaviour in AWS window 2: `evidence/20261130T021338Z/SUMMARY.txt` (smoke 11 of 14 PASS) and the window-2 answer files under `evaluation/raw/group-4/window2/`.
