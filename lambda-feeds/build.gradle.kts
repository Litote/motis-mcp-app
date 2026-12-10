// The function refreshing the real-time feeds of the SNCF into DynamoDB (infra/feeds.tf)
plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
    jacoco
}

dependencies {
    api(project(":lambda-common"))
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
}
