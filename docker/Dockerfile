# The MetaOS app: the boot jar from `./gradlew bootJar`, split into Spring Boot's layers, on distroless.
# The jar is built outside (just push, .github/workflows/deploy.yml) - it is platform independent, so building the
# linux/amd64 image on an Apple silicon machine is a copy, not an emulated Gradle build.

# Extracting is unzipping, so it runs on the build machine's own platform
FROM --platform=$BUILDPLATFORM eclipse-temurin:25-jre AS layers
WORKDIR /layers
COPY build/libs/metaos.jar application.jar
RUN java -Djarmode=tools -jar application.jar extract --layers --destination extracted

FROM gcr.io/distroless/java25-debian13:nonroot
# ffprobe, which reads what's in an episode's video and audio (MediaProbe.kt): a static build, as distroless has no
# libraries to link to
COPY --from=mwader/static-ffmpeg:9.0.2 /ffprobe /usr/local/bin/ffprobe
WORKDIR /app
# Sentry's OpenTelemetry agent, from `./gradlew bootJar` (build/sentry), its version the SDK's: it traces what the SDK
# doesn't (the database, the calls out, GraphQL's operations), for the SDK, which Spring Boot's starter starts, not the
# agent (SENTRY_AUTO_INIT); without SENTRY_DSN nothing is sent. Nothing goes to OpenTelemetry's own exporters. Not
# Temporal's polls (gRPC), which never end, nor the scheduled tasks, e.g. the live updates' heartbeat every 25 s: each
# would be a trace of its own (Sentry.kt, BackgroundCallsUntraced)
COPY build/sentry/ ./sentry/
ENV SENTRY_AUTO_INIT=false \
    OTEL_TRACES_EXPORTER=none OTEL_METRICS_EXPORTER=none OTEL_LOGS_EXPORTER=none \
    OTEL_INSTRUMENTATION_GRPC_ENABLED=false OTEL_INSTRUMENTATION_SPRING_SCHEDULING_ENABLED=false
# Least to most often changing, so a code-only change pushes just the last layer over the tailnet
COPY --from=layers /layers/extracted/dependencies/ ./
COPY --from=layers /layers/extracted/spring-boot-loader/ ./
COPY --from=layers /layers/extracted/snapshot-dependencies/ ./
COPY --from=layers /layers/extracted/application/ ./

# 8080: the app and /mcp; 9090: actuator, when MANAGEMENT_SERVER_PORT=9090 (k8s/base/deployment-metaos.yaml)
EXPOSE 8080/tcp 9090/tcp
ENV JAVA_TOOL_OPTIONS="-XX:MaxRAMPercentage=75.0"
# Conscrypt (Cloud Storage's TLS) and Unleash's engine (Flags.kt, from /tmp) load native libraries, which a future Java
# blocks without native access. The agent adds to the boot classpath, which class data sharing warns about, sharing
# only the JDK's classes anyway: off
ENTRYPOINT ["java", "--enable-native-access=ALL-UNNAMED", "-Xshare:off", "-javaagent:/app/sentry/sentry-agent.jar", "-jar", "application.jar"]
