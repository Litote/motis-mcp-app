// The function refreshing the real-time feeds of the SNCF into DynamoDB (infra/feeds.tf)
plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
    jacoco
}

dependencies {
    api(project(":lambda:common"))
    implementation(libs.kotlin.logging)
    // the engine of the feeds, a parameter with a default value of MotisMcpConfig.sncfFeedRefresher
    implementation(libs.ktor.client.core)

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
}
