# clipper (clipper/): its boot jar from `./gradlew -p clipper bootJar`, on distroless Java as the app's
# (docker/Dockerfile), whose layers it shares, with static ffmpeg and ffprobe, as distroless has no package manager.
# OpenCV's natives are in the jar, Linux x86_64's only (clipper/build.gradle.kts), so the image is linux/amd64's, as
# CI builds them all; it unpacks them, and YuNet's model, to /tmp as it starts.

# Extracting is unzipping, so it runs on the build machine's own platform
FROM --platform=$BUILDPLATFORM eclipse-temurin:25-jre AS layers
WORKDIR /layers
COPY clipper/build/libs/clipper.jar application.jar
RUN java -Djarmode=tools -jar application.jar extract --layers --destination extracted && mkdir /scratch

FROM gcr.io/distroless/java25-debian13:nonroot
# ffmpeg cuts, crops, overlays and encodes; ffprobe reads the source: static builds, the same version as the app's
# ffprobe, with libx264, AAC and loudnorm
COPY --from=mwader/static-ffmpeg:9.0.2 /ffmpeg /usr/local/bin/ffmpeg
COPY --from=mwader/static-ffmpeg:9.0.2 /ffprobe /usr/local/bin/ffprobe

# The heap a quarter of the pod's memory: ffmpeg, beside it, takes the most, decoding and encoding at once. IPv4
# first, as the cluster's egress has no IPv6 (ffmpeg falls back to it by itself). A home fontconfig can keep its cache
# in, as Java2D asks it once. Each render works in /scratch, an emptyDir in k8s, here for a plain `docker run`
ENV JAVA_TOOL_OPTIONS="-XX:MaxRAMPercentage=25.0 -Djava.net.preferIPv4Stack=true -Djava.io.tmpdir=/tmp -Djava.awt.headless=true" \
    HOME=/tmp \
    FFMPEG=/usr/local/bin/ffmpeg \
    FFPROBE=/usr/local/bin/ffprobe \
    CLIPPER_SCRATCH=/scratch
COPY --from=layers --chown=1001:1001 /scratch /scratch

WORKDIR /app
# Least to most often changing, so a code-only change pushes just the last layer
COPY --from=layers /layers/extracted/dependencies/ ./
COPY --from=layers /layers/extracted/spring-boot-loader/ ./
COPY --from=layers /layers/extracted/snapshot-dependencies/ ./
COPY --from=layers /layers/extracted/application/ ./

USER 1001:1001
EXPOSE 8092/tcp
# OpenCV loads its natives
ENTRYPOINT ["java", "--enable-native-access=ALL-UNNAMED", "-jar", "application.jar"]
