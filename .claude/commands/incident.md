---
description: Route ScholarChain incident diagnosis to incident-responder, which collects read-only evidence and writes the incident record under docs/incidents/. Performs no recovery itself.
argument-hint: <short incident description or alarm name>
---

# /incident

Responsible agent: `incident-responder`. You, the orchestrator, route. You do not diagnose inline, change code, or run recovery commands yourself.

Incident: `$ARGUMENTS`

## Prerequisites

1. Identify the environment, approximate start time, and detection source (alarm, smoke test, dead-letter queue, user report).
2. Gather any relevant run IDs, trace IDs, and the last deployment report.

## Human gates

- Diagnosis is read-only and needs no extra approval beyond permission prompts for AWS CLI reads.
- `incident-responder` performs no recovery. It never executes `scripts/rollback.sh` or any other recovery action. When it recommends a rollback, the human decides, and an approved rollback goes through `/rollback` to `deploy-engineer`, the only agent that executes `scripts/rollback.sh`.
- Any data repair, any security action, and any destructive action requires an explicit human decision.
- Never manufacture a destructive incident in a shared live account.

## Routing

Invoke `incident-responder` with the incident description, environment, time window, and known IDs. It returns an incident record with incident ID, timeline, root cause, recommended recovery (for example a rollback to a named prior revision), data-integrity assessment, follow-up owner, and preventive test or control.

Then route follow-ups: a recommended rollback to the human and then `/rollback` (`deploy-engineer`), code defects to the module owner from `docs/agents.md`, infrastructure defects to `infra-engineer`, missing tests to `test-engineer` or the module owner, and redeployment to `/deploy`.
