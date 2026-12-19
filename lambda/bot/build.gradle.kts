// The function of the Mastodon bots (infra/bot.tf, docs/MASTODON-BOT.md): their pushes and the sweep of their mentions
plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
    jacoco
}

dependencies {
    api(project(":lambda:common"))
    implementation(project(":mastodon-bot"))
    // the MCP server in the process, whose tools draw the images (SharedImages)
    implementation(libs.mcp.server)
    implementation(libs.aws.ssm)
    // the calls to the Mastodon servers of the installation in self-service (SelfService)
    implementation(libs.ktor.client.okhttp)
    implementation(libs.kotlin.logging)

    testImplementation(kotlin("test"))
    testImplementation(testFixtures(project(":mastodon-bot")))
}

kotlin {
    jvmToolchain(25)
}

jacoco {
    toolVersion = libs.versions.jacoco.get()
}

tasks.test {
    useJUnitPlatform()
    // the DynamoDB tests (aws/) run against DynamoDB Local when set (CI service): an input, not to reuse the results of a
    // run without it
    inputs.property("dynamodbLocalEndpoint", providers.environmentVariable("DYNAMODB_LOCAL_ENDPOINT").orElse(""))
}
