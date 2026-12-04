plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.ktlint)
    // The IMAP test server and the invented mails, for this module's tests and the server's.
    `java-test-fixtures`
}

kotlin {
    jvmToolchain(25)
}

dependencies {
    // YAML 1.2: `off`, `no` and `2026-03-31` stay strings instead of becoming booleans and dates.
    implementation(libs.snakeyaml.engine)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.lucene.core)
    implementation(libs.lucene.analysis.common)
    implementation(libs.pdfbox)
    // The opt-in cloud classifier: Claude Haiku on the classifier view.
    implementation(libs.anthropic.java)
    // Known secrets: an age file, X25519 identity.
    implementation(libs.jagged.x25519)
    implementation(libs.jagged.framework)
    // chiro doctor: frontmatter and system files against the vault format's JSON schemas.
    implementation(libs.json.schema.validator)
    // Mail intake: IMAP and MIME.
    implementation(libs.angus.mail)
    // A mail's HTML as text: parsed, never rendered.
    implementation(libs.jsoup)
    testImplementation(kotlin("test"))
    // An IMAP server in the test's own process, for the mail intake.
    testFixturesApi(libs.greenmail)
    testFixturesImplementation(libs.angus.mail)
    testFixturesImplementation(libs.pdfbox)
}

testing {
    suites {
        named<JvmTestSuite>("test") {
            useJUnitJupiter()
        }
    }
}

// The starter scheme lives with the format's schemas; `chiro init` reads it from the classpath.
tasks.processResources {
    from(rootProject.layout.projectDirectory.file("docs/vault-format/starter-scheme.yaml")) {
        into("chiro")
    }
    // The format's schemas, which `chiro doctor` checks against.
    from(rootProject.layout.projectDirectory.dir("docs/vault-format/schemas")) {
        into("chiro/schemas")
    }
}

tasks.test {
    systemProperty(
        "chiro.sampleVault",
        rootProject.layout.projectDirectory
            .dir("sample-vault")
            .asFile.absolutePath,
    )
    systemProperty(
        "chiro.searchQuestions",
        rootProject.layout.projectDirectory
            .file("evals/search-questions.yaml")
            .asFile.absolutePath,
    )
    // The injection eval: the owner's corpus of planted prompt injections.
    systemProperty(
        "chiro.injectionCorpus",
        rootProject.layout.projectDirectory
            .dir("evals/injection-corpus")
            .asFile.absolutePath,
    )
    inputs.dir(rootProject.layout.projectDirectory.dir("evals/injection-corpus"))
    testLogging { showStandardStreams = true }
}
