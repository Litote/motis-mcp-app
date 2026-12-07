plugins {
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
}

dependencyResolutionManagement {
    repositories {
        mavenCentral()
    }
}

rootProject.name = "motis-mcp-app"

include(":core")
include(":docker")
include(":lambda")
include(":tools:station-names")
