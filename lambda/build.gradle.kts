import java.security.MessageDigest

plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
    jacoco
    alias(libs.plugins.graalvm.native)
}

// The executable of the functions (GraalVM native image): the handler of each function chooses its Lambda (Main.kt)
dependencies {
    implementation(project(":lambda:common"))
    implementation(project(":lambda:mcp"))
    implementation(project(":lambda:feeds"))
    implementation(project(":lambda:bot"))
    implementation(libs.kotlin.logging)
    implementation(libs.lambda.runtime)
    // logback (reflection, XML configuration) replaced by slf4j-simple, logging to stderr (CloudWatch)
    runtimeOnly(libs.slf4j.simple)

    testImplementation(kotlin("test"))
    testImplementation(libs.ktor.client.mock)
}

kotlin {
    jvmToolchain(25)
}

// Dev tooling outside the production code: the replay of the MCP requests of the `tracing` task
val tracingSourceSet = sourceSets.create("tracing")
configurations[tracingSourceSet.implementationConfigurationName].extendsFrom(configurations.implementation.get())
configurations[tracingSourceSet.runtimeOnlyConfigurationName].extendsFrom(configurations.runtimeOnly.get())
dependencies {
    // the mock of a Mastodon server and the Web Push sender of the tracing of the bots (tracingBot)
    tracingSourceSet.implementationConfigurationName(testFixtures(project(":mastodon-bot")))
}
kotlin.target.compilations.named("tracing") {
    // access to the internal declarations of main (lambdaJson)
    associateWith(kotlin.target.compilations.getByName("main"))
}

/**
 * The classes of `StationNames.default` and `StationCodes.default`, kept in the heap of the native image, and the ones
 * their construction initializes.
 */
val stationTables: List<String> =
    listOf(
        "CityNames", "CityNames\$City", "CityNames\$Companion", "CodedStation", "PlaceSearchKt",
        "StationCodes", "StationCodes\$Companion", "StationCodes\$Default", "StationCodesKt",
        "StationNames", "StationNames\$Companion", "StationNames\$Default", "StationNames\$Known", "StationNames\$Station", "StationNamesKt",
    ).map { "org.litote.motis.mcp.dto.$it" } + listOf("kotlin.Pair", "kotlin.text.Regex", "kotlin.text.Regex\$Companion")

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
                // the tables of the stations, built here rather than during the first request of an instance
                "--initialize-at-build-time=${stationTables.joinToString(",")}",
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
            inputTaskNames.add("tracingBot")
            outputDirectories.add("src/main/resources/META-INF/native-image/org.litote/motis-mcp-lambda")
            mergeWithExisting.set(true)
        }
    }
}

// Records the reflection/resources metadata of the native image: `./gradlew :lambda:tracing :lambda:tracingBot -Pagent`
// then `./gradlew :lambda:metadataCopy` (in the GraalVM image, see infra/Makefile `trace`)
tasks.register<JavaExec>("tracing") {
    group = "graalvm"
    description = "Replays MCP requests through the Lambda handler (with -Pagent: under the native-image agent)."
    mainClass.set("org.litote.motis.mcp.lambda.TracingRunnerKt")
    classpath = tracingSourceSet.runtimeClasspath
    environment("MOTIS_APP_CONTACT", providers.environmentVariable("MOTIS_APP_CONTACT").getOrElse("https://github.com/Litote/motis-mcp-app"))
}

// The same for the Mastodon bots: a push and a sweep against a mock of a Mastodon server, without MOTIS
tasks.register<JavaExec>("tracingBot") {
    group = "graalvm"
    description = "Replays a push and a sweep through the bot handler (with -Pagent: under the native-image agent)."
    mainClass.set("org.litote.motis.mcp.lambda.BotTracingRunnerKt")
    classpath = tracingSourceSet.runtimeClasspath
}

/** Architecture of the build, named as the Lambda architectures: native-image compiles for the platform it runs on. */
val nativeArch: String = if (System.getProperty("os.arch") in setOf("aarch64", "arm64")) "arm64" else "x86_64"

/** The resvg library of the images (native/resvg), built for [nativeArch] by `./gradlew :core:buildResvg` or `make resvg`. */
val resvgLibrary = rootProject.layout.projectDirectory.file("native/build/$nativeArch/libresvg.so")

// The key of the native image in the cache of the CI (deploy-lambda.yml): nativeCompile is not cacheable by Gradle, and
// the executable (~90 MB) would swell the Gradle cache of every run. A hash of what native-image compiles, and with:
// the classpath (the reproducible jars of Gradle, the directories by relative path), the options of the binary, the
// GraalVM (its release file) and the versions of the build (plugin, metadata repository). Coarser than the inputs of
// the task, never finer: a change may miss the cache, not restore a stale executable.
tasks.register("nativeCompileKey") {
    group = "graalvm"
    description = "Writes the hash of the inputs of nativeCompile, the key of its executable in the cache of the CI."
    val binary = graalvmNative.binaries.named("main")
    val classpath = files(binary.map { it.classpath })
    val configurationDirectories = files(binary.map { it.configurationFileDirectories })
    val options = binary.map { b ->
        listOf(
            "imageName=${b.imageName.get()}",
            "mainClass=${b.mainClass.orNull}",
            "buildArgs=${b.buildArgs.get()}",
            "jvmArgs=${b.jvmArgs.get()}",
            "runtimeArgs=${b.runtimeArgs.get()}",
            "systemProperties=${b.systemProperties.get().toSortedMap()}",
            "sharedLibrary=${b.sharedLibrary.get()}",
            "quickBuild=${b.quickBuild.get()}",
            "debug=${b.debug.get()}",
            "fallback=${b.fallback.get()}",
        )
    }
    // native-image of GRAALVM_HOME, else of JAVA_HOME (toolchainDetection disabled)
    val graalvmRelease = providers.environmentVariable("GRAALVM_HOME")
        .orElse(providers.environmentVariable("JAVA_HOME"))
        .map { File(it, "release") }
    val buildFiles = files(
        rootProject.file("gradle/libs.versions.toml"),
        rootProject.file("gradle/wrapper/gradle-wrapper.properties"),
        rootProject.file("gradle.properties"),
        rootProject.file("settings.gradle.kts"),
        rootProject.file("build.gradle.kts"),
        project(":core").file("build.gradle.kts"),
        project(":lambda:common").file("build.gradle.kts"),
        project(":lambda:mcp").file("build.gradle.kts"),
        project(":lambda:feeds").file("build.gradle.kts"),
        project(":lambda:bot").file("build.gradle.kts"),
        project(":mastodon-bot").file("build.gradle.kts"),
        file("build.gradle.kts"),
    )
    val keyFile = layout.buildDirectory.file("native-compile-key.txt")
    val arch = nativeArch
    inputs.files(classpath, configurationDirectories, buildFiles)
    inputs.property("options", options)
    inputs.property("graalvmRelease", graalvmRelease.map { if (it.isFile) it.readText() else "none" })
    inputs.property("arch", arch)
    outputs.file(keyFile)
    doLast {
        val digest = MessageDigest.getInstance("SHA-256")
        fun update(text: String) = digest.update("$text\n".toByteArray())
        fun updateFiles(label: String, files: Iterable<File>) = files.forEach { root ->
            if (root.isDirectory) {
                root.walkTopDown().filter { it.isFile }.sortedBy { it.relativeTo(root).invariantSeparatorsPath }.forEach {
                    update("$label dir ${it.relativeTo(root).invariantSeparatorsPath}")
                    digest.update(it.readBytes())
                }
            } else if (root.isFile) {
                update("$label file ${root.name}")
                digest.update(root.readBytes())
            }
        }
        update("arch=$arch")
        options.get().forEach(::update)
        update(graalvmRelease.get().let { if (it.isFile) it.readText() else "none" })
        updateFiles("classpath", classpath)
        updateFiles("configuration", configurationDirectories)
        updateFiles("build", buildFiles)
        keyFile.get().asFile.writeText(digest.digest().joinToString("") { byte -> "%02x".format(byte) })
    }
}

tasks.register<Zip>("packageNative") {
    // when both are asked: the zip with the library just built
    mustRunAfter(":core:buildResvg")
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
        check(library.isFile) { "$library not found: build it first (./gradlew :core:buildResvg, or make resvg in infra/)" }
    }
}

// After :lambda:packageNative, with DynamoDB Local on localhost:8000 (see lambda/smoke-test/smoke-test.sh)
tasks.register<JavaExec>("smokeTest") {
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
