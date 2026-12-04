plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.ktlint)
    application
}

kotlin {
    jvmToolchain(25)
}

application {
    mainClass = "chiro.server.ApplicationKt"
    applicationName = "chiro-server"
    // Native code a library calls (Lucene's memory hints on Linux) is granted, so JDK 25 does not warn
    // at every start; and the JVM's own words are English, whatever the host's language.
    applicationDefaultJvmArgs = listOf("--enable-native-access=ALL-UNNAMED", "-Duser.language=en")
}

dependencies {
    implementation(project(":core"))
    implementation(libs.ktor.server.core)
    implementation(libs.ktor.server.netty)
    implementation(libs.ktor.server.content.negotiation)
    implementation(libs.ktor.server.status.pages)
    implementation(libs.ktor.server.partial.content)
    implementation(libs.ktor.serialization.kotlinx.json)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.logback.classic)
    // core logs through System.Logger, Lucene through java.util.logging: both into logback, one format.
    runtimeOnly(libs.slf4j.jdk.platform.logging)
    implementation(libs.jul.to.slf4j)
    // The MCP gateway: the official Java SDK behind chiro's Ktor adapter.
    implementation(libs.mcp.core)
    implementation(libs.mcp.json.jackson3)
    implementation(libs.kotlinx.coroutines.reactor)
    // Passkeys: the owner's sign-in.
    implementation(libs.webauthn4j.core)

    testImplementation(kotlin("test"))
    testImplementation(libs.ktor.server.test.host)
    // The IMAP test server and the invented mails, for the Mail page's API.
    testImplementation(testFixtures(project(":core")))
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
    // The configuration reference is checked against every module's code.
    systemProperty("chiro.repoRoot", rootProject.layout.projectDirectory.asFile.absolutePath)
    inputs.file(rootProject.layout.projectDirectory.file("docs/configuration.md"))
    inputs.dir(rootProject.layout.projectDirectory.dir("cli/src/main"))
    inputs.file(rootProject.layout.projectDirectory.file("Dockerfile"))
}

// Bundle the built web app (web/dist, from `pnpm build`) into the server as classpath resources.
// Without a web build the server still runs; it just has no UI to serve.
tasks.processResources {
    from(rootProject.layout.projectDirectory.dir("web/dist")) {
        into("static")
    }
}
