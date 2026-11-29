# Build stage
FROM maven:3.9-eclipse-temurin-17 AS build
WORKDIR /workspace

COPY Backend/Backend/pom.xml ./pom.xml
RUN mvn -B -DskipTests dependency:resolve

COPY Backend/Backend/src ./src
RUN mvn -B -DskipTests package && cp target/Backend-*.jar target/app.jar

# Runtime stage
FROM eclipse-temurin:17-jre
WORKDIR /app

RUN apt-get update \
    && apt-get install -y --no-install-recommends curl \
    && rm -rf /var/lib/apt/lists/* \
    && addgroup --system app \
    && adduser --system --ingroup app app

COPY --from=build /workspace/target/app.jar /app/app.jar
COPY docs/research-results /app/docs/research-results

RUN chown -R app:app /app
USER app

EXPOSE 8080

HEALTHCHECK --interval=15s --timeout=5s --start-period=30s --retries=5 \
  CMD curl -fsS http://127.0.0.1:8080/api/auth/me >/dev/null || exit 1

ENTRYPOINT ["java", "-jar", "/app/app.jar"]
