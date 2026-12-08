# One Dockerfile for both applications: docker build --build-arg APP=app-api|app-worker .
# APP is the only build argument; secrets are runtime variables and never enter an image layer.
FROM eclipse-temurin:21-jdk AS build
ARG APP
RUN case "$APP" in app-api|app-worker) ;; \
    *) echo "ERROR: build argument APP must be app-api or app-worker (got '$APP')" >&2; exit 1 ;; esac
WORKDIR /src
# Gradle distribution first: a source change does not download it again.
COPY gradlew ./
COPY gradle gradle
RUN ./gradlew --no-daemon --version
COPY . .
RUN ./gradlew --no-daemon ":$APP:bootJar" \
    && cp "$APP"/build/libs/"$APP".jar /app.jar

FROM eclipse-temurin:21-jre
RUN useradd --system --uid 10001 --no-create-home app
COPY --from=build /app.jar /app/app.jar
USER app
# exec form: java is PID 1 and receives SIGTERM
ENTRYPOINT ["java", "-XX:MaxRAMPercentage=75", "-jar", "/app/app.jar"]
