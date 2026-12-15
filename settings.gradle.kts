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
include(":lambda:common")
include(":lambda:feeds")
include(":lambda:mcp")
include(":lambda:bot")
include(":mastodon-bot")
include(":tools:boundaries")
include(":tools:station-names")
