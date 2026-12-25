FROM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /workspace
ENV MAVEN_OPTS="-Djava.net.preferIPv4Stack=true"
COPY pom.xml ./
COPY src ./src
RUN mvn -B -ntp -Dmaven.test.skip=true package

FROM eclipse-temurin:21-jre-noble
WORKDIR /app
COPY --from=build /workspace/target/equipops-backend-0.1.0-SNAPSHOT.jar /app/app.jar
COPY java.security.properties /app/java.security.properties
RUN chmod 444 /app/app.jar /app/java.security.properties
USER 10001:10001
EXPOSE 8080
ENTRYPOINT ["java", "-Djava.security.properties=/app/java.security.properties", "-XX:MaxRAMPercentage=70", "-jar", "/app/app.jar"]