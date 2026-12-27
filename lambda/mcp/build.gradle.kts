// The MCP function: function URL events run through a Ktor engine without socket, guarded by RequestGuard
plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
    jacoco
}

dependencies {
    api(project(":lambda:common"))
    implementation(libs.mcp.server)
    implementation(libs.motis.client)
    implementation(libs.ktor.server.core)
    implementation(libs.kotlin.logging)

    testImplementation(kotlin("test"))
    testImplementation(libs.ktor.client.mock)
}

kotlin {
    jvmToolchain(25)
}

jacoco {
    toolVersion = libs.versions.jacoco.get()
}

tasks.test {
    useJUnitPlatform()
    // the environment of the Lambda created by createMcpLambda (McpLambdaTest), which calls no server
    environment("MOTIS_APP_CONTACT", "https://example.org/tests")
    environment("MOTIS_BASE_URL", "https://motis.test/")
}
