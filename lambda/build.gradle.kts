plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
    jacoco
    alias(libs.plugins.graalvm.native)
}

dependencies {
    implementation(project(":server"))
    implementation(libs.mcp.server)
    implementation(libs.motis.client)
    implementation(libs.ktor.server.core)
    implementation(libs.serialization.json)
    implementation(libs.kotlin.logging)
    implementation(libs.lambda.runtime)
    // logback (reflection, XML configuration) replaced by slf4j-simple, logging to stderr (CloudWatch)
    runtimeOnly(libs.slf4j.simple)

    testImplementation(kotlin("test"))
    testImplementation(libs.ktor.client.mock)
}

configurations.all {
    // Lambda: no socket server, CORS handled by the function URL
    exclude(group = "io.ktor", module = "ktor-server-cio")
    exclude(group = "io.ktor", module = "ktor-server-cio-jvm")
    exclude(group = "io.ktor", module = "ktor-server-cors")
    exclude(group = "io.ktor", module = "ktor-server-cors-jvm")
    exclude(group = "ch.qos.logback")
}

kotlin {
    jvmToolchain(25)
}

// Dev tooling outside the production code: the replay of the MCP requests of the `tracing` task
val tracingSourceSet = sourceSets.create("tracing")
configurations[tracingSourceSet.implementationConfigurationName].extendsFrom(configurations.implementation.get())
configurations[tracingSourceSet.runtimeOnlyConfigurationName].extendsFrom(configurations.runtimeOnly.get())
kotlin.target.compilations.named("tracing") {
    // access to the internal declarations of main (lambdaJson)
    associateWith(kotlin.target.compilations.getByName("main"))
}

graalvmNative {
    // The toolchain of the build (GraalVM image of `make build`): no toolchain detection
    toolchainDetection.set(false)
    binaries {
        named("main") {
            // name required by the provided.al2023 runtime
            imageName.set("bootstrap")
            mainClass.set("org.litote.motis.mcp.lambda.MainKt")
            buildArgs.addAll(
                "--initialize-at-build-time=io.github.oshai.kotlinlogging",
                "--enable-url-protocols=https,http",
                "--enable-native-access=ALL-UNNAMED",
                "--no-fallback",
                "-H:+ReportExceptionStackTraces",
                // the dates of the images in their languages (render/Messages.kt): only the locale of the build otherwise
                "-H:IncludeLocales=cs,da,de,el,en,es,fi,fr,hu,it,nb,nl,pl,pt,pt-PT,ro,ru,sv,tr,uk",
                // The heap stops at 60% of the Lambda memory (default 80%): with the image and the threads, 80% went
                // past the memory of the function, which froze until its timeout instead of collecting
                "-R:MaximumHeapSizePercent=60",
            )
        }
    }
    metadataRepository {
        enabled.set(true)
    }
    agent {
        defaultMode.set("standard")
        metadataCopy {
            inputTaskNames.add("tracing")
            outputDirectories.add("src/main/resources/META-INF/native-image/org.litote/motis-mcp-lambda")
            mergeWithExisting.set(true)
        }
    }
}

// Records the reflection/resources metadata of the native image: `./gradlew :lambda:tracing -Pagent` then
// `./gradlew :lambda:metadataCopy` (in the GraalVM image, see infra/Makefile `trace`)
val tracing by tasks.registering(JavaExec::class) {
    group = "graalvm"
    description = "Replays MCP requests through the Lambda handler (with -Pagent: under the native-image agent)."
    mainClass.set("org.litote.motis.mcp.lambda.TracingRunnerKt")
    classpath = tracingSourceSet.runtimeClasspath
    environment("MOTIS_APP_CONTACT", providers.environmentVariable("MOTIS_APP_CONTACT").getOrElse("https://github.com/Litote/motis-mcp-app"))
}

/** Architecture of the build, named as the Lambda architectures: native-image compiles for the platform it runs on. */
val nativeArch: String = if (System.getProperty("os.arch") in setOf("aarch64", "arm64")) "arm64" else "x86_64"

/** The resvg library of the images (native/resvg), built for [nativeArch] by `./gradlew :server:buildResvg` or `make resvg`. */
val resvgLibrary = rootProject.layout.projectDirectory.file("native/build/$nativeArch/libresvg.so")

val packageNative by tasks.registering(Zip::class) {
    // when both are asked: the zip with the library just built
    mustRunAfter(":server:buildResvg")
    group = "build"
    description = "Packages the native executable as a provided.al2023 Lambda zip, with the resvg library in lib/."
    dependsOn("nativeCompile")
    archiveFileName.set("lambda.zip")
    destinationDirectory.set(layout.buildDirectory.dir("libs"))
    from(layout.buildDirectory.dir("native/nativeCompile")) {
        include("bootstrap")
        filePermissions { unix("755") }
    }
    // lib/ is in the LD_LIBRARY_PATH of the Lambda runtime: Resvg.load() finds it by name
    from(resvgLibrary) { into("lib") }
    val library = resvgLibrary.asFile
    doFirst {
        check(library.isFile) { "$library not found: build it first (./gradlew :server:buildResvg, or make resvg in infra/)" }
    }
}

// After :lambda:packageNative, with DynamoDB Local on localhost:8000 (see lambda/smoke-test/smoke-test.sh)
val smokeTest by tasks.registering(JavaExec::class) {
    group = "verification"
    description = "Runs the native executable in the Lambda runtime image, with MOTIS mocked."
    mainClass.set("org.litote.motis.mcp.lambda.MockMotisServerKt")
    classpath = sourceSets["test"].runtimeClasspath
    args(file("smoke-test/smoke-test.sh"), layout.buildDirectory.file("native/nativeCompile/bootstrap").get().asFile, resvgLibrary.asFile)
}

jacoco {
    toolVersion = libs.versions.jacoco.get()
}

tasks.test {
    useJUnitPlatform()
}
