// Dev tooling: the generator of the names of the railway stations (core/src/main/resources/stations/stations.tsv).
// ./gradlew :tools:station-names:run [-Pcsv=stations.csv]   (the Trainline CSV is downloaded when no file is given)
plugins {
    alias(libs.plugins.kotlin.jvm)
    application
}

dependencies {
    implementation(libs.serialization.json)
    testImplementation(kotlin("test"))
}

kotlin {
    jvmToolchain(25)
}

application {
    mainClass = "org.litote.motis.stations.GenerateStationNamesKt"
}

tasks.named<JavaExec>("run") {
    description = "Generates stations.tsv of the server from Trainline stations and Wikidata (-Pcsv=stations.csv: no download)."
    args(
        listOfNotNull(
            rootProject.layout.projectDirectory.file("core/src/main/resources/stations/stations.tsv").asFile.absolutePath,
            providers.gradleProperty("csv").orNull?.let { rootProject.file(it).absolutePath },
        ),
    )
}

tasks.test {
    useJUnitPlatform()
}

tasks.register<JavaExec>("stationCodes") {
    group = "application"
    description =
        "Generates station-codes.tsv of the server from Trainline stations and the stops of a MOTIS server " +
        "(-Pcsv=stations.csv, -Pstops=stops.json: no download; -Pmotis=https://…: another server, " +
        "-Pprevious=codes.tsv: another file whose names and positions are kept)."
    classpath = sourceSets.main.get().runtimeClasspath
    mainClass = "org.litote.motis.stations.GenerateStationCodesKt"
    args(
        listOfNotNull(
            rootProject.layout.projectDirectory.file("core/src/main/resources/stations/station-codes.tsv").asFile.absolutePath,
            layout.projectDirectory.file("station-codes-decisions.tsv").asFile.absolutePath,
            layout.buildDirectory.file("station-codes-review.tsv").get().asFile.absolutePath,
            providers.gradleProperty("csv").orNull?.let { "--csv=${rootProject.file(it).absolutePath}" },
            providers.gradleProperty("stops").orNull?.let { "--stops=${rootProject.file(it).absolutePath}" },
            providers.gradleProperty("motis").orNull?.let { "--motis=$it" },
            providers.gradleProperty("previous").orNull?.let { "--previous=${rootProject.file(it).absolutePath}" },
        ),
    )
}
