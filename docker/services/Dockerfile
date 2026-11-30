# Container images for the three ScholarChain services (Phase 13a). One Dockerfile, one final
# stage per service; select the service with `--target`:
#
#   docker build --file docker/services/Dockerfile --target query-api \
#     --tag scholarchain-query-api:local .
#   (targets: query-api, evidence-graph-api, job-worker)
#
# The build context is the repository root. .dockerignore admits only the services jar built by
# `sbt services/assembly` and config/scholarchain.conf, so target/ caches, data, .git, keys and
# local settings never reach the context. No registry, account, endpoint or secret is referenced
# here: secrets reach the container only as environment variables injected at run time (ECS
# "secrets" from SSM by name), never as files or build arguments.
#
# Image contract (Phase 12 step 2 report): the ENTRYPOINT starts the service's main class and the
# image sets no CMD, so ECS "command" arguments (for example --cap-dollars, --cap-calls) are
# appended to the main class arguments; the working directory holds config/; the process writes
# only under /tmp (the task's writable volume; the root file system is read-only in ECS).

# Amazon Corretto 17 (Amazon Linux 2023, headless), pinned to an exact tag and index digest.
FROM amazoncorretto:17.0.21-al2023-headless@sha256:e3fb3688f856ae0416d1a3737ecee0df33954124b861f86655f9f562e81a6196 AS base

# Path of the assembly jar relative to the build context (the repository root).
ARG SERVICES_JAR=modules/services/target/scala-3.3.7/scholarchain-services-0.1.0.jar

# Non-root runtime user (numeric, so no user-management tools are needed in the base image).
ARG APP_UID=10001
ARG APP_GID=10001

WORKDIR /opt/scholarchain

# Application files are owned by root and read-only for everyone; the runtime user can read them
# but cannot modify them. The config file is the versioned, secret-free config/scholarchain.conf;
# environment variables override its keys at run time (ConfigLoader reads
# <working directory>/config/scholarchain.conf).
COPY --chown=0:0 ${SERVICES_JAR} /opt/scholarchain/lib/scholarchain-services.jar
COPY --chown=0:0 config/scholarchain.conf /opt/scholarchain/config/scholarchain.conf
# Writable runtime directory (Phase 14 runtime-dir fix): ECS mounts an empty Fargate bind-mount
# volume "tmp" at /tmp, created by root with mode 0755. Because VOLUME below declares exactly that
# containerPath, ECS copies the image's /tmp content and ownership into the volume, so the
# runtime user owns /tmp/scholarchain and /tmp itself is world-writable with the sticky bit (the
# JVM and TMPDIR also write there). Done in the same layer as the chmod above, before USER.
RUN chmod -R a-w,a+rX /opt/scholarchain \
 && mkdir -p /tmp/scholarchain/runtime \
 && chown -R ${APP_UID}:${APP_GID} /tmp/scholarchain \
 && chmod 1777 /tmp
VOLUME ["/tmp"]

# Heap sized from the container memory limit, never a fixed -Xmx. JAVA_TOOL_OPTIONS is read by the
# JVM itself; the ECS task definition sets its own value, which replaces this default.
ENV JAVA_TOOL_OPTIONS="-XX:InitialRAMPercentage=50.0 -XX:MaxRAMPercentage=75.0 -XX:+ExitOnOutOfMemoryError" \
    SCHOLARCHAIN_RUNTIME_OUTPUT_ROOT=/tmp/scholarchain/runtime \
    TMPDIR=/tmp

USER ${APP_UID}:${APP_GID}

# ---- query-api (port api.ports.queryApi, default 8080) ----
FROM base AS query-api
EXPOSE 8080
ENTRYPOINT ["java", "-XX:+ExitOnOutOfMemoryError", "-Djava.io.tmpdir=/tmp", "-cp", "/opt/scholarchain/lib/scholarchain-services.jar", "scholarchain.services.queryapi.QueryApiMain"]

# ---- evidence-graph-api (port api.ports.evidenceGraphApi, default 8081) ----
FROM base AS evidence-graph-api
EXPOSE 8081
ENTRYPOINT ["java", "-XX:+ExitOnOutOfMemoryError", "-Djava.io.tmpdir=/tmp", "-cp", "/opt/scholarchain/lib/scholarchain-services.jar", "scholarchain.services.evidencegraph.EvidenceGraphApiMain"]

# ---- job-worker (port api.ports.jobWorker, default 8082; /healthz and /readyz only, no ingress) ----
FROM base AS job-worker
EXPOSE 8082
ENTRYPOINT ["java", "-XX:+ExitOnOutOfMemoryError", "-Djava.io.tmpdir=/tmp", "-cp", "/opt/scholarchain/lib/scholarchain-services.jar", "scholarchain.services.worker.JobWorkerMain"]
