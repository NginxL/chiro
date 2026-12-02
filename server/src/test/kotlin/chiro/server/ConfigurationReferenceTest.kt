package chiro.server

import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.extension
import kotlin.io.path.readText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * docs/configuration.md is the one list of chiro's settings: every variable the code
 * names must be in it, so the code, the install guide and the template cannot drift apart again.
 */
class ConfigurationReferenceTest {
    private val root = Path.of(System.getProperty("chiro.repoRoot"))
    private val doc = root.resolve("docs/configuration.md").readText()

    /** A variable's name: chiro's own, and the ones it reads for the classifier, for restic and for rclone. */
    private val name = Regex("""\b(?:CHIRO|ANTHROPIC|RESTIC|AWS|B2|RCLONE)_[A-Z0-9_]*[A-Z0-9]\b""")

    private fun documented(variable: String): Boolean =
        Regex("""\b${Regex.escape(variable)}\b""").containsMatchIn(doc) ||
            // A secret's file form, `NAME_FILE`, is documented with its NAME.
            (variable.endsWith("_FILE") && documented(variable.removeSuffix("_FILE")))

    @Test
    fun `every variable the code names is in docs-configuration`() {
        val sources =
            listOf("core", "server", "cli").flatMap { module ->
                Files.walk(root.resolve("$module/src/main")).use { s -> s.filter { it.extension == "kt" }.toList() }
            }
        val dockerfile = root.resolve("Dockerfile").readText()
        // The image's build arguments (restic's and rclone's versions and checksums) are not settings.
        val buildArgs =
            Regex(
                """^ARG (\w+)""",
                RegexOption.MULTILINE,
            ).findAll(dockerfile).map { it.groupValues[1] }.toSet()
        val named =
            (
                sources.flatMap { f -> name.findAll(f.readText()).map { it.value }.toList() } +
                    name.findAll(dockerfile).map { it.value }.filter { it !in buildArgs }
            ).toSortedSet()
        assertTrue("CHIRO_PUBLIC_URL" in named, "the scan finds the variables")
        assertEquals(emptyList(), named.filterNot(::documented), "variables missing in docs/configuration.md")
    }
}
