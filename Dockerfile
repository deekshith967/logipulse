# LogiPulse backend image (Spring Boot, Java 17).
#
#   docker build -t logipulse-backend .
#
# Tests are not run here: the integration tests need Docker (Testcontainers), and CI runs them on every push.
# No configuration or secret is baked in; the database and everything else are set at runtime with environment
# variables (SPRING_DATASOURCE_URL, SPRING_DATASOURCE_USERNAME, ...). See docs/deployment.md.

# Base images pinned by digest (Eclipse Temurin 17.0.21.1+2 on Ubuntu 24.04), so builds are reproducible.
ARG JDK_IMAGE=eclipse-temurin:17-jdk-noble@sha256:bdd7eeee8f2259194d39a9525f09abfddcb97a7bdc6fcd97de6f83652e80f772
ARG JRE_IMAGE=eclipse-temurin:17-jre-noble@sha256:ad806840ae514b83d3d8e3a00a5c1b7302fb0a6ae02bbbaf8a8bf1ffdf5367c6

# ---------------------------------------------------------------------------------------------- build
FROM ${JDK_IMAGE} AS build
WORKDIR /workspace

# The Maven repository is a build cache mount, so dependencies are downloaded once and reused by later builds.
COPY mvnw pom.xml ./
COPY .mvn .mvn
COPY src/main src/main
RUN --mount=type=cache,target=/root/.m2 chmod +x mvnw && ./mvnw -B -ntp -q -Dmaven.test.skip=true package \
    && cp target/logipulse-*.jar app.jar \
    && java -Djarmode=tools -jar app.jar extract --layers --launcher --destination extracted

# ---------------------------------------------------------------------------------------------- runtime
FROM ${JRE_IMAGE}

# An unprivileged user (uid 1000 is the image's "ubuntu" user, so use a separate system id).
RUN groupadd --system --gid 10001 logipulse \
    && useradd --system --uid 10001 --gid logipulse --no-create-home --shell /usr/sbin/nologin logipulse

WORKDIR /app
# Layers from least to most frequently changed. Files stay owned by root: the application only reads them.
COPY --from=build /workspace/extracted/dependencies/ ./
COPY --from=build /workspace/extracted/spring-boot-loader/ ./
COPY --from=build /workspace/extracted/snapshot-dependencies/ ./
COPY --from=build /workspace/extracted/application/ ./

# The JVM must run in UTC: PostgreSQL rejects some legacy host time zone names as the session time zone.
ENV TZ=UTC
USER logipulse
EXPOSE 8080

# /actuator/health needs no API key (the key filter covers /v1/* only) and shows no details.
HEALTHCHECK --interval=10s --timeout=3s --start-period=60s --retries=5 \
    CMD curl -fsS -o /dev/null http://127.0.0.1:8080/actuator/health || exit 1

# Extra JVM options can be added with JAVA_TOOL_OPTIONS. Arguments after the image name are passed to Spring Boot
# (for example --spring.profiles.active=bootstrap --tenant-name=Acme to create a tenant and its first key).
ENTRYPOINT ["java", "-Duser.timezone=UTC", "-XX:MaxRAMPercentage=75", "org.springframework.boot.loader.launch.JarLauncher"]
