# One Dockerfile for both programs. docker compose builds it for you:
#   MODULE=pulse-server       -> the database node (default)
#   MODULE=routeforge-bridge  -> the RouteForge <-> Pulse bridge
#
# ---- Stage 1: compile with the full JDK and the Gradle wrapper ----
FROM eclipse-temurin:21-jdk AS build
WORKDIR /src
# Build files first, so Docker caches the Gradle download between builds.
COPY gradlew settings.gradle.kts build.gradle.kts gradle.properties ./
COPY gradle gradle
RUN ./gradlew --version > /dev/null
COPY . .
ARG MODULE=pulse-server
RUN ./gradlew ":${MODULE}:fatJar" --no-daemon -q -x test && cp ${MODULE}/build/libs/*.jar /app.jar

# ---- Stage 2: small runtime image: JRE + one jar ----
FROM eclipse-temurin:21-jre
RUN useradd --system --uid 1001 app && mkdir /data && chown app /data
USER app
COPY --from=build /app.jar /app.jar
ENTRYPOINT ["java", "-XX:MaxRAMPercentage=75", "-jar", "/app.jar"]
