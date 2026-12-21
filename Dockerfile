# syntax=docker/dockerfile:1
# Base images pinned by digest (OPS-16); Dependabot proposes updates.

# ---- build ----
FROM maven:3.10.2-eclipse-temurin-27@sha256:f290c21ed5f807f94c4d9cb4bfd7d73fa2be3b3905ee508130352935eea0e23f AS build
WORKDIR /src
COPY . .
RUN --mount=type=cache,id=pharmacy-core-api-m2,target=/root/.m2 \
    mvn -B -q -pl application/pharmacy-core -am package -DskipTests -Dspotless.check.skip=true \
 && cp application/pharmacy-core/target/pharmacy-core-*-exec.jar /src/app.jar

# ---- extract layers (Spring Boot 4 jar tools) ----
FROM eclipse-temurin:25-jre-alpine@sha256:69c2a26e9894016e274c880fa542956d005b3755f84db765145185e87405bd89 AS layers
WORKDIR /layers
COPY --from=build /src/app.jar app.jar
RUN java -Djarmode=tools -jar app.jar extract --layers --launcher --destination extracted

# ---- runtime ----
FROM eclipse-temurin:25-jre-alpine@sha256:69c2a26e9894016e274c880fa542956d005b3755f84db765145185e87405bd89
# The base image is pinned; its Alpine packages are brought up to date at build time, so a fix
# published after the pin (busybox, openssl, ...) reaches the image without a new base image.
RUN addgroup -S pharmacy && adduser -S pharmacy -G pharmacy \
 && apk upgrade --no-cache \
 && apk add --no-cache wget
WORKDIR /app
COPY --from=layers --chown=pharmacy:pharmacy /layers/extracted/dependencies/ ./
COPY --from=layers --chown=pharmacy:pharmacy /layers/extracted/spring-boot-loader/ ./
COPY --from=layers --chown=pharmacy:pharmacy /layers/extracted/snapshot-dependencies/ ./
COPY --from=layers --chown=pharmacy:pharmacy /layers/extracted/application/ ./
USER pharmacy
# Exports and Tomcat write to the system temp directory (/tmp). No VOLUME here: the platform
# mounts storage where it is needed (Coolify mounts /data/files on the UAT server). On ECS the API
# runs without a read-only root filesystem for now.
# Out of memory, the JVM exits rather than limping on half-broken, so the platform restarts it.
ENV JAVA_TOOL_OPTIONS="-XX:MaxRAMPercentage=75 -XX:+ExitOnOutOfMemoryError -Duser.timezone=UTC"
EXPOSE 8080
HEALTHCHECK --interval=30s --timeout=5s --start-period=60s --retries=3 \
  CMD wget -qO- http://localhost:8080/livez || exit 1
ENTRYPOINT ["java", "org.springframework.boot.loader.launch.JarLauncher"]
