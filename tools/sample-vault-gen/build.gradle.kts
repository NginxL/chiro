plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.ktlint)
    application
}

kotlin {
    jvmToolchain(25)
}

application {
    mainClass = "chiro.tools.samplevault.MainKt"
}

dependencies {
    // The starter scheme is read as chiro reads it: its questions, conditions and text alternatives.
    implementation(project(":core"))
    implementation(libs.pdfbox)
    implementation(libs.bouncycastle.pkix)
    implementation(libs.snakeyaml.engine)
}

// ./gradlew :tools:sample-vault-gen:run  regenerates sample-vault/ from the starter scheme.
tasks.named<JavaExec>("run") {
    workingDir = rootProject.projectDir
    args = listOf("sample-vault", "docs/vault-format/starter-scheme.yaml")
}
