# syntax=docker/dockerfile:1.7

FROM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /build
COPY orchestrator/pom.xml orchestrator/pom.xml
COPY orchestrator/src orchestrator/src
COPY infra/postgres/migrations infra/postgres/migrations
RUN mvn -f orchestrator/pom.xml -B -DskipTests package

FROM eclipse-temurin:21-jre
WORKDIR /app
COPY --from=build /build/orchestrator/target/orchestrator.jar /app/orchestrator.jar
EXPOSE 8080
ENTRYPOINT ["java", "-jar", "/app/orchestrator.jar"]
