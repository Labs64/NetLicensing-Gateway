# syntax=docker/dockerfile:1
FROM --platform=$BUILDPLATFORM maven:3.9-eclipse-temurin-25 AS build
WORKDIR /build
COPY pom.xml .
RUN mvn -B -q dependency:go-offline
COPY src ./src
RUN mvn -B -q package -DskipTests && java -Djarmode=tools -jar target/gateway.jar extract --layers --destination /extracted

FROM eclipse-temurin:25-jre-alpine
# No VOLUME for /data: Docker would create one without a name, and nobody would notice that the real one is missing.
RUN adduser -S -u 10001 gateway && mkdir /data && chown 10001 /data
COPY --chmod=755 docker/gateway /usr/local/bin/gateway
WORKDIR /opt/gateway
COPY --from=build /extracted/dependencies/ ./
COPY --from=build /extracted/spring-boot-loader/ ./
COPY --from=build /extracted/snapshot-dependencies/ ./
COPY --from=build /extracted/application/ ./
USER 10001
EXPOSE 8080
HEALTHCHECK --interval=10s --timeout=3s --start-period=30s --start-interval=1s \
    CMD wget -q -O /dev/null http://127.0.0.1:8080/actuator/health || exit 1
ENTRYPOINT ["java", "-jar", "gateway.jar"]
