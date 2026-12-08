plugins {
    id("java-platform")
    id("maven-publish")
}

group = "dev.weft"
version = rootProject.version

dependencies {
    constraints {
        // KMP root coordinates — Gradle Module Metadata resolves -android, -jvm, -iosarm64, -iossimulatorarm64, -wasm-js
        api("dev.weft:weft-core:${project.version}")
        api("dev.weft:weft-compose:${project.version}")
        // Explicit target coordinate alignment for non-GMM / enforcedPlatform consumers
        api("dev.weft:weft-core-android:${project.version}")
        api("dev.weft:weft-core-jvm:${project.version}")
        api("dev.weft:weft-compose-android:${project.version}")
        api("dev.weft:weft-compose-jvm:${project.version}")
    }
}

publishing {
    publications {
        create<MavenPublication>("bom") {
            from(components["javaPlatform"])
            artifactId = "weft-bom"
        }
    }
    repositories {
        maven {
            name = "GitHubPackages"
            url = uri("https://maven.pkg.github.com/meraxes89/Weft")
            credentials {
                username = System.getenv("GITHUB_ACTOR") ?: findProperty("gpr.user")?.toString()
                password = System.getenv("GITHUB_TOKEN") ?: findProperty("gpr.key")?.toString()
            }
        }
    }
}
