FROM maven:3.9.9-eclipse-temurin-17 AS build
WORKDIR /workspace
COPY pom.xml ./
COPY aihub-gateway ./aihub-gateway
COPY aihub-rag ./aihub-rag
COPY docker/maven-settings.xml /tmp/maven-settings.xml
RUN --mount=type=cache,target=/root/.m2,sharing=locked \
    mvn -s /tmp/maven-settings.xml -U -B -ntp package -DskipTests

FROM eclipse-temurin:17-jre-jammy
RUN useradd --system --uid 10001 --create-home aihub
WORKDIR /app
RUN mkdir -p logs data/lucene data/runtime && chown -R aihub:aihub /app
ARG MODULE=aihub-rag
COPY --from=build --chown=aihub:aihub /workspace/${MODULE}/target/${MODULE}-0.1.0-SNAPSHOT.jar /app/app.jar
USER aihub
ENTRYPOINT ["java", "-jar", "/app/app.jar"]
