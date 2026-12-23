# Build
FROM eclipse-temurin:21-jdk AS build
WORKDIR /app
COPY .mvn .mvn
COPY mvnw pom.xml ./
RUN ./mvnw -B -q dependency:go-offline
COPY src src
RUN ./mvnw -B -q package -DskipTests

# Run: an MCP stdio server, so start it with `docker run -i`
FROM eclipse-temurin:21-jre
RUN useradd --system --uid 10001 mcp
USER mcp
COPY --from=build /app/target/actuator-mcp-server.jar /app/actuator-mcp-server.jar
ENTRYPOINT ["java", "-jar", "/app/actuator-mcp-server.jar"]
