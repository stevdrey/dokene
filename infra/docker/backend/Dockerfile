# Dokene backend image. Build context: ./backend (+ additional context "entrypoint" = infra/docker/backend)
# Build stage uses the JDK declared by the Gradle toolchain (Java 27); runtime stage ships only a JRE.
#
# Java4Shell (CVE-2026-114938, issues 429 and 432): both pinned images hold the vendor-fixed Temurin 27.0.1.1+4 on
# linux/amd64 and linux/arm64 (resolved 2026-12-08), so every JVM of the build and the runtime is a fixed build and
# runs with its default flags. A digest bump must keep 27.0.1.1 or later: the guard in each stage fails the build
# otherwise, and scripts/check-java4shell-runtime.sh --require-patched proves the built image (and 27-jdk stage).

FROM eclipse-temurin:27-jdk@sha256:efb718e704212897cae823d91ac5cc9ce4597419c39449299faee2eadbc8294a AS build
WORKDIR /workspace
# Java4Shell guard (issue 432): fail the build unless this JVM is 27.0.1.1 or later.
RUN v="$(java -XshowSettings:properties -version 2>&1 | sed -n 's/^ *java.runtime.version = \([0-9.]*\).*/\1/p')" \
    && [ -n "$v" ] && printf '%s\n' 27.0.1.1 "$v" | sort -V -C \
    || { echo "JVM ${v:-unknown} is not a Java4Shell-fixed build (27.0.1.1 or later)" >&2; exit 1; }

# Resolve the Gradle distribution first so this layer is cached independently of the sources.
COPY gradlew settings.gradle build.gradle ./
COPY gradle gradle
RUN --mount=type=cache,target=/root/.gradle ./gradlew --no-daemon --version

COPY config config
COPY src src
# Tests run in CI (`./gradlew test`); the image build only packages the application.
RUN --mount=type=cache,target=/root/.gradle ./gradlew --no-daemon bootJar -x test \
    && mkdir -p /workspace/dist \
    && cp build/libs/*.jar /workspace/dist/dokene.jar \
    && rm -f /workspace/dist/*-plain.jar

FROM eclipse-temurin:27-jre@sha256:3c6bf5a5c6d9365435904811c1909a6e34a6a10e9244a77443eebc9291d4f0c7 AS runtime

# Java4Shell guard (issue 432): fail the build unless this JVM is 27.0.1.1 or later.
RUN v="$(java -XshowSettings:properties -version 2>&1 | sed -n 's/^ *java.runtime.version = \([0-9.]*\).*/\1/p')" \
    && [ -n "$v" ] && printf '%s\n' 27.0.1.1 "$v" | sort -V -C \
    || { echo "JVM ${v:-unknown} is not a Java4Shell-fixed build (27.0.1.1 or later)" >&2; exit 1; }

RUN groupadd --system --gid 10001 dokene \
    && useradd --system --uid 10001 --gid dokene --home-dir /app --shell /usr/sbin/nologin dokene
WORKDIR /app

COPY --from=build --chown=10001:10001 /workspace/dist/dokene.jar /app/dokene.jar
# `entrypoint` is an additional build context (infra/docker/backend) declared in compose.yaml.
COPY --from=entrypoint --chown=10001:10001 --chmod=0555 entrypoint.sh /app/entrypoint.sh

USER 10001:10001
EXPOSE 8080

ENV JAVA_TOOL_OPTIONS="-XX:MaxRAMPercentage=75 -XX:+ExitOnOutOfMemoryError"

HEALTHCHECK --interval=5s --timeout=5s --retries=30 --start-period=30s \
    CMD ["/bin/bash", "-c", "exec 3<>/dev/tcp/127.0.0.1/8080 && printf 'GET /api/session HTTP/1.0\\r\\n\\r\\n' >&3 && head -n 1 <&3 | grep -q ' 401 '"]

ENTRYPOINT ["/app/entrypoint.sh"]
