# syntax=docker/dockerfile:1

FROM eclipse-temurin:21-jdk-jammy AS builder
WORKDIR /workspace

# 先复制构建脚本与依赖声明，利用缓存层加速增量构建
COPY gradlew settings.gradle.kts build.gradle.kts ./
COPY gradle ./gradle
RUN chmod +x ./gradlew

COPY platform ./platform
COPY bounded-contexts ./bounded-contexts
COPY app ./app

RUN --mount=type=cache,target=/root/.gradle \
    ./gradlew :app:kmp3-app:bootJar --no-daemon --console=plain && \
    JAR_FILE=$(find app/kmp3-app/build/libs -maxdepth 1 -name '*.jar' ! -name '*-plain.jar' | head -n 1) && \
    test -n "$JAR_FILE" && \
    cp "$JAR_FILE" /workspace/app.jar

FROM eclipse-temurin:21-jre-alpine AS runtime
WORKDIR /app

RUN apk add --no-cache curl tzdata && \
    addgroup -S kmp && adduser -S kmp -G kmp

ENV TZ=Asia/Shanghai \
    SERVER_PORT=8080 \
    JAVA_OPTS="-Xms256m -Xmx512m -XX:MaxMetaspaceSize=160m -XX:+UseSerialGC -Djava.security.egd=file:/dev/./urandom"

COPY --from=builder --chown=kmp:kmp /workspace/app.jar /app/app.jar

USER kmp
EXPOSE 8080

HEALTHCHECK --interval=15s --timeout=5s --start-period=45s --retries=5 \
    CMD curl -fsS http://127.0.0.1:${SERVER_PORT}/actuator/health | grep -q '"status":"UP"' || exit 1

ENTRYPOINT ["sh", "-c", "exec java $JAVA_OPTS -jar /app/app.jar --server.port=${SERVER_PORT}"]
