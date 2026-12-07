pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
    }
}

rootProject.name = "WeftBenchApp"

includeBuild("../android") {
    dependencySubstitution {
        substitute(module("dev.weft:weft-core")).using(project(":weft-core"))
        substitute(module("dev.weft:weft-compose")).using(project(":weft-compose"))
    }
}

include(":app")
