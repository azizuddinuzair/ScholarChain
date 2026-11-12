# Local image for the services project. Built by `sbt dockerLocal`, which stages the
# application with `services/Universal/stage` and passes STAGE_DIR relative to the repository
# root (the build context). No registry, account, or endpoint is referenced here.

# Amazon Corretto 17 (Amazon Linux 2023, headless), pinned to an exact tag and index digest.
FROM amazoncorretto:17.0.21-al2023-headless@sha256:e3fb3688f856ae0416d1a3737ecee0df33954124b861f86655f9f562e81a6196

ARG STAGE_DIR=modules/services/target/universal/stage

# Non-root runtime user (numeric, so no user-management tools are needed in the base image).
ARG APP_UID=10001
ARG APP_GID=10001

WORKDIR /opt/scholarchain
# Application files are owned by root and read-only for everyone: write bits are removed, read
# is granted, and execute is kept only on directories and on files the stage already marked
# executable (the bin/ start scripts). The runtime user can run them but cannot modify them.
COPY --chown=0:0 ${STAGE_DIR}/ /opt/scholarchain/
RUN chmod -R a-w,a+rX /opt/scholarchain

# Percentage-based heap sizing relative to the container memory limit; no fixed -Xmx.
# JAVA_OPTS is read by the start script that sbt-native-packager generates.
ENV JAVA_OPTS="-XX:InitialRAMPercentage=50.0 -XX:MaxRAMPercentage=75.0 -XX:+ExitOnOutOfMemoryError"

USER ${APP_UID}:${APP_GID}

# The start script exists once service-engineer defines a main class in modules/services.
ENTRYPOINT ["/opt/scholarchain/bin/services"]
