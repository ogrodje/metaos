plugins {
    kotlin("jvm") version "2.4.21"
    id("org.springframework.boot") version "4.2.0"
    id("io.spring.dependency-management") version "1.1.7"
    id("org.jetbrains.kotlin.plugin.spring") version "2.4.21"
}

group = "si.ogrodje.clipper"
version = "0.0.1"

repositories {
    mavenCentral()
}

// MetaOS's (../build.gradle.kts), whose workflows call the clipper's activities
val temporalVersion = "1.41.1"
// OpenCV's Java bindings with its natives (openpnp's build, which has FaceDetectorYN, YuNet's detector); and Skia,
// through JetBrains' Skiko, which phase 0 compared Java2D with, for the overlays (src/spike, README.md)
val openCvVersion = "4.9.0-0"
val skikoVersion = "0.156.1"

// OpenCV's jar has its natives for nine platforms, 110 MB; the image runs on linux/amd64 only, so the boot jar gets
// Linux's alone, as the scrapers' gets Playwright's driver
val openCv = configurations.create("openCv") { isTransitive = false }

dependencies {
    openCv("org.openpnp:opencv:$openCvVersion")
}

val linuxOpenCv = tasks.register<Jar>("linuxOpenCv") {
    description = "OpenCV's jar with only the natives for linux/amd64, for the boot jar."
    destinationDirectory = layout.buildDirectory.dir("opencv")
    archiveFileName = "opencv-$openCvVersion-linux.jar"
    from({ zipTree(openCv.singleFile) }) {
        exclude("META-INF/MANIFEST.MF")
        exclude("nu/pattern/opencv/osx/**", "nu/pattern/opencv/windows/**", "nu/pattern/opencv/linux/ARMv7/**",
            "nu/pattern/opencv/linux/ARMv8/**", "nu/pattern/opencv/linux/x86_32/**")
    }
}

dependencies {
    implementation("org.jetbrains.kotlin:kotlin-reflect")
    implementation("org.springframework.boot:spring-boot-starter-webmvc")
    implementation("org.springframework.boot:spring-boot-starter-actuator")
    runtimeOnly("io.micrometer:micrometer-registry-prometheus")
    implementation("tools.jackson.module:jackson-module-kotlin")
    // Sentry, as MetaOS's (../build.gradle.kts, the same version): errors and warnings, off without SENTRY_DSN
    implementation("io.sentry:sentry-spring-boot-4:8.66.0")
    implementation("io.sentry:sentry-logback:8.66.0")

    // The camera analysis and the render are activities of MetaOS's workflows (Clips.kt in MetaOS), which the clipper
    // works on (Activities.kt); as MetaOS's, whose version this has to stay at
    implementation("io.temporal:temporal-spring-boot-starter:$temporalVersion")
    implementation("io.temporal:temporal-sdk:$temporalVersion")
    implementation("com.fasterxml.jackson.module:jackson-module-kotlin")
    implementation("com.fasterxml.jackson.datatype:jackson-datatype-jsr310")
    testImplementation("io.temporal:temporal-testing:$temporalVersion")

    // Faces, with YuNet (Faces.kt)
    implementation("org.openpnp:opencv:$openCvVersion")

    testImplementation("org.springframework.boot:spring-boot-starter-test")
    testImplementation("org.jetbrains.kotlin:kotlin-test-junit5")
}

kotlin {
    jvmToolchain(25)
    compilerOptions {
        freeCompilerArgs.addAll("-Xjsr305=strict")
        javaParameters = true
    }
}

tasks.withType<Test> {
    useJUnitPlatform()
    testLogging { events("passed", "skipped", "failed") }
    systemProperty("user.timezone", "UTC")
    // As in the image: no display, so Java2D draws headless
    systemProperty("java.awt.headless", "true")
    // OpenCV loads its natives
    jvmArgs("--enable-native-access=ALL-UNNAMED")
    // The golden images are written again with -Pgolden (OverlayGoldenTest)
    if (project.hasProperty("golden")) systemProperty("clipper.golden.update", "true")
    maxHeapSize = "2g"
}

springBoot {
    mainClass = "si.ogrodje.clipper.ClipperKt"
}

// Fixed name, so docker/clipper.Dockerfile doesn't depend on the version; Linux's natives alone
tasks.named<org.springframework.boot.gradle.tasks.bundling.BootJar>("bootJar") {
    archiveFileName = "clipper.jar"
    // The name, not the script's value, in the filter: the configuration cache can't keep a lambda that holds the script
    val wholeOpenCv = "opencv-$openCvVersion.jar"
    setClasspath(classpath!!.filter { it.name != wholeOpenCv } + files(linuxOpenCv))
}

// The same jar from the same sources, so the image of an unchanged clipper is the same image, which a deploy leaves be
tasks.withType<AbstractArchiveTask>().configureEach {
    isPreserveFileTimestamps = false
    isReproducibleFileOrder = true
}

// Renders a clip as the worker would, from a local or https video and its words, into a folder:
// ./gradlew -p clipper render --args='<video> <words.json> <spec.json> <out dir> [PREVIEW|FINAL]' (README.md)
tasks.register<JavaExec>("render") {
    group = "application"
    description = "Renders a clip spec from a video and its words into a folder, as the worker would."
    classpath = sourceSets["main"].runtimeClasspath
    mainClass = "si.ogrodje.clipper.RenderKt"
    jvmArgs("--enable-native-access=ALL-UNNAMED", "-Djava.awt.headless=true")
    workingDir = rootProject.projectDir
}

// Phase 0's spike, apart from the worker, which doesn't ship it: the overlays drawn with Skia too, to compare with
// Java2D's (README.md). Skiko's natives need libGL and libX11, which the image hasn't got.
val spike = sourceSets.create("spike") {
    compileClasspath += sourceSets["main"].output + sourceSets["main"].compileClasspath
    runtimeClasspath += output + compileClasspath + sourceSets["main"].runtimeClasspath
}

dependencies {
    "spikeImplementation"("org.jetbrains.skiko:skiko-awt:$skikoVersion")
    "spikeRuntimeOnly"("org.jetbrains.skiko:skiko-awt-runtime-linux-x64:$skikoVersion")
    "spikeRuntimeOnly"("org.jetbrains.skiko:skiko-awt-runtime-macos-arm64:$skikoVersion")
}

// Draws each part with both renderers, side by side, and times them: ./gradlew -p clipper overlays --args='<out dir>'
tasks.register<JavaExec>("overlays") {
    group = "application"
    description = "Draws each style's parts with Java2D and with Skia, side by side, and times them."
    classpath = spike.runtimeClasspath
    mainClass = "si.ogrodje.clipper.overlay.SpikeKt"
    jvmArgs("--enable-native-access=ALL-UNNAMED", "-Djava.awt.headless=true")
}
