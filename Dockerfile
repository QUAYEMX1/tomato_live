# --- build ---------------------------------------------------------------
FROM maven:3.9-eclipse-temurin-17 AS build
WORKDIR /app
COPY pom.xml .
COPY src ./src
RUN mvn -q -B package -DskipTests

# --- run -----------------------------------------------------------------
FROM eclipse-temurin:17-jre
WORKDIR /app
COPY --from=build /app/target/tomato-live-1.0.0.jar app.jar
ENV PORT=8080 \
    EVAL_HOOKS_ENABLED=true \
    PAYMENTS_MODE=mock
EXPOSE 8080
HEALTHCHECK --interval=15s --timeout=3s --start-period=25s \
  CMD wget -qO- "http://localhost:${PORT:-8080}/actuator/health" || exit 1
ENTRYPOINT ["java","-jar","/app/app.jar"]
