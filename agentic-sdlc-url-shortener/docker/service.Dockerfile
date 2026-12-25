# syntax=docker/dockerfile:1
# URL shortener service image. Build context: the repository root.
#   docker build -f docker/service.Dockerfile -t shortener-service .
# SERVICE_DIR selects which copy of the service to build, e.g. one the orchestrator just produced:
#   docker build -f docker/service.Dockerfile --build-arg SERVICE_DIR=build/demo/shortener-service .
#
# Tests: the production service tests against real PostgreSQL and Redis through Testcontainers, which
# needs a Docker daemon that an image build does not have. The suite has already passed in the
# orchestrator's verify stage, the gate before release approval and promotion, so the image only packages.
# The lightweight replay build (H2) can still test here: --build-arg SKIP_TESTS=false.

FROM maven:3.9-eclipse-temurin-21 AS build
ARG SERVICE_DIR=shortener-service
ARG SKIP_TESTS=true
WORKDIR /src
COPY ${SERVICE_DIR}/pom.xml .
RUN --mount=type=cache,target=/root/.m2 mvn -B -q dependency:go-offline
COPY ${SERVICE_DIR}/src ./src
RUN --mount=type=cache,target=/root/.m2 mvn -B -q package -DskipTests=${SKIP_TESTS} \
    && cp target/shortener-service-*.jar /shortener-service.jar

FROM eclipse-temurin:21-jre
# Provenance, read back by the orchestrator console's Deployed panel (docker inspect). The deploy workflow
# sets them from the merged commit; a local build says so.
ARG VERSION=local
ARG REVISION=local
ARG SOURCE=""
LABEL org.opencontainers.image.title="shortener-service" \
      org.opencontainers.image.version="${VERSION}" \
      org.opencontainers.image.revision="${REVISION}" \
      org.opencontainers.image.source="${SOURCE}"
RUN groupadd --system app && useradd --system --gid app --uid 10001 --home-dir /app app \
    && mkdir -p /app /data && chown app:app /data
WORKDIR /app
COPY --from=build --chown=app:app /shortener-service.jar /app/shortener-service.jar
USER app
ENV JAVA_TOOL_OPTIONS="-XX:MaxRAMPercentage=75 -XX:+ExitOnOutOfMemoryError"
EXPOSE 8080
# Readiness without adding curl to the image: Actuator's readiness probe (production build), or /readyz
# (lightweight replay build).
HEALTHCHECK --interval=10s --timeout=3s --start-period=60s --retries=3 \
    CMD bash -c 'probe() { exec 3<>/dev/tcp/127.0.0.1/8080 && printf "GET $1 HTTP/1.0\r\n\r\n" >&3 && grep -q "$2" <&3; }; \
                 probe /actuator/health/readiness "\"UP\"" || probe /readyz "\"ready\""'
ENTRYPOINT ["java", "-jar", "/app/shortener-service.jar"]
