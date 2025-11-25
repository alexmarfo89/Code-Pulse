# syntax=docker/dockerfile:1.7
#
# Build context is the repository root, because the orchestrator's Flyway
# migrations are shared with the Postgres bootstrap image and live under infra/.

FROM maven:3.9-eclipse-temurin-21 AS build

WORKDIR /build

# Resolve dependencies against the POM alone so the layer is reused whenever
# only source changes.
COPY orchestrator/pom.xml orchestrator/pom.xml
RUN --mount=type=cache,target=/root/.m2 \
    mvn -f orchestrator/pom.xml -B -q dependency:go-offline

COPY orchestrator/src orchestrator/src
COPY orchestrator/config orchestrator/config
COPY infra/postgres/migrations infra/postgres/migrations

RUN --mount=type=cache,target=/root/.m2 \
    mvn -f orchestrator/pom.xml -B -q -DskipTests package


# Static analysers are fetched in their own stage so their download and unzip
# cost never lands in the runtime layer.
FROM debian:bookworm-slim AS tools

ARG PMD_VERSION=7.0.0
ARG CHECKSTYLE_VERSION=10.15.0

RUN apt-get update \
    && apt-get install -y --no-install-recommends curl unzip ca-certificates \
    && rm -rf /var/lib/apt/lists/*

WORKDIR /tools
RUN curl -fsSL -o pmd.zip \
      "https://github.com/pmd/pmd/releases/download/pmd_releases%2F${PMD_VERSION}/pmd-dist-${PMD_VERSION}-bin.zip" \
    && unzip -q pmd.zip \
    && mv "pmd-bin-${PMD_VERSION}" /opt-pmd \
    && rm pmd.zip

RUN mkdir -p /opt-checkstyle \
    && curl -fsSL -o /opt-checkstyle/checkstyle-all.jar \
      "https://github.com/checkstyle/checkstyle/releases/download/checkstyle-${CHECKSTYLE_VERSION}/checkstyle-${CHECKSTYLE_VERSION}-all.jar"


FROM eclipse-temurin:21-jre

RUN apt-get update \
    && apt-get install -y --no-install-recommends bash curl \
    && rm -rf /var/lib/apt/lists/* \
    && groupadd -g 10001 codepulse \
    && useradd -u 10001 -g codepulse -s /usr/sbin/nologin -M codepulse

COPY --from=tools /opt-pmd /opt/pmd
COPY --from=tools /opt-checkstyle /opt/checkstyle
COPY orchestrator/config/pr-checks.xml /opt/checkstyle/pr-checks.xml

WORKDIR /app
COPY --from=build /build/orchestrator/target/orchestrator.jar /app/orchestrator.jar

# Scratch space for reconstructed diffs and the coverage reports CI uploads.
RUN mkdir -p /var/lib/codepulse/coverage /tmp/codepulse-static \
    && chown -R codepulse:codepulse /var/lib/codepulse /tmp/codepulse-static /app

ENV PMD_BINARY=/opt/pmd/bin/pmd \
    CHECKSTYLE_JAR=/opt/checkstyle/checkstyle-all.jar \
    CHECKSTYLE_CONFIG=/opt/checkstyle/pr-checks.xml \
    STATIC_ANALYSIS_WORKDIR=/tmp/codepulse-static \
    COVERAGE_REPORTS_DIR=/var/lib/codepulse/coverage \
    JAVA_OPTS="-XX:MaxRAMPercentage=75 -XX:+UseG1GC -XX:+ExitOnOutOfMemoryError"

USER 10001:10001
EXPOSE 8080

HEALTHCHECK --interval=15s --timeout=3s --start-period=60s --retries=5 \
  CMD curl -fsS http://127.0.0.1:8080/health >/dev/null || exit 1

ENTRYPOINT ["sh", "-c", "exec java $JAVA_OPTS -jar /app/orchestrator.jar"]
