plugins {
    kotlin("jvm") version "2.4.21"
    id("org.springframework.boot") version "4.2.0"
    id("io.spring.dependency-management") version "1.1.7"
    id("org.jetbrains.kotlin.plugin.spring") version "2.4.21"
}

group = "si.ogrodje.patreon"
version = "0.0.1"

repositories {
    mavenCentral()
}

// Playwright's version is also the browsers' in its image (k8s/base/deployment-patreon-gateway.yaml): keep them alike
val playwrightVersion = "1.65.1"

// MetaOS's (../build.gradle.kts), whose workflows call the gateway's activities
val temporalVersion = "1.41.1"

// Playwright's driver-bundle is Node.js for five platforms, 200 MB of the boot jar's 240; the image runs on linux/amd64
// only, so the boot jar gets a copy with Linux's alone (driver/linux, which DriverJar picks on x86_64). Runs from
// Gradle (tests, login) keep the whole bundle, for the Mac they run on.
val driverBundle = configurations.create("driverBundle") { isTransitive = false }

dependencies {
    driverBundle("com.microsoft.playwright:driver-bundle:$playwrightVersion")
}

val linuxDriverBundle = tasks.register<Jar>("linuxDriverBundle") {
    description = "Playwright's driver-bundle with only the Node.js for linux/amd64, for the boot jar."
    destinationDirectory = layout.buildDirectory.dir("driver-bundle")
    archiveFileName = "driver-bundle-$playwrightVersion-linux.jar"
    from({ zipTree(driverBundle.singleFile) }) {
        exclude("META-INF/MANIFEST.MF")
        exclude("driver/mac/**", "driver/mac-arm64/**", "driver/linux-arm64/**", "driver/win32_x64/**")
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

    // Patreon's web app, signed in as the bot, for what its API can't do (Browser.kt)
    implementation("com.microsoft.playwright:playwright:$playwrightVersion")

    // Changes in Patreon are MetaOS's workflows' activities, which the gateway works on (Activities.kt); as MetaOS's,
    // whose version this has to stay at
    implementation("io.temporal:temporal-spring-boot-starter:$temporalVersion")
    implementation("io.temporal:temporal-sdk:$temporalVersion")
    implementation("com.fasterxml.jackson.module:jackson-module-kotlin")
    testImplementation("io.temporal:temporal-testing:$temporalVersion")

    testImplementation("org.springframework.boot:spring-boot-starter-test")
    testImplementation("org.springframework.boot:spring-boot-starter-webmvc-test")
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
}

// The gateway, not Login.kt's main
springBoot {
    mainClass = "si.ogrodje.patreon.PatreonGatewayKt"
}

// Fixed name, so docker/patreon-gateway.Dockerfile doesn't depend on the version
tasks.named<org.springframework.boot.gradle.tasks.bundling.BootJar>("bootJar") {
    archiveFileName = "patreon-gateway.jar"
    // The name, not the script's value, in the filter: the configuration cache can't keep a lambda that holds the script
    val wholeBundle = "driver-bundle-$playwrightVersion.jar"
    setClasspath(classpath!!.filter { it.name != wholeBundle } + files(linuxDriverBundle))
}

// The same jar from the same sources, so the image of an unchanged gateway is the same image, which a deploy leaves be
// (.github/workflows/deploy.yml): no restart, no job cut short
tasks.withType<AbstractArchiveTask>().configureEach {
    isPreserveFileTimestamps = false
    isReproducibleFileOrder = true
}

// Signs the bot in to Patreon in a browser you can see, and saves its session (Login.kt, README.md)
tasks.register<JavaExec>("login") {
    group = "application"
    description = "Signs the bot in to Patreon in a visible browser and saves the session to state/session.json."
    classpath = sourceSets["main"].runtimeClasspath
    mainClass = "si.ogrodje.patreon.LoginKt"
    args = listOf(providers.gradleProperty("session").getOrElse("state/session.json"))
    standardInput = System.`in`
}
