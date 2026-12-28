plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
    jacoco
}

dependencies {
    implementation(libs.mcp.server)
    implementation(libs.motis.client)
    implementation(libs.ktor.server.core)
    implementation(libs.ktor.client.okhttp)
    implementation(libs.serialization.json)
    implementation(libs.serialization.protobuf)
    implementation(libs.kotlin.logging)

    testImplementation(kotlin("test"))
    testImplementation(libs.mcp.client)
    testImplementation(libs.ktor.client.mock)
    // the logs of the tests, on stderr (logback-test.xml)
    testRuntimeOnly(libs.logback)
}

// APP_VERSION (MCP serverInfo, User-Agent sent to MOTIS): MOTIS_APP_VERSION when set, else the project version. The
// Lambda receives its version (release and commit) from Terraform at run time: built from the same code, its native
// image is the same from one deploy to the next, and is restored from the cache of the CI (deploy-lambda.yml)
val generateAppInfo = tasks.register("generateAppInfo") {
    group = "build"
    description = "Generates APP_VERSION: MOTIS_APP_VERSION when set, else the project version."
    val appVersion = version.toString()
    val outputDir = layout.buildDirectory.dir("generated/appInfo/kotlin")
    inputs.property("appVersion", appVersion)
    outputs.dir(outputDir)
    doLast {
        val file = outputDir.get().file("org/litote/motis/mcp/AppInfo.kt").asFile
        file.parentFile.mkdirs()
        file.writeText(
            """
            |package org.litote.motis.mcp
            |
            |val APP_VERSION: String = System.getenv("MOTIS_APP_VERSION")?.takeIf { it.isNotBlank() } ?: "$appVersion"
            |""".trimMargin(),
        )
    }
}

kotlin {
    jvmToolchain(25)
    sourceSets.main {
        kotlin.srcDir(generateAppInfo)
    }
}

// --- UI views (ui/, TypeScript + Vite): each view is bundled into a single HTML file served as a ui:// resource ---

val uiDir = rootProject.layout.projectDirectory.dir("ui")

// The Gradle daemon may not see the PATH of the shell (nvm...): npm is resolved from the PATH of the build invocation,
// or given with -Pnpm=/path/to/npm.
val invocationPath: String = providers.environmentVariable("PATH").getOrElse("")
val npm: String =
    providers.gradleProperty("npm").orNull
        ?: invocationPath.split(File.pathSeparator).map { File(it, "npm") }.firstOrNull { it.canExecute() }?.absolutePath
        ?: "npm"

// npm is a script run by `node` (#!/usr/bin/env node), installed beside it: its directory first in the PATH, for an npm
// given with -Pnpm outside the PATH of the build (e.g. nvm, loaded only by the interactive shells)
val buildPath: String =
    listOfNotNull(File(npm).takeIf { it.isAbsolute }?.parent, invocationPath.ifEmpty { null }).joinToString(File.pathSeparator)

val npmInstall = tasks.register<Exec>("npmInstall") {
    group = "ui"
    description = "Installs the UI dependencies."
    workingDir = uiDir.asFile
    environment("PATH", buildPath)
    commandLine(npm, "ci", "--no-audit", "--no-fund")
    inputs.file(uiDir.file("package-lock.json"))
    outputs.dir(uiDir.dir("node_modules"))
}

val buildUi = tasks.register<Exec>("buildUi") {
    group = "ui"
    description = "Bundles the MCP App views into single HTML files."
    dependsOn(npmInstall)
    workingDir = uiDir.asFile
    environment("PATH", buildPath)
    commandLine(npm, "run", "build")
    inputs.dir(uiDir.dir("src"))
    inputs.files(uiDir.file("package.json"), uiDir.file("build.mjs"), uiDir.file("tsconfig.json"))
    outputs.dir(uiDir.dir("dist"))
}

tasks.processResources {
    from(buildUi) {
        include("*.html")
        into("ui")
    }
    // the texts of the views, also those of the images (render/Messages.kt)
    from(uiDir.dir("src/shared/locales")) {
        include("*.json")
        into("render/locales")
    }
    // the logos of the brands and the pictograms of the lines of the SNCF boards, also drawn by the images (GPL v3: with
    // their license)
    from(uiDir.dir("src/shared/sncf")) {
        include("*.svg", "LICENSE")
        into("render/sncf")
    }
    // the titles of the pages of the views without an assistant (render/ViewPages.kt): those of the web viewer
    val viewerLocales = rootProject.file("web/src/locales")
    doFirst {
        // a missing directory is skipped by from(): pages titled with their keys (a Docker build context without it)
        check(viewerLocales.resolve("en.json").isFile) { "Missing $viewerLocales: texts of the pages /v" }
    }
    from(viewerLocales) {
        include("*.json")
        into("render/viewer")
    }
    // the logo of the web chat, given inline to the clients (serverInfo.icons): also on self-hosted instances
    from(rootProject.file("web/public")) {
        include("logo.svg", "logo-128.png")
        into("logo")
    }
}

jacoco {
    toolVersion = libs.versions.jacoco.get()
}

// --- resvg, the rasterizer of the images (native/resvg): built in Docker for the platform of the build ---

/** Architecture of the build, named as the Lambda architectures (x86_64, arm64). */
val nativeArch: String = if (System.getProperty("os.arch") in setOf("aarch64", "arm64")) "arm64" else "x86_64"
val resvgDir = rootProject.layout.projectDirectory.dir("native/build/$nativeArch")

tasks.register<Exec>("buildResvg") {
    group = "build"
    description = "Builds libresvg.so for the platform of the build (Docker), in native/build/<arch>."
    workingDir = rootProject.projectDir
    commandLine("docker", "build", "--output", "type=local,dest=native/build/$nativeArch", "native/resvg")
    inputs.file(rootProject.file("native/resvg/Dockerfile"))
    outputs.dir(resvgDir)
}

tasks.test {
    useJUnitPlatform()
    // the tests of the rasterization run when libresvg.so is built (buildResvg), and are skipped otherwise
    jvmArgs("--enable-native-access=ALL-UNNAMED")
    environment("MOTIS_RESVG_LIBRARY", resvgDir.file("libresvg.so").asFile.absolutePath)
    // an input: the results of a run without the library (rasterization skipped) are not reused once it is built;
    // files rather than file, which fails on a missing file even optional
    inputs.files(resvgDir.file("libresvg.so")).optional().withPathSensitivity(PathSensitivity.NONE).withPropertyName("resvgLibrary")
    // when both are asked (./gradlew :core:buildResvg check): with the library just built
    mustRunAfter("buildResvg")
}

// Used by the Dockerfile, through :docker:resolveInstallDistDependencies: downloads, in a layer of its own, what the
// compilation of core needs for installDist (not the tests nor the tools)
tasks.register("resolveInstallDistDependencies") {
    notCompatibleWithConfigurationCache("resolves configurations")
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
