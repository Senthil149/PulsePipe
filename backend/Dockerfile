# syntax=docker/dockerfile:1
# ---- build ----
FROM maven:3.9-eclipse-temurin-17 AS build
WORKDIR /src
COPY pom.xml .
RUN mvn -q -B dependency:go-offline
COPY src ./src
RUN mvn -q -B package -DskipTests

# ---- run ----
FROM eclipse-temurin:17-jre-alpine
RUN addgroup -S pulsepipe && adduser -S pulsepipe -G pulsepipe
WORKDIR /app
COPY --from=build /src/target/pulsepipe.jar app.jar
USER pulsepipe
EXPOSE 8080
# Container-aware heap sizing; all configuration comes from PULSEPIPE_* environment variables.
ENV JAVA_OPTS="-XX:MaxRAMPercentage=75 -XX:+ExitOnOutOfMemoryError"
HEALTHCHECK --interval=10s --timeout=3s --start-period=40s --retries=6 \
  CMD wget -qO- http://127.0.0.1:8080/actuator/health/readiness | grep -q UP || exit 1
ENTRYPOINT ["sh", "-c", "exec java $JAVA_OPTS -jar /app/app.jar"]
