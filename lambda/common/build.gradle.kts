// What the functions of the Lambda share: the loop of the runtime, the events of the function URLs, the stores in
// DynamoDB and S3 configured from the environment (AwsConfig)
plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
    jacoco
}

dependencies {
    api(project(":core"))
    api(libs.serialization.json)
    implementation(libs.kotlin.logging)
    implementation(libs.lambda.runtime)
    // the client of MOTIS, in the gateway built for the functions (motisGateway)
    implementation(libs.motis.client)
    api(libs.aws.dynamodb)
    api(libs.aws.s3)

    testImplementation(kotlin("test"))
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
