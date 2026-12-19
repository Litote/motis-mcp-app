// The Mastodon bot: answers the mentions asking for departures or a journey with the image of the result
// (core/render/SharedImages), through mastodon-ktor-sdk. Run by the Lambda (lambda/BotLambda) and by the server in Docker
// (docker/Bots.kt).
plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
    jacoco
    application
    // MockMastodon and PushSender, for the tests of lambda/bot as well
    `java-test-fixtures`
}

dependencies {
    implementation(project(":core"))
    api(libs.mastodon.sdk.read)
    api(libs.mastodon.sdk.send)
    api(libs.mastodon.sdk.push)
    api(libs.mastodon.sdk.configuration)
    implementation(libs.ktor.server.core)
    implementation(libs.serialization.json)
    implementation(libs.kotlin.logging)

    testImplementation(kotlin("test"))
    // the logs of the tests, read by those checking what is logged
    testImplementation(libs.logback)
    testFixturesApi(libs.ktor.client.mock)
}

kotlin {
    jvmToolchain(25)
}

// Enrolment of a bot account: ./gradlew :mastodon-bot:run --args="--bot <id> --server <host> --endpoint <url>"
// (the token of the account in MASTODON_TOKEN)
application {
    mainClass = "org.litote.motis.mastodon.EnrollKt"
}

jacoco {
    toolVersion = libs.versions.jacoco.get()
}

tasks.test {
    useJUnitPlatform()
}

// Used by the Dockerfile, through :docker:resolveInstallDistDependencies: downloads, in a layer of its own, what the
// compilation of the bot needs for installDist (not the tests nor the tools)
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
