// MAVEN_CENTRAL_MIRROR (CI: Google's mirror of Maven Central): a mirror that Gradle tries before Maven
// Central itself, whose rate limit (HTTP 429) refuses downloads from CI's runners
// (pluginManagement comes first in a settings script: it reads the variable itself)
pluginManagement {
    repositories {
        google()
        System.getenv("MAVEN_CENTRAL_MIRROR")?.takeIf { it.isNotEmpty() }?.let { maven(it) }
        mavenCentral()
        gradlePluginPortal()
    }
}
val mavenCentralMirror: String? = providers.environmentVariable("MAVEN_CENTRAL_MIRROR").orNull?.takeIf { it.isNotEmpty() }
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentralMirror?.let { maven(it) }
        mavenCentral()
        // usb-serial-for-android (USB serial adapters' drivers) is on JitPack only: JitPack for it alone
        exclusiveContent {
            forRepository { maven("https://jitpack.io") }
            filter { includeGroup("com.github.mik3y") }
        }
    }
}
rootProject.name = "dmodem-android"
include(":app")
// what the Android app and the iOS app share: Kotlin Multiplatform (JVM, iOS)
include(":shared")
