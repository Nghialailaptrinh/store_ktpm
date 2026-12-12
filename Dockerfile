ARG APP_BUILD_STAGE=maven-build
ARG RUNTIME_BASE_IMAGE=eclipse-temurin:21-jre-alpine

FROM maven:3.9.11-eclipse-temurin-21 AS maven-build
WORKDIR /workspace
COPY pom.xml .
RUN --mount=type=cache,target=/root/.m2 \
    mvn -B --no-transfer-progress \
    -Dhttp.keepAlive=false \
    -Daether.connector.http.retryHandler.count=6 \
    -Daether.connector.http.retryHandler.interval=2000 \
    -Daether.connector.http.retryHandler.intervalMax=15000 \
    dependency:go-offline
COPY src src
RUN --mount=type=cache,target=/root/.m2 \
    mvn -B --no-transfer-progress \
    -Dhttp.keepAlive=false \
    -Daether.connector.http.retryHandler.count=6 \
    -Daether.connector.http.retryHandler.interval=2000 \
    -Daether.connector.http.retryHandler.intervalMax=15000 \
    package -DskipTests

FROM ${RUNTIME_BASE_IMAGE} AS prebuilt-jar
WORKDIR /workspace
COPY target/single-store-service-*.jar /workspace/target/single-store-service-0.0.1-SNAPSHOT.jar

FROM ${APP_BUILD_STAGE} AS artifact

FROM ${RUNTIME_BASE_IMAGE}
RUN command -v curl >/dev/null 2>&1 || apk add --no-cache curl
WORKDIR /app
COPY --from=artifact /workspace/target/single-store-service-0.0.1-SNAPSHOT.jar app.jar
EXPOSE 8080
ENTRYPOINT ["java", "-jar", "/app/app.jar"]
