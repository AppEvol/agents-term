import com.appevol.agentsterm.buildlogic.RepoBuildMetadata
import com.appevol.agentsterm.buildlogic.RepoBuildMetadata.gradlePropOrEnv
import java.io.File

plugins {
    id("agentsterm.android.application")
    id("agentsterm.android.compose")
    alias(libs.plugins.google.devtools.ksp)
    alias(libs.plugins.dependency.analysis)
}

val ciVersionCode = gradlePropOrEnv("appVersionCode", "APP_VERSION_CODE")?.toIntOrNull() ?: 1
val repoMajorMinorVersion =
    RepoBuildMetadata.readRepoMajorMinorVersion(
        providers,
        rootProject.layout.projectDirectory.file("VERSION"),
    )
val ciVersionName = gradlePropOrEnv("appVersionName", "APP_VERSION_NAME") ?: repoMajorMinorVersion
val daemonReleaseBaseUrl =
    gradlePropOrEnv("daemonReleaseBaseUrl", "AGENTSTERM_DAEMON_RELEASE_BASE_URL")
        ?: "https://github.com/AppEvol/agents-term/releases/latest/download"
val defaultAppReleasesBaseUrl = "https://github.com/AppEvol/agents-term/releases"
val releaseE2eAppReleasesBaseUrl =
    providers.gradleProperty("agentsterm.releaseE2eAppReleasesBaseUrl").orNull?.trim()?.takeIf {
        it.isNotEmpty()
    } ?: defaultAppReleasesBaseUrl
val expectedDaemonReleaseTag =
    gradlePropOrEnv("expectedDaemonReleaseTag", "AGENTSTERM_EXPECTED_DAEMON_RELEASE_TAG")
        ?: RepoBuildMetadata.extractPinnedDaemonReleaseTag(daemonReleaseBaseUrl)
        ?: ""
val expectedDaemonBuildHash =
    gradlePropOrEnv("expectedDaemonBuildHash", "AGENTSTERM_EXPECTED_DAEMON_BUILD_HASH")
        ?: RepoBuildMetadata.computeDaemonBuildHash(
            providers,
            rootProject.layout.projectDirectory.dir("daemon"),
        )
val daemonReleaseSigningPubkeySpkiB64 =
    RepoBuildMetadata.readDaemonSigningPubkeySpkiB64(
        providers,
        rootProject.layout.projectDirectory.file("daemon/src/release_signing.pub"),
    )

// "record" rewrites the golden images of the screenshot tests; anything else verifies them.
val goldensMode = providers.gradleProperty("goldens").orNull
// Optional directory containing CI-generated unobfuscated `baseline-prof.txt` (and optional
// `startup-prof.txt`) to merge into `release` and `benchmark` APKs at build time.
val resolvedBaselineProfileDir =
    gradlePropOrEnv("agentsterm.baselineProfileDir", "AGENTSTERM_BASELINE_PROFILE_DIR")?.let { raw
        ->
        val candidate = File(raw)
        val resolved = if (candidate.isAbsolute) candidate else rootProject.file(raw)
        require(resolved.isDirectory) {
            "Configured agentsterm.baselineProfileDir does not exist or is not a directory: ${resolved.path}"
        }
        resolved.canonicalFile
    }

// Robolectric needs Java 21 to run its Android SDK 36 sandbox, so unit tests always run on a
// Java 21 toolchain, whichever JDK runs Gradle. Gradle uses an installed JDK 21 if it finds one
// and otherwise downloads one (foojay resolver in settings.gradle.kts).
val unitTestJavaVersion = 21
val unitTestJavaLauncher = javaToolchains.launcherFor {
    languageVersion = JavaLanguageVersion.of(unitTestJavaVersion)
}

val resolvedDebugKeystore = RepoBuildMetadata.resolveDebugKeystore(rootDir)

fun quoteJavaStringLiteral(value: String): String =
    buildString(value.length + 2) {
        append('"')
        for (ch in value) {
            when (ch) {
                '\\' -> append("\\\\")
                '"' -> append("\\\"")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> {
                    if (ch < ' ' || ch == '\u007f') {
                        append("\\u%04x".format(ch.code))
                    } else {
                        append(ch)
                    }
                }
            }
        }
        append('"')
    }

android {
    namespace = "com.appevol.agentsterm"

    defaultConfig {
        applicationId = "com.appevol.agentsterm"
        versionCode = ciVersionCode
        versionName = ciVersionName
        buildConfigField(
            "String",
            "DAEMON_RELEASE_BASE_URL",
            quoteJavaStringLiteral(daemonReleaseBaseUrl),
        )
        buildConfigField(
            "String",
            "EXPECTED_DAEMON_BUILD_HASH",
            quoteJavaStringLiteral(expectedDaemonBuildHash),
        )
        buildConfigField(
            "String",
            "EXPECTED_DAEMON_RELEASE_TAG",
            quoteJavaStringLiteral(expectedDaemonReleaseTag),
        )
        buildConfigField(
            "String",
            "DAEMON_RELEASE_SIGNING_PUBKEY_SPKI_B64",
            quoteJavaStringLiteral(daemonReleaseSigningPubkeySpkiB64),
        )
        buildConfigField("boolean", "BENCHMARK_HARNESS_ENABLED", "false")
        // True only for the official non-debug release APK, which follows the official update
        // channel instead of every main build.
        buildConfigField("boolean", "OFFICIAL_RELEASE_BUILD", "false")
        buildConfigField(
            "String",
            "APP_RELEASES_BASE_URL",
            quoteJavaStringLiteral(defaultAppReleasesBaseUrl),
        )

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    // Do not remove or modify these signingConfigs. They are necessary for building, installing,
    // and updating Android apps in AI Studio.
    signingConfigs {
        create("release") {
            val keystorePath = System.getenv("KEYSTORE_PATH") ?: "$rootDir/my-upload-key.jks"
            storeFile = file(keystorePath)
            storePassword = System.getenv("STORE_PASSWORD")
            keyAlias = "upload"
            keyPassword = System.getenv("KEY_PASSWORD")
        }
        create("debugConfig") {
            storeFile = resolvedDebugKeystore ?: file("$rootDir/debug.keystore")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
    }

    buildTypes {
        release {
            isCrunchPngs = false
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
            // Do not remove or modify this signingConfig assignment. It is necessary for Android
            // apps in
            // AI Studio.
            signingConfig = signingConfigs.getByName("release")
            buildConfigField("boolean", "OFFICIAL_RELEASE_BUILD", "true")
        }
        debug {
            // Lets the debug app install next to the official release app, which is signed with
            // a different key.
            applicationIdSuffix = ".debug"
            // Use debugConfig when a repo/main-worktree debug.keystore is available; otherwise
            // fall back to AGP's default debug signing config so fresh clones/worktrees build
            // without manual keystore setup.
            signingConfig =
                if (resolvedDebugKeystore != null) {
                    signingConfigs.getByName("debugConfig")
                } else {
                    signingConfigs.getByName("debug")
                }
        }
        create("benchmark") {
            initWith(buildTypes.getByName("release"))
            isDebuggable = false
            signingConfig =
                if (resolvedDebugKeystore != null) {
                    signingConfigs.getByName("debugConfig")
                } else {
                    signingConfigs.getByName("debug")
                }
            matchingFallbacks += listOf("release")
            buildConfigField("boolean", "BENCHMARK_HARNESS_ENABLED", "true")
            buildConfigField("boolean", "OFFICIAL_RELEASE_BUILD", "false")
        }
        // R8-minified, resource-shrunk, non-debuggable variant matching `release`
        // (`OFFICIAL_RELEASE_BUILD=true`, no benchmark harness) but signed with the debug keystore
        // so PR CI can verify the minified APK end-to-end without `RELEASE_KEYSTORE_BASE64`.
        create("releaseE2e") {
            initWith(buildTypes.getByName("release"))
            isDebuggable = false
            signingConfig =
                if (resolvedDebugKeystore != null) {
                    signingConfigs.getByName("debugConfig")
                } else {
                    signingConfigs.getByName("debug")
                }
            matchingFallbacks += listOf("release")
            buildConfigField("boolean", "BENCHMARK_HARNESS_ENABLED", "false")
            buildConfigField("boolean", "OFFICIAL_RELEASE_BUILD", "true")
            buildConfigField(
                "String",
                "APP_RELEASES_BASE_URL",
                quoteJavaStringLiteral(releaseE2eAppReleasesBaseUrl),
            )
        }
        // Unminified, non-debuggable variant used exclusively by `BaselineProfileGenerator` so
        // ART records unobfuscated class/method signatures that R8 can rewrite for `release` and
        // `benchmark` builds.
        create("benchmarkProfile") {
            initWith(buildTypes.getByName("benchmark"))
            isMinifyEnabled = false
            isShrinkResources = false
        }
    }
    buildFeatures {
        buildConfig = true
    }
    sourceSets {
        getByName("test") {
            // Share golden markdown sample fixtures owned by :ui-markdown with :app pipeline tests.
            resources.directories.add("../ui/markdown/src/test/resources")
        }
        getByName("benchmarkProfile") {
            java.directories.add("src/benchmark/java")
            kotlin.directories.add("src/benchmark/java")
            manifest.srcFile("src/benchmark/AndroidManifest.xml")
        }
        if (resolvedBaselineProfileDir != null) {
            getByName("release") {
                baselineProfiles.directories.add(resolvedBaselineProfileDir.path)
            }
            getByName("benchmark") {
                baselineProfiles.directories.add(resolvedBaselineProfileDir.path)
            }
        }
    }
    testOptions {
        unitTests {
            isIncludeAndroidResources = true
            all { test ->
                test.javaLauncher = unitTestJavaLauncher
                // Cap at 2 parallel JVM forks to speed up Robolectric/Compose suites while staying
                // within memory headroom on 16 GB CI runners.
                test.maxParallelForks =
                    (Runtime.getRuntime().availableProcessors() / 2).coerceIn(1, 2)
                val ghosttyHostLibDir =
                    rootProject.file("android/feature/terminal/build/ghostty-vt/host").absolutePath
                val existingLibPath = System.getProperty("java.library.path").orEmpty()
                test.systemProperty(
                    "java.library.path",
                    if (existingLibPath.isNotEmpty()) {
                        "$ghosttyHostLibDir${File.pathSeparator}$existingLibPath"
                    } else {
                        ghosttyHostLibDir
                    },
                )
                // Golden image tests (MarkdownGoldenTest, ChromeGoldenTest) compare against
                // src/test/snapshots.
                // `-Pgoldens=record` writes new golden images instead of comparing.
                val record = goldensMode == "record"
                test.systemProperty("roborazzi.test.record", record)
                test.systemProperty("roborazzi.test.verify", !record)
                test.inputs.dir("src/test/snapshots").withPathSensitivity(PathSensitivity.RELATIVE)
                test.inputs
                    .dir(rootProject.file("contracts"))
                    .withPathSensitivity(PathSensitivity.RELATIVE)
                test.systemProperty(
                    "agentsterm.contractsDir",
                    rootProject.file("contracts/wire-v1").absolutePath,
                )
                if (record) test.outputs.upToDateWhen { false }
            }
        }
    }
    packaging {
        resources {
            excludes +=
                listOf(
                    "META-INF/DEPENDENCIES",
                    "META-INF/LICENSE",
                    "META-INF/LICENSE.txt",
                    "META-INF/NOTICE",
                    "META-INF/NOTICE.txt",
                    "META-INF/INDEX.LIST",
                    "META-INF/versions/9/OSGI-INF/MANIFEST.MF",
                )
        }
    }
    dependenciesInfo {
        includeInApk = false
        includeInBundle = true
    }
}

dependencies {
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.annotation)
    implementation(libs.androidx.compose.animation)
    implementation(libs.androidx.compose.foundation)
    implementation(libs.androidx.compose.material.icons.core)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.runtime)
    implementation(libs.androidx.compose.runtime.saveable)
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel)
    implementation(libs.androidx.lifecycle.viewmodel.savedstate)
    implementation(libs.androidx.metrics.performance)
    implementation(project(":core-attachments"))
    implementation(project(":core-data"))
    implementation(project(":core-markdown"))
    implementation(project(":core-sync"))
    implementation(project(":core-terminal"))
    implementation(project(":core-trace"))
    implementation(project(":core-ui"))
    implementation(project(":feature-desktop"))
    implementation(project(":feature-reminders"))
    implementation(project(":feature-terminal"))
    implementation(project(":ui-markdown"))
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.moshi)
    implementation(libs.mwiede.jsch)
    implementation(libs.okhttp)
    implementation(libs.okio)
    runtimeOnly(libs.androidx.compose.runtime.tracing)
    runtimeOnly(libs.androidx.profileinstaller)
    runtimeOnly(libs.androidx.tracing.perfetto.binary)
    runtimeOnly(libs.kotlinx.coroutines.android)
    testImplementation(libs.androidx.compose.ui.test.junit4)
    testImplementation(libs.androidx.core)
    testImplementation(libs.androidx.junit)
    testImplementation(libs.androidx.savedstate)
    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.okhttp.mockwebserver)
    testImplementation(libs.robolectric)
    testImplementation(libs.roborazzi)
    androidTestImplementation(platform(libs.androidx.compose.bom))
    androidTestImplementation(libs.androidx.compose.ui.test.junit4)
    androidTestImplementation(libs.androidx.core)
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.androidx.runner)
    androidTestImplementation(libs.androidx.test.monitor)
    androidTestImplementation(libs.junit)
    androidTestImplementation(libs.okhttp.mockwebserver)
    androidTestImplementation(libs.sshd.core)
    androidTestRuntimeOnly(libs.slf4j.simple)
    debugRuntimeOnly(libs.androidx.compose.ui.test.manifest)
    "ksp"(libs.moshi.kotlin.codegen)
}

tasks.withType<Test>().configureEach { dependsOn(":feature-terminal:buildGhosttyVtHostNative") }
