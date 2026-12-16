# syntax=docker/dockerfile:1
# Multi-stage build: web assets, then the Spring Boot service with the assets embedded, then a JRE-only runtime.

# Where the Docker official images are pulled from. CI passes public.ecr.aws/docker/library, Docker's own copy on
# AWS, because anonymous Docker Hub pulls are rate limited there. Digests are the same in both registries.
ARG BASE_REGISTRY=docker.io/library

# Base images are pinned by digest so a rebuilt tag cannot change what ships. Update tag and digest together.
FROM ${BASE_REGISTRY}/node:22-alpine@sha256:83d923b3c7447fd998cbada9d918d67f64efc7375a104f4ce681f0e8cd496400 AS web
WORKDIR /web
COPY web/package.json web/package-lock.json ./
RUN npm ci --no-audit --no-fund
COPY web/ ./
ARG VITE_OIDC_ISSUER=""
ARG VITE_OIDC_CLIENT_ID=""
ENV VITE_OIDC_ISSUER=$VITE_OIDC_ISSUER VITE_OIDC_CLIENT_ID=$VITE_OIDC_CLIENT_ID
RUN npm run build

FROM ${BASE_REGISTRY}/maven:3.9-eclipse-temurin-25 AS maven-base
RUN mkdir -p /empty-maven-repo

# CI can supply its existing dependency cache as a named context. Ordinary builds start empty.
FROM scratch AS maven-repo-seed
COPY --from=maven-base /empty-maven-repo/ /

FROM maven-base AS build
WORKDIR /src
COPY pom.xml ./
COPY src ./src
COPY --from=web /web/dist ./src/main/resources/static
RUN --mount=type=bind,from=maven-repo-seed,target=/maven-repo-seed,ro \
    mkdir -p /root/.m2/repository && cp -a /maven-repo-seed/. /root/.m2/repository/ && \
    (mvn -B -q -o -DskipTests package && exit 0; \
     for delay in 10 20 40; do \
       mvn -B -q -U -DskipTests clean package && exit 0; sleep "$delay"; \
     done; exit 1) && cp target/elepay-core-*.jar /app.jar

FROM ${BASE_REGISTRY}/eclipse-temurin:25-jre@sha256:daac5882d913911e9e6a8636545b89fa774963a97a2f18f57825d288246ff15a
# curl is used only by the container HEALTHCHECK below.
RUN for i in 1 2 3 4 5; do \
      apt-get update && apt-get install -y --no-install-recommends curl && break; \
      [ "$i" = 5 ] && exit 1; rm -rf /var/lib/apt/lists/*; sleep 15; \
    done \
    && rm -rf /var/lib/apt/lists/*
RUN groupadd --system elepay && useradd --system --gid elepay --uid 10001 --no-create-home elepay
WORKDIR /app
COPY --from=build /app.jar /app/elepay.jar
USER 10001
EXPOSE 8080 9090
ENV SPRING_PROFILES_ACTIVE=prod JAVA_TOOL_OPTIONS="-XX:MaxRAMPercentage=75 -XX:+ExitOnOutOfMemoryError"
# Liveness/readiness via the management health endpoint (management.server.port default 9090, bound to
# loopback). Override the port with ELEPAY_MANAGEMENT_PORT at build/runtime if changed.
HEALTHCHECK --interval=30s --timeout=5s --start-period=60s --retries=3 \
    CMD curl -fsS "http://127.0.0.1:${ELEPAY_MANAGEMENT_PORT:-9090}/actuator/health" || exit 1
ENTRYPOINT ["java", "-jar", "/app/elepay.jar"]
