# Phase 14 work order: writable runtime directory in Fargate (window 2, time-critical, about 20 minutes)

Human architect: Uzair Azizuddin. 2026-11-29 19:40 CST. Cost $0, no AWS calls. Safety rules of
prompt-retrieval-repair.md apply. Reports: scratchpad only, print paths; nothing under docs/agent-runs/.

Live facts: task definitions set readonlyRootFilesystem true and mount an empty Fargate bind-mount volume "tmp" at
/tmp (volumes: name tmp, host {}); the image runs as USER ${APP_UID}:${APP_GID} (10001) with
SCHOLARCHAIN_RUNTIME_OUTPUT_ROOT=/tmp/scholarchain/runtime. Fargate creates bind mounts as root with mode 0755, so the
process cannot create its runtime directory and every LLM spend-ledger write fails. AWS documents the fix: set the
ownership in the Dockerfile and declare a VOLUME whose path equals the containerPath; ECS then copies that path's
content and ownership into the volume.

## Step 1: build-engineer (docker/services/Dockerfile only)
Before USER: create /tmp/scholarchain/runtime, chown /tmp/scholarchain (recursively) to ${APP_UID}:${APP_GID}, set
/tmp itself to mode 1777 (the JVM and TMPDIR also write there), and declare VOLUME ["/tmp"] (exactly the task
definition's containerPath). Apply to every service target. No other change. Run `bash -n` is not applicable; run
the docker build of the three targets (allow-listed docker build) and report image IDs. Report the exact local
check command the human should run as uid 10001 with a read-only root:
docker run --rm --read-only --entrypoint sh <image> -c 'id; ls -ld /tmp /tmp/scholarchain/runtime; touch /tmp/scholarchain/runtime/probe && echo WRITABLE'
(adjust if the image has no sh; say so).
## Step 2: code-reviewer (one round, majors only): VOLUME path equals the containerPath, ownership is set before USER,
no secret or extra layer, all three targets covered.
