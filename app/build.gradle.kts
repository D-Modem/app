plugins {
    alias(libs.plugins.android.application)
    // (AGP 9 compiles Kotlin itself: no kotlin-android plugin)
    alias(libs.plugins.kotlin.compose)
}

/** git's output in [dir] for [args], or null (no git, not a checkout) */
fun git(dir: File, vararg args: String): String? = runCatching {
    providers.exec {
        workingDir = dir
        commandLine("git", *args)
        isIgnoreExitValue = true
    }.let { r -> if (r.result.get().exitValue == 0) r.standardOutput.asText.get().trim() else null }
}.getOrNull()

/** a checkout's short commit, "-dirty" if its tracked files differ from it: "03a196a-dirty"; "unknown" if none */
fun commitOf(dir: File): String {
    val c = git(dir, "rev-parse", "--short=7", "HEAD") ?: return "unknown"
    val dirty = git(dir, "status", "--porcelain", "--untracked-files=no")?.isNotEmpty() ?: false
    return if (dirty) "$c-dirty" else c
}

// the ABIs built (native code and proot): all four, or -Pdmodem.abis=x86_64 (comma-separated) for fewer,
// as CI's emulator job has it
val appAbis = providers.gradleProperty("dmodem.abis").orNull
    ?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }
    ?: listOf("arm64-v8a", "armeabi-v7a", "x86_64", "x86")

// signing from the environment, as CI has it (android.yml): ANDROID_KEYSTORE_FILE (a PKCS12 keystore),
// ANDROID_KEYSTORE_PASSWORD, ANDROID_KEY_ALIAS and ANDROID_KEY_PASSWORD (the store's if empty: PKCS12 has one).
// Without them, debug builds take the SDK's own debug key and release builds are unsigned.
val signingEnv = listOf("ANDROID_KEYSTORE_FILE", "ANDROID_KEYSTORE_PASSWORD", "ANDROID_KEY_ALIAS", "ANDROID_KEY_PASSWORD")
    .associateWith { providers.environmentVariable(it).orNull?.takeIf { v -> v.isNotEmpty() } }
val signingKeystore = signingEnv["ANDROID_KEYSTORE_FILE"]?.let { file(it) }?.takeIf { it.isFile }
    ?.takeIf { signingEnv["ANDROID_KEYSTORE_PASSWORD"] != null && signingEnv["ANDROID_KEY_ALIAS"] != null }

android {
    namespace = "org.dmodem.app.android"
    compileSdk = 37
    ndkVersion = "29.0.14206865"

    defaultConfig {
        applicationId = "org.dmodem.app.android"
        minSdk = 26
        targetSdk = 37
        versionCode = 1
        versionName = "0.1.0"

        // the build, in the log when the modem starts (BuildInfo): the commits, and -Pdmodem.special=<name>
        // for a build that isn't a plain one (a test of one change, say)
        buildConfigField("String", "COMMIT", "\"${commitOf(rootProject.projectDir)}\"")
        buildConfigField("String", "DMODEM_COMMIT", "\"${commitOf(rootProject.file("external/D-Modem"))}\"")
        buildConfigField("String", "SPECIAL", "\"${providers.gradleProperty("dmodem.special").orNull?.replace("\"", "") ?: ""}\"")

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        ndk {
            abiFilters += appAbis
        }
        externalNativeBuild {
            cmake {
                // only the app's libraries (the modem's, the local shell's ptys, the SSH client's): not dmodemd or D-Modem's other programs
                targets += listOf("dmodem_jni", "dmodem_pty", "dmodem_ssh_jni")
                arguments += listOf("-DANDROID_STL=c++_static")
                // (a special build's name for the native code too: "led-probe" probes the Agere's LEDs)
                providers.gradleProperty("dmodem.special").orNull?.let { arguments += "-DDMODEM_SPECIAL=$it" }
            }
        }
    }

    sourceSets {
        getByName("main") {
            // proot, built for each ABI (below)
            jniLibs.directories.add(layout.buildDirectory.dir("proot/jniLibs").get().asFile.path)
        }
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.31.6"
        }
    }

    signingConfigs {
        if (signingKeystore != null) {
            // the one keystore CI gives both: its debug key for a pull request's builds, the release
            // environment's for main's and tags' release build
            for (name in listOf("debug", "release")) {
                maybeCreate(name).apply {
                    storeFile = signingKeystore
                    storeType = "PKCS12"
                    storePassword = signingEnv["ANDROID_KEYSTORE_PASSWORD"]
                    keyAlias = signingEnv["ANDROID_KEY_ALIAS"]
                    keyPassword = signingEnv["ANDROID_KEY_PASSWORD"] ?: signingEnv["ANDROID_KEYSTORE_PASSWORD"]
                }
            }
        }
    }

    buildTypes {
        release {
            if (signingKeystore != null) signingConfig = signingConfigs.getByName("release")
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    testOptions {
        unitTests.isIncludeAndroidResources = true
        unitTests.all {
            // UTF-8 file names, as Android has them (the JVM takes its file name encoding from the locale)
            it.environment("LC_ALL", "C.UTF-8")
            it.environment("LANG", "C.UTF-8")
            // two test JVMs at once: the line tests (fax, the peer line, SIP) mostly wait on their
            // lines' pace, not the CPU; their ports are the system's, but for SipFaxTest's (one class)
            it.maxParallelForks = 2
        }
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    packaging {
        resources {
            // (dependencies each carry these: one is enough, the licences are in the app's)
            excludes += setOf("META-INF/LICENSE.md", "META-INF/NOTICE.md", "META-INF/LICENSE-notice.md", "META-INF/versions/9/OSGI-INF/MANIFEST.MF")
            pickFirsts += setOf("META-INF/INDEX.LIST")
        }
        jniLibs {
            // extracted when installed: proot and its loader (libproot*.so) are programs, run from the
            // native library directory, the one place Android 10 on lets an app run its own programs
            useLegacyPackaging = true
        }
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

dependencies {
    // the terminal and the rest the iOS app shares (Kotlin Multiplatform: its JVM side)
    implementation(project(":shared"))
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    // USB serial adapters (FTDI, CP210x, CH34x, PL2303, CDC-ACM): the modem as a serial port on one
    implementation(libs.usb.serial)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.datastore.preferences)
    // the Linux systems' root file systems (.tar.xz)
    implementation(libs.xz)
    // SSH keys made, read and used for the agent: BouncyCastle (Android's own "BC" is cut down:
    // the full one is registered at start); the SSH client itself is native-ssh, on libssh
    implementation(libs.bcprov)
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.ui.tooling.preview)
    implementation(libs.compose.material3)
    implementation(libs.compose.material.icons)
    debugImplementation(libs.compose.ui.tooling)

    testImplementation(libs.junit)
    testImplementation(libs.robolectric)
    testImplementation(libs.androidx.test.core)
    // an SSH server for the SSH client's tests
    testImplementation(libs.mina.sshd.core)
    testImplementation(libs.bcpkix)
    testImplementation(platform(libs.compose.bom))
    testImplementation(libs.compose.ui.test.junit4)
    debugImplementation(libs.compose.ui.test.manifest)
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.test.ext.junit)
}

// native-ssh's JNI library for this machine, for the JVM's unit tests (cmake, a C compiler and a JDK's headers)
val hostSshDir = layout.buildDirectory.dir("host-ssh")
val buildHostSsh = tasks.register<Exec>("buildHostSsh") {
    description = "Builds native-ssh's JNI library for the build host, for the unit tests"
    inputs.dir(rootProject.file("native-ssh"))
    outputs.file(hostSshDir.map { it.file(System.mapLibraryName("dmodem_ssh_jni")) })
    val dir = hostSshDir.get().asFile.path
    commandLine(
        "sh", "-c",
        "cmake -S \"$1\" -B \"$2\" -DDMODEM_SSH_JNI=ON -DCMAKE_BUILD_TYPE=Release && cmake --build \"$2\" --target dmodem_ssh_jni -j4",
        "sh", rootProject.file("native-ssh").path, dir,
    )
}

// Robolectric's Android framework jars (android-all-instrumented, about 200 MB each), one for each SDK
// that a test's @Config names (app/src/test). Gradle downloads them, with its retries and its cache
// (CI's setup-gradle keeps the cache). Robolectric then runs offline from their directory.
// Without this, Robolectric downloads them itself during the tests, and Maven Central's rate limit
// (HTTP 429) makes each Robolectric test fail.
// A new SDK in a test's @Config: add its jar here. Robolectric's DefaultSdkProvider gives the version
// for its release (libs.versions.toml): "<Android version>-robolectric-<build>-i<instrumentation>".
// -ProbolectricRepoUrl=<a Maven mirror>: Robolectric downloads them itself from that mirror instead.
// (one configuration for each jar: in one configuration, Gradle keeps only the highest version of a module)
val robolectricJars = mapOf(
    // SDK 28 (Android 9) and SDK 35 (Android 15), Robolectric 4.17's jars
    28 to "org.robolectric:android-all-instrumented:9-robolectric-4913185-2-i7",
    35 to "org.robolectric:android-all-instrumented:15-robolectric-13954326-i7",
).map { (sdk, jar) ->
    configurations.create("robolectricJarsSdk$sdk") {
        isTransitive = false
        isCanBeConsumed = false
    }.also { dependencies.add(it.name, jar) }
}
val robolectricJarsDir = layout.buildDirectory.dir("robolectric-jars")
val syncRobolectricJars = tasks.register<Sync>("syncRobolectricJars") {
    description = "Copies Robolectric's Android framework jars to one directory, for its offline mode"
    from(robolectricJars)
    into(robolectricJarsDir)
}
val robolectricRepoUrl = providers.gradleProperty("robolectricRepoUrl").orNull
tasks.withType<Test>().configureEach {
    if (robolectricRepoUrl != null) {
        systemProperty("robolectric.dependency.repo.url", robolectricRepoUrl)
    } else {
        dependsOn(syncRobolectricJars)
        systemProperty("robolectric.offline", "true")
        systemProperty("robolectric.dependency.dir", robolectricJarsDir.get().asFile.path)
    }
    // the SSH client's JNI library built for the host (native-ssh), for the SSH tests
    dependsOn(buildHostSsh)
    systemProperty("java.library.path", hostSshDir.get().asFile.path)
    // each test named as it starts in CI's log, so a test that hangs is the last one started
    if (System.getenv("CI") != null) testLogging { events("started", "failed", "skipped") }
}

// The AT command reference (docs/at_commands.pdf in the app's assets): D-Modem's own manual, the one of the
// core in external/D-Modem, copied at each build. The app has no copy of its own in git, thus the manual in
// the app is always the manual of the core that the app builds.

/** Copies D-Modem's AT command reference (its docs/at_commands.pdf) into a generated assets directory. */
abstract class AtReferenceTask : DefaultTask() {
    /** D-Modem's PDF (external/D-Modem/docs/at_commands.pdf), or no file when the submodule is not there */
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val source: ConfigurableFileCollection

    /** the generated assets directory: the PDF goes to docs/at_commands.pdf in it */
    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    /** Copies the PDF, or stops the build when the D-Modem submodule is not there. */
    @TaskAction
    fun copy() {
        val pdf = source.files.singleOrNull()?.takeIf { it.isFile }
            ?: throw GradleException(
                "D-Modem's AT command reference (external/D-Modem/docs/at_commands.pdf) is not there: " +
                    "git submodule update --init external/D-Modem",
            )
        val out = outputDir.get().asFile
        out.deleteRecursively()
        pdf.copyTo(out.resolve("docs/at_commands.pdf"))
    }
}

androidComponents {
    onVariants { variant ->
        val name = variant.name.replaceFirstChar { it.uppercase() }
        val task = tasks.register<AtReferenceTask>("atReference$name") {
            description = "Copies D-Modem's AT command reference into the $name assets"
            source.from(rootProject.file("external/D-Modem/docs/at_commands.pdf"))
        }
        variant.sources.assets?.addGeneratedSourceDirectory(task, AtReferenceTask::outputDir)
    }
}

// proot and its loader for the local shell's Linux (native-proot/build.sh: Termux's proot, external/proot)
val prootAbis = appAbis
val buildProot = tasks.register("buildProot") {
    description = "Builds proot and its loader for each ABI with the NDK"
}
for (abi in prootAbis) {
    val t = tasks.register<Exec>("buildProot_$abi") {
        val out = layout.buildDirectory.dir("proot/jniLibs/$abi")
        val work = layout.buildDirectory.dir("proot/work/$abi")
        inputs.dir(rootProject.file("external/proot/src"))
        inputs.dir(rootProject.file("native-proot"))
        outputs.dir(out)
        environment("PROOT_WORK", work.get().asFile.path)
        commandLine(
            rootProject.file("native-proot/build.sh").path, abi, out.get().asFile.path,
            androidComponents.sdkComponents.ndkDirectory.get().asFile.path,
        )
    }
    buildProot.configure { dependsOn(t) }
}
tasks.named("preBuild") { dependsOn(buildProot) }
