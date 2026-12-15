// The MCP server run as a process (stdio or Streamable HTTP): the application of the Docker image (Dockerfile) and of
// the installations from source. The server itself is in :core.
plugins {
    alias(libs.plugins.kotlin.jvm)
    jacoco
    alias(libs.plugins.shadow)
    application
}

dependencies {
    implementation(project(":core"))
    implementation(project(":mastodon-bot"))
    implementation(libs.mcp.server)
    implementation(libs.motis.client)
    implementation(libs.ktor.server.core)
    implementation(libs.serialization.json)
    implementation(libs.ktor.server.cio)
    implementation(libs.ktor.server.cors)
    implementation(libs.ktor.server.compression)
    implementation(libs.kotlin.logging)
    runtimeOnly(libs.logback)

    testImplementation(kotlin("test"))
    testImplementation(testFixtures(project(":mastodon-bot")))
}

kotlin {
    jvmToolchain(25)
}

application {
    mainClass = "org.litote.motis.mcp.MainKt"
    applicationName = "motis-mcp-app"
    // the warnings and errors of the JVM (unified logging) go to stdout by default: stdout is the MCP transport in stdio
    // mode, they would corrupt it. Sent to stderr, as the logs of the server.
    // --enable-native-access: resvg, the rasterizer of the images, is called with the FFM API (render/Resvg.kt)
    applicationDefaultJvmArgs = listOf("-Xlog:disable", "-Xlog:all=warning:stderr", "--enable-native-access=ALL-UNNAMED")
}

jacoco {
    toolVersion = libs.versions.jacoco.get()
}

tasks.test {
    useJUnitPlatform()
}

// Used by the Dockerfile: downloads, in a layer of its own, only what installDist needs (not the tests nor the tools,
// unlike resolveAllDependencies), those of core and of the Mastodon bot included (their compiler plugins)
tasks.register("resolveInstallDistDependencies") {
    notCompatibleWithConfigurationCache("resolves configurations")
    dependsOn(":core:resolveInstallDistDependencies", ":mastodon-bot:resolveInstallDistDependencies")
    doLast {
        listOf(
            "compileClasspath",
            "runtimeClasspath",
            "kotlinCompilerClasspath",
            "kotlinCompilerPluginClasspathMain",
            "kotlinBuildToolsApiClasspath",
        ).forEach { configurations.getByName(it).resolve() }
    }
}
