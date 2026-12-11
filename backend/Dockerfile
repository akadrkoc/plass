# Base images are pinned by tag AND multi-arch index digest: the tag is for humans, the digest is what
# is actually pulled. Dependabot (docker ecosystem) proposes updates for both.

# Build the jar with the Maven wrapper (the same Maven version CI uses)
FROM eclipse-temurin:21.0.13.1_2-jdk-noble@sha256:43151467884a80872f6b3683c08969a8d07188ce3d0c357da52bb7e931c350c1 AS build
WORKDIR /app
# mvnw downloads the pinned .zip distribution only when unzip exists; without it, it silently switches to
# .tar.gz, whose checksum differs from the one pinned in maven-wrapper.properties, and validation fails.
RUN apt-get update && apt-get install -y --no-install-recommends unzip && rm -rf /var/lib/apt/lists/*
COPY .mvn .mvn
COPY mvnw pom.xml ./
# Dependencies first: this layer is reused until pom.xml changes.
# The cache mount keeps downloaded artifacts in ~/.m2 between builds; the layer itself holds no dependencies.
RUN --mount=type=cache,target=/root/.m2 ./mvnw -q -B dependency:go-offline
COPY src src
RUN --mount=type=cache,target=/root/.m2 ./mvnw -q -B package -DskipTests

# Run it on a slim JRE as a non-root user
FROM eclipse-temurin:21.0.13.1_2-jre-noble@sha256:d8c4be3c3bfbb003cf84ce7ad32dd73533cee8f21bd8a0a1f9a38eaddcdfd443
WORKDIR /app
RUN useradd --system --uid 1001 plass
COPY --from=build /app/target/plass-backend-*.jar app.jar
USER plass
EXPOSE 8080
# The actuator health endpoint is public. start-period covers Flyway + JPA start-up.
HEALTHCHECK --interval=10s --timeout=3s --start-period=40s --retries=5 \
  CMD curl -fsS http://127.0.0.1:8080/actuator/health || exit 1
# 65% heap leaves room for metaspace, thread stacks and direct buffers inside the 1g limit, so a heap
# overflow is reported by the JVM before the kernel OOM-kills it. ExitOnOutOfMemoryError: a JVM that ran out of heap is in an undefined state; exit so restart policy replaces it.
ENTRYPOINT ["java", "-XX:MaxRAMPercentage=65", "-XX:+ExitOnOutOfMemoryError", "-jar", "/app/app.jar"]
