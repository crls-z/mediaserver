
FROM maven:3.9.6-eclipse-temurin-21 AS build
WORKDIR /workspace
COPY pom.xml .
RUN mvn -q -DskipTests dependency:go-offline

COPY src ./src
RUN mvn -q -DskipTests package

FROM eclipse-temurin:21-jre

RUN apt-get update && apt-get install -y --no-install-recommends \
      ffmpeg \
      curl \
      vainfo \
      intel-media-va-driver-non-free \
    && rm -rf /var/lib/apt/lists/*

WORKDIR /app

# Ensure groups exist; add user to video/render so /dev/dri is accessible
# (On Debian, 'video' usually exists; 'render' may or may not. We create if missing.)
RUN set -eux; \
    getent group video >/dev/null || groupadd -g 44 video; \
    getent group render >/dev/null || groupadd -g 109 render; \
    useradd -m -G video,render -s /bin/bash app

USER app

COPY --from=build /workspace/target/*.jar /app/app.jar

HEALTHCHECK --interval=30s --timeout=5s --retries=5 \
  CMD curl -fsS http://localhost:8080/actuator/health || exit 1

EXPOSE 8080

ENTRYPOINT ["java","-jar","/app/app.jar"]
