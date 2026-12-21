pluginManagement {
    includeBuild("android/build-logic")
    repositories {
        google {
            content {
                includeGroupByRegex("com\\.android.*")
                includeGroupByRegex("com\\.google.*")
                includeGroupByRegex("androidx.*")
            }
        }
        maven(url = "https://maven-central.storage-download.googleapis.com/maven2/")
        mavenCentral()
        gradlePluginPortal()
    }
}

plugins { id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0" }

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        maven(url = "https://maven-central.storage-download.googleapis.com/maven2/")
        mavenCentral()
    }
}

rootProject.name = "AgentsTerm"

buildCache {
    local { isEnabled = true }
    val remoteUrl =
        providers
            .gradleProperty("agentsterm.remoteCacheUrl")
            .orElse(providers.environmentVariable("GRADLE_REMOTE_CACHE_URL"))
            .orNull
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
    if (remoteUrl != null) {
        val remoteUser =
            providers
                .gradleProperty("agentsterm.remoteCacheUser")
                .orElse(providers.environmentVariable("GRADLE_REMOTE_CACHE_USER"))
                .orNull
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
        val remotePassword =
            providers
                .gradleProperty("agentsterm.remoteCachePassword")
                .orElse(providers.environmentVariable("GRADLE_REMOTE_CACHE_PASSWORD"))
                .orNull
                ?.takeIf { it.isNotEmpty() }
        val remotePush =
            providers
                .gradleProperty("agentsterm.remoteCachePush")
                .orElse(providers.environmentVariable("GRADLE_REMOTE_CACHE_PUSH"))
                .map { it.equals("true", ignoreCase = true) }
                .orElse(false)
                .get()
        remote<HttpBuildCache> {
            url = uri(remoteUrl)
            isPush = remotePush
            isAllowInsecureProtocol = remoteUrl.startsWith("http://", ignoreCase = true)
            if (remoteUser != null && remotePassword != null) {
                credentials {
                    username = remoteUser
                    password = remotePassword
                }
            }
        }
    }
}

include(":app")

project(":app").projectDir = file("android/app")

include(":core-attachments")

project(":core-attachments").projectDir = file("android/core/attachments")

include(":core-data")

project(":core-data").projectDir = file("android/core/data")

include(":core-markdown")

project(":core-markdown").projectDir = file("android/core/markdown")

include(":core-sync")

project(":core-sync").projectDir = file("android/core/sync")

include(":core-terminal")

project(":core-terminal").projectDir = file("android/core/terminal")

include(":core-testing")

project(":core-testing").projectDir = file("android/core/testing")

include(":core-trace")

project(":core-trace").projectDir = file("android/core/trace")

include(":core-ui")

project(":core-ui").projectDir = file("android/core/ui")

include(":ui-markdown")

project(":ui-markdown").projectDir = file("android/ui/markdown")

include(":feature-desktop")

project(":feature-desktop").projectDir = file("android/feature/desktop")

include(":feature-reminders")

project(":feature-reminders").projectDir = file("android/feature/reminders")

include(":feature-terminal")

project(":feature-terminal").projectDir = file("android/feature/terminal")

include(":microbenchmark")

project(":microbenchmark").projectDir = file("android/benchmarks/micro")

include(":macrobenchmark")

project(":macrobenchmark").projectDir = file("android/benchmarks/macro")

include(":release-e2e")

project(":release-e2e").projectDir = file("android/release-e2e")
