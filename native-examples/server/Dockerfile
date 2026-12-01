# A Conductor server with native workflows, for the server tests (./gradlew :native-examples:serverTest).
#
# No published image has native workflows yet, so this one packages a server jar built from the
# conductor repository's design/native-workflows branch (cd conductor && ./gradlew :conductor-server:bootJar).
# The serverImage task copies that jar here as conductor-server.jar and builds the image; see build.gradle.
#
# State is SQLite inside the container: each test run starts from an empty server.
FROM eclipse-temurin:25-jre

WORKDIR /app
COPY conductor-server.jar /app/conductor-server.jar

EXPOSE 8080
ENTRYPOINT ["java", "-jar", "/app/conductor-server.jar"]
CMD ["--spring.datasource.url=jdbc:sqlite:/tmp/conductor.db?busy_timeout=15000&journal_mode=WAL&synchronous=NORMAL", \
     "--conductor.workflow-message-queue.enabled=true"]
