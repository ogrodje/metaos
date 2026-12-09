// CI's (.github/actions/toolchain, into ~/.gradle/init.d): Maven Central's artifacts from Google's mirror of it first,
// then from Maven Central itself. Central answers GitHub's runners 429 (Too Many Requests) when their shared addresses
// have asked too often, and a build then fails resolving, e.g. Playwright's 200 MB driver bundle, which a pull request's
// run downloads whenever the cache it restores hasn't got it. The mirror has what Central has, a little behind: what it
// hasn't got yet (404) comes from Central, as do the plugins' markers, from the Plugin Portal.
val mirror = "https://maven-central.storage-download.googleapis.com/maven2/"

beforeSettings {
    pluginManagement.repositories {
        maven(mirror) { name = "MavenCentralMirror" }
        gradlePluginPortal()
    }
}

allprojects {
    repositories {
        maven(mirror) { name = "MavenCentralMirror" }
    }
}
