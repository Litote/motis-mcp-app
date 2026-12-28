import java.util.Properties

plugins {
    alias(libs.plugins.kotlin.jvm) apply false
    alias(libs.plugins.kotlin.serialization) apply false
    alias(libs.plugins.shadow) apply false
    alias(libs.plugins.graalvm.native) apply false
    alias(libs.plugins.sonarqube)
    jacoco
}

jacoco {
    toolVersion = libs.versions.jacoco.get()
}

allprojects {
    group = providers.gradleProperty("GROUP").orNull ?: error("Missing gradle.properties 'GROUP'")
    version = providers.gradleProperty("VERSION_NAME").orNull ?: error("Missing gradle.properties 'VERSION_NAME'")
}

// Aligns every org.jetbrains.kotlin artifact on the version of the compiler: the Kotlin plugin aligns kotlin-stdlib
// only, kotlin-reflect kept the version of Ktor (2.3.21 for Kotlin 2.5.0)
subprojects {
    plugins.withId("org.jetbrains.kotlin.jvm") {
        dependencies {
            "implementation"(platform(rootProject.libs.kotlin.bom))
        }
    }
}

val sonarProjectKey = "Litote_motis-mcp-app"
// the directories of the Kotlin modules, their project paths with ':' (lambda/common is :lambda:common)
val coveredProjects = listOf("core", "docker", "lambda", "lambda/bot", "lambda/common", "lambda/feeds", "lambda/mcp", "mastodon-bot", "tools/boundaries")

// Coverage of the Kotlin modules (tests of core, docker and the lambda modules), used by SonarCloud
val jacocoAggregatedReport by tasks.registering(JacocoReport::class) {
    group = "verification"
    description = "Generates the JaCoCo coverage report of the core, docker and lambda modules tests, used by SonarCloud."
    dependsOn(coveredProjects.map { ":${it.replace('/', ':')}:test" })
    executionData.setFrom(
        files(coveredProjects.map { "$it/build/jacoco/test.exec" }).filter { it.exists() },
    )
    sourceDirectories.setFrom(coveredProjects.map { "$it/src/main/kotlin" })
    classDirectories.setFrom(
        coveredProjects.map { module ->
            fileTree("$module/build/classes/kotlin/main") { exclude("**/*\$\$serializer.class") }
        },
    )
    reports {
        xml.required.set(true)
        html.required.set(true)
    }
}

sonar {
    properties {
        property("sonar.projectKey", sonarProjectKey)
        property("sonar.organization", "litote")
        property("sonar.host.url", "https://sonarcloud.io")
        property("sonar.qualitygate.wait", true)
        property(
            "sonar.coverage.jacoco.xmlReportPaths",
            layout.buildDirectory.file("reports/jacoco/jacocoAggregatedReport/jacocoAggregatedReport.xml").get().asFile.absolutePath,
        )
        // Root module: the views (ui/), the web chat (web/), the Terraform (infra/) and the fine-tuning (finetune/: Python,
        // shell, JavaScript), without the tests and their fixtures. The Kotlin modules (core, docker, lambda and its
        // modules) are analysed from their Gradle source sets.
        property("sonar.sources", "ui/src,web/src,infra,finetune")
        // web/src/DevHost.tsx, dev.tsx: dev host of the views (dev.html), served by the Vite dev server only, not deployed
        property(
            "sonar.exclusions",
            "**/*.test.ts,**/*.test.tsx,**/*.test.js,**/node_modules/**,ui/src/test/**,**/.terraform/**,web/src/DevHost.tsx,web/src/dev.tsx",
        )
        // Translations: the dictionaries of each language have the same keys; jpeg.ts, pageError.ts: the same file in ui/
        // and web/, built apart
        property("sonar.cpd.exclusions", "**/i18n.ts,**/jpeg.ts,**/pageError.ts")
        // the worker of the model in the browser: Transformers.js on WebGPU, run in a browser only (checked there)
        // finetune/: run by hand on the Mac (MLX, WebGPU), out of the coverage of the tests
        property("sonar.coverage.exclusions", "web/src/browserModel/worker.ts,finetune/**")
        // the versions finetune.sh accepts
        property("sonar.python.version", "3.10,3.11,3.12,3.13,3.14")
        // vitest coverage (npm run coverage in ui/ and web/)
        property("sonar.javascript.lcov.reportPaths", "ui/coverage/lcov.info,web/coverage/lcov.info")
        // Access logs of the buckets and CloudFront distributions: a log bucket billed for a public demo, not needed
        property("sonar.issue.ignore.multicriteria", "logs,paths,requests")
        property("sonar.issue.ignore.multicriteria.logs.ruleKey", "terraform:S6258")
        property("sonar.issue.ignore.multicriteria.logs.resourceKey", "infra/**/*.tf")
        // finetune/: scripts run by hand, whose arguments are the directories to read and write, and the repository of
        // Hugging Face (the host is fixed) to fetch the chat template from
        property("sonar.issue.ignore.multicriteria.paths.ruleKey", "*:S8707")
        property("sonar.issue.ignore.multicriteria.paths.resourceKey", "finetune/**")
        property("sonar.issue.ignore.multicriteria.requests.ruleKey", "*:S8476")
        property("sonar.issue.ignore.multicriteria.requests.resourceKey", "finetune/**")
    }
}

// Dev tooling run by hand (queries of Wikidata): analysed, but out of the coverage of the tests
project(":tools:station-names") {
    sonar {
        properties {
            property("sonar.coverage.exclusions", "**/*")
        }
    }
}

// Used by dependabot-gradle-verification.yml: resolves what the native build needs without GraalVM
allprojects {
    tasks.register("resolveAllDependencies") {
        notCompatibleWithConfigurationCache("resolves every configuration")
        doLast {
            (buildscript.configurations + configurations)
                .filter { it.isCanBeResolved }
                .forEach { it.resolve() }
        }
    }
}
