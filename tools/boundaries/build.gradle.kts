// The check of the permissions boundaries of the roles of a Terraform plan, run by the plan and apply jobs of
// deploy-lambda.yml: its jar, built by the job build-native, run there with the Java of the runner (no JDK set up).
// terraform show -json <plan> | java -jar tools/boundaries/build/libs/boundaries.jar
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.shadow)
    jacoco
}

dependencies {
    implementation(libs.serialization.json)
    testImplementation(kotlin("test"))
}

kotlin {
    jvmToolchain(25)
    // the default Java of the runners of GitHub (ubuntu-latest) is 17
    compilerOptions {
        jvmTarget = JvmTarget.JVM_17
        freeCompilerArgs.add("-Xjdk-release=17")
    }
}

tasks.withType<JavaCompile>().configureEach {
    options.release = 17
}

jacoco {
    toolVersion = libs.versions.jacoco.get()
}

tasks.shadowJar {
    archiveFileName = "boundaries.jar"
    manifest {
        attributes("Main-Class" to "org.litote.motis.boundaries.CheckBoundariesKt")
    }
}

tasks.test {
    useJUnitPlatform()
}
