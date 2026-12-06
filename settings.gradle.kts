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
        mavenCentral()
        gradlePluginPortal()
    }
}

plugins { id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0" }

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
    }
}

rootProject.name = "AgentsTerm"

include(":app")

project(":app").projectDir = file("android/app")

include(":core-data")

project(":core-data").projectDir = file("android/core/data")

include(":core-markdown")

project(":core-markdown").projectDir = file("android/core/markdown")

include(":core-terminal")

project(":core-terminal").projectDir = file("android/core/terminal")

include(":core-trace")

project(":core-trace").projectDir = file("android/core/trace")

include(":microbenchmark")

project(":microbenchmark").projectDir = file("android/benchmarks/micro")

include(":macrobenchmark")

project(":macrobenchmark").projectDir = file("android/benchmarks/macro")

include(":release-e2e")

project(":release-e2e").projectDir = file("android/release-e2e")
