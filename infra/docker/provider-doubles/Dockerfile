# ABOUTME: Image of the two offline provider doubles of the certification stack (issue 564): GraphDouble and AiDouble.
# ABOUTME: Build context: this folder. One image, two services; the compose command names the class to run.
#
# Both stages use the pinned images of infra/docker/backend/Dockerfile, same tags and same digests, so the doubles
# run on the JVM build the backend runs on. Dependabot bumps the two Dockerfiles together (.github/dependabot.yml),
# and scripts/check-image-pins.sh fails when their digests differ.

FROM eclipse-temurin:27-jdk@sha256:aa7488aba88894cbf34bd8f278353741e7382aaa8e53599a21b74dde45bf5351 AS build
WORKDIR /src
COPY GraphDouble.java AiDouble.java ./
RUN javac -d /out GraphDouble.java AiDouble.java

FROM eclipse-temurin:27-jre@sha256:e75a6c838b4ae25e225bd1c3d9cec1e705a2f451ab766b14315b93882623267d AS runtime
COPY --from=build /out /app

# The compose file sets the caller's uid, so a double can write into its mounted control folder; this is the
# unprivileged default for any other run.
USER 65534:65534

ENTRYPOINT ["java", "-XX:+ExitOnOutOfMemoryError", "-cp", "/app"]
CMD ["GraphDouble"]
