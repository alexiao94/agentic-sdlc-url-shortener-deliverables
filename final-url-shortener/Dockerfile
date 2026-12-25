# syntax=docker/dockerfile:1
# Platform template: a Spring Boot service built with Maven. The tests run in CI (they may need Docker for
# Testcontainers, which an image build does not have), so the image only packages.
FROM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /src
COPY pom.xml .
RUN --mount=type=cache,target=/root/.m2 mvn -B -q dependency:go-offline
COPY src ./src
RUN --mount=type=cache,target=/root/.m2 mvn -B -q package -DskipTests \
    && cp "$(ls target/*.jar | grep -v -- '-plain.jar' | head -n 1)" /app.jar

FROM eclipse-temurin:21-jre
# Provenance, read back by the orchestrator console's Deployed panel (docker inspect). The deploy workflow
# sets them from the merged commit; a local build says so.
ARG TITLE=service
ARG VERSION=local
ARG REVISION=local
ARG SOURCE=""
LABEL org.opencontainers.image.title="${TITLE}" \
      org.opencontainers.image.version="${VERSION}" \
      org.opencontainers.image.revision="${REVISION}" \
      org.opencontainers.image.source="${SOURCE}"
RUN groupadd --system app && useradd --system --gid app --uid 10001 --home-dir /app app \
    && mkdir -p /app /data && chown app:app /data
WORKDIR /app
COPY --from=build --chown=app:app /app.jar /app/app.jar
USER app
ENV JAVA_TOOL_OPTIONS="-XX:MaxRAMPercentage=75 -XX:+ExitOnOutOfMemoryError"
EXPOSE 8080
HEALTHCHECK --interval=10s --timeout=3s --start-period=60s --retries=3 \
    CMD bash -c 'exec 3<>/dev/tcp/127.0.0.1/8080 && printf "GET /actuator/health/readiness HTTP/1.0\r\n\r\n" >&3 && grep -q "\"UP\"" <&3'
ENTRYPOINT ["java", "-jar", "/app/app.jar"]
