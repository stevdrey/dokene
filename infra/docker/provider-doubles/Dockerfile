# ABOUTME: Image of the two offline provider doubles of the certification stack (issue 564): GraphDouble and AiDouble.
# ABOUTME: Build context: this folder. One image, two services; the compose command names the class to run.
#
# Both stages use the pinned images of infra/docker/backend/Dockerfile, same tags and same digests, so the doubles
# run on the JVM build the backend runs on. Dependabot bumps the two Dockerfiles together (.github/dependabot.yml),
# and scripts/check-image-pins.sh fails when their digests differ.

FROM eclipse-temurin:27-jdk@sha256:efb718e704212897cae823d91ac5cc9ce4597419c39449299faee2eadbc8294a AS build
WORKDIR /src
COPY GraphDouble.java AiDouble.java ./
RUN javac -d /out GraphDouble.java AiDouble.java

FROM eclipse-temurin:27-jre@sha256:3c6bf5a5c6d9365435904811c1909a6e34a6a10e9244a77443eebc9291d4f0c7 AS runtime
COPY --from=build /out /app

# The compose file sets the caller's uid, so a double can write into its mounted control folder; this is the
# unprivileged default for any other run.
USER 65534:65534

ENTRYPOINT ["java", "-XX:+ExitOnOutOfMemoryError", "-cp", "/app"]
CMD ["GraphDouble"]
