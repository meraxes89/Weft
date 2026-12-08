pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    // Allow Kotlin Multiplatform Node/Yarn/Binaryen toolchains (wasmJs) without FAIL_ON_PROJECT_REPOS errors.
    repositoriesMode.set(RepositoriesMode.PREFER_SETTINGS)
    repositories {
        google()
        mavenCentral()
    }
}

rootProject.name = "weft-android"

include(":weft-core")
include(":weft-compose")
include(":weft-bom")
include(":sample-app")
