# syntax=docker/dockerfile:1
# Agentic SDLC orchestrator image. Build context: the repository root.
#   docker build -f docker/orchestrator.Dockerfile -t sdlc-orchestrator .
# The runtime keeps a JDK and Maven: the agents compile and test the code they build.

FROM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /src
COPY orchestrator/pom.xml orchestrator/
RUN --mount=type=cache,target=/root/.m2 mvn -B -q -f orchestrator/pom.xml dependency:go-offline
COPY orchestrator/src orchestrator/src
COPY scenarios scenarios
# The orchestrator's own tests run as part of the image build.
RUN --mount=type=cache,target=/root/.m2 mvn -B -q -f orchestrator/pom.xml package \
    && cp orchestrator/target/sdlc-orchestrator-*.jar /orchestrator.jar
# Pre-fetch what the agents' builds need, so pipeline runs work with Maven offline inside the container:
# the Maven plugins (by building and testing the replay v1 service once) and every allowed dependency
# of the production stack (docker/warmup/pom.xml: PostgreSQL, Redis, Security, Actuator, Testcontainers).
COPY docker/warmup/pom.xml warmup/pom.xml
RUN mvn -B -q -Dmaven.repo.local=/m2 -f scenarios/greenfield/changeset/pom.xml test \
    && rm -rf scenarios/greenfield/changeset/target \
    && mvn -B -q -Dmaven.repo.local=/m2 -f warmup/pom.xml dependency:go-offline

FROM maven:3.9-eclipse-temurin-21
RUN useradd --create-home --uid 10001 orchestrator
COPY --from=build --chown=orchestrator:orchestrator /m2 /home/orchestrator/.m2/repository
COPY --from=build /orchestrator.jar /app/orchestrator.jar
WORKDIR /work
COPY --chown=orchestrator:orchestrator scenarios scenarios
RUN mkdir -p runs build && chown orchestrator:orchestrator runs build
USER orchestrator
# Agent builds use only the pre-fetched repository. Set to false to let a live implementer add
# dependencies (they still need human approval through policy SEC-012 / CC-003).
ENV ORCHESTRATOR_MAVEN_OFFLINE=true \
    MAVEN_CONFIG=""
VOLUME ["/work/runs", "/work/build"]
EXPOSE 8090
ENTRYPOINT ["java", "-jar", "/app/orchestrator.jar"]
# Live by default: needs ANTHROPIC_API_KEY; without it every live stage falls back to its replay agent.
CMD ["demo", "--target=build/demo/shortener-service"]
