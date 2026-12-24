FROM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /build
COPY pom.xml .
RUN mvn -B -q dependency:go-offline
COPY src ./src
RUN mvn -B -q -DskipTests package

FROM eclipse-temurin:21-jre AS runtime
# Security updates newer than the base image. Pebble is a service manager that this image never runs.
RUN apt-get update && apt-get upgrade -y && rm -rf /var/lib/apt/lists/* /usr/bin/pebble
RUN groupadd --system copilotguard \
    && useradd --system --gid copilotguard --create-home copilotguard
WORKDIR /app
COPY --from=build /build/target/*.jar app.jar
COPY --from=build /root/.m2/repository/org/junit/platform/junit-platform-console-standalone/*/junit-platform-console-standalone-*.jar /opt/copilotguard/junit-console-standalone.jar
USER copilotguard
EXPOSE 8080
ENTRYPOINT ["java", "-jar", "/app/app.jar"]
