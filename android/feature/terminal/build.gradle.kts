import java.io.File

plugins {
    id("agentsterm.android.library")
    id("agentsterm.android.compose")
    alias(libs.plugins.dependency.analysis)
}

android {
    namespace = "com.appevol.agentsterm.feature.terminal"
    sourceSets {
        getByName("main") {
            jniLibs.directories.add(
                layout.buildDirectory.dir("ghostty-vt/jniLibs").get().asFile.path,
            )
        }
    }
    testOptions {
        unitTests {
            isIncludeAndroidResources = true
            all { test ->
                val ghosttyHostLibDir =
                    layout.buildDirectory.dir("ghostty-vt/host").get().asFile.absolutePath
                val existingLibPath = System.getProperty("java.library.path").orEmpty()
                test.systemProperty(
                    "java.library.path",
                    if (existingLibPath.isNotEmpty()) {
                        "$ghosttyHostLibDir${File.pathSeparator}$existingLibPath"
                    } else {
                        ghosttyHostLibDir
                    },
                )
            }
        }
    }
}

dependencies {
    implementation(platform(libs.androidx.compose.bom))
    api(libs.androidx.compose.foundation)
    api(libs.androidx.compose.runtime)
    api(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.material.icons.core)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.runtime.saveable)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.compose)
    api(project(":core-data"))
    implementation(project(":core-sync"))
    api(project(":core-terminal"))
    implementation(project(":core-trace"))
    api(project(":core-ui"))
    api(libs.kotlinx.coroutines.core)
    implementation(libs.moshi)
    api(libs.okhttp)
    implementation(libs.okio)
    testImplementation(libs.androidx.compose.ui.test.junit4)
    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.okhttp.mockwebserver)
    testImplementation(libs.robolectric)
    debugRuntimeOnly(libs.androidx.compose.ui.test.manifest)
}

val buildGhosttyVtHostNative =
    tasks.register<Exec>("buildGhosttyVtHostNative") {
        description =
            "Builds libghostty-vt 1.1.0 and the host Linux JNI library for JVM unit tests."
        workingDir = rootProject.projectDir
        environment("GHOSTTY_VT_OUT_DIR", layout.buildDirectory.dir("ghostty-vt").get().asFile.path)
        commandLine(
            "bash",
            rootProject.file("scripts/build-libghostty-vt.sh").absolutePath,
            "--host-only",
        )
        inputs.file(file("src/main/jni/ghostty_vt_jni.c"))
        inputs.file(rootProject.file("scripts/build-libghostty-vt.sh"))
        outputs.file(layout.buildDirectory.file("ghostty-vt/host/libghostty_vt_jni.so"))
    }

val ghosttyVtAndroidAbis =
    providers
        .gradleProperty("agentsterm.ghosttyVtAbis")
        .map { raw ->
            val normalized =
                raw.split(",").map(String::trim).filter(String::isNotEmpty).joinToString(",")
            require(normalized.isNotEmpty()) {
                "agentsterm.ghosttyVtAbis must specify at least one Android ABI"
            }
            normalized
        }
        .orElse("arm64-v8a,x86_64,armeabi-v7a")

val buildGhosttyVtAndroidNative =
    tasks.register<Exec>("buildGhosttyVtAndroidNative") {
        description = "Cross-builds libghostty-vt 1.1.0 and the Android JNI libraries."
        workingDir = rootProject.projectDir
        val jniLibsDir = layout.buildDirectory.dir("ghostty-vt/jniLibs")
        val requestedAbis = ghosttyVtAndroidAbis.get()
        environment("GHOSTTY_VT_OUT_DIR", layout.buildDirectory.dir("ghostty-vt").get().asFile.path)
        environment("GHOSTTY_VT_ANDROID_ABIS", requestedAbis)
        commandLine(
            "bash",
            rootProject.file("scripts/build-libghostty-vt.sh").absolutePath,
            "--android-only",
        )
        doFirst {
            val allowed = requestedAbis.split(",").toSet()
            jniLibsDir.get().asFile.listFiles()?.forEach { child ->
                if (child.isDirectory && child.name !in allowed) {
                    child.deleteRecursively()
                }
            }
        }
        inputs.property("ghosttyVtAndroidAbis", requestedAbis)
        inputs.file(file("src/main/jni/ghostty_vt_jni.c"))
        inputs.file(rootProject.file("scripts/build-libghostty-vt.sh"))
        outputs.dir(jniLibsDir)
    }

tasks.withType<Test>().configureEach { dependsOn(buildGhosttyVtHostNative) }

tasks
    .matching { it.name.startsWith("merge") && it.name.endsWith("JniLibFolders") }
    .configureEach { dependsOn(buildGhosttyVtAndroidNative) }
