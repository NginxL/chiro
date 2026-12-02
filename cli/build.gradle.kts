plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.ktlint)
    application
}

kotlin {
    jvmToolchain(25)
}

application {
    mainClass = "chiro.cli.MainKt"
    applicationName = "chiro"
    // Clikt's terminal detection loads JNA; JDK 25 warns about native access unless it is granted.
    applicationDefaultJvmArgs = listOf("--enable-native-access=ALL-UNNAMED")
}

dependencies {
    implementation(project(":core"))
    implementation(libs.clikt)
    // The client side of the import session API (`chiro import --server`).
    implementation(libs.kotlinx.serialization.json)
    // The Anthropic SDK logs through SLF4J; the CLI prints what matters itself.
    runtimeOnly(libs.slf4j.nop)
    testImplementation(kotlin("test"))
    // Scans of many pages for the OCR previews.
    testImplementation(libs.pdfbox)
}

testing {
    suites {
        named<JvmTestSuite>("test") {
            useJUnitJupiter()
        }
    }
}

tasks.test {
    systemProperty(
        "chiro.sampleVault",
        rootProject.layout.projectDirectory
            .dir("sample-vault")
            .asFile.absolutePath,
    )
}
