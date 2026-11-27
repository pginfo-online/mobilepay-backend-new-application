FROM eclipse-temurin:25-jdk-noble AS build
WORKDIR /build
COPY .mvn .mvn
COPY mvnw pom.xml ./
RUN ./mvnw -B -ntp dependency:go-offline
COPY src src
RUN ./mvnw -B -ntp -DskipTests package

FROM eclipse-temurin:25-jre-noble
RUN groupadd --system --gid 10001 mobilepay && useradd --system --uid 10001 --gid 10001 --no-create-home mobilepay
WORKDIR /opt/mobilepay
COPY --from=build --chown=10001:10001 /build/target/mobilepay-*-SNAPSHOT.jar app.jar
USER 10001:10001
EXPOSE 8080 9091
ENTRYPOINT ["java", "-XX:MaxRAMPercentage=70", "-XX:+ExitOnOutOfMemoryError", "-jar", "/opt/mobilepay/app.jar"]
