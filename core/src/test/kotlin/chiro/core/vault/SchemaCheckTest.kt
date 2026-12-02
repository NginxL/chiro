package chiro.core.vault

import java.nio.file.Path
import kotlin.io.path.createTempDirectory
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** `chiro doctor` against the format's JSON schemas and the cache's tag. */
class SchemaCheckTest {
    private val sample = Path.of(System.getProperty("chiro.sampleVault") ?: "../sample-vault")
    private val vault: Path =
        createTempDirectory("chiro-schema").resolve("vault").also {
            sample.toFile().copyRecursively(it.toFile())
            it.resolve(".chiro").toFile().deleteRecursively()
        }
    private val strom = "50-59 Zuhause/52 Energie & Wasser/52.01 Stadtwerke Musterstadt Strom"
    private val bill = "$strom/2026-02-14 Stadtwerke Musterstadt - Jahresabrechnung Strom 2025.pdf.md"
    private val system = "00-09 System/01 Chiro"

    @AfterTest
    fun cleanUp() {
        vault.parent.toFile().deleteRecursively()
    }

    private fun edit(
        path: String,
        change: (String) -> String,
    ) = vault.resolve(path).let { it.writeText(change(it.readText())) }

    private fun violations() =
        SchemaCheck()
            .problems(VaultScanner(vault, verifyHashes = false).scan())
            .associate { it.path to it.message }

    @Test
    fun `the sample vault passes the schemas`() {
        assertEquals(emptyMap(), violations())
    }

    @Test
    fun `frontmatter, folder notes and system files that break the schemas are reported`() {
        edit(
            bill,
        ) { it.replace("date: 2026-02-14", "date: 14.02.2026").replace("title: Jahresabrechnung Strom 2025\n", "") }
        edit("$strom/52.01 Stadtwerke Musterstadt Strom.md") { it.replace("chiro: 0", "chiro: 0\nocr: on") }
        edit("$system/policies.yaml") { it.replaceFirst("cloud: full", "cloud: everything") }
        edit(
            "$system/clients.yaml",
        ) { it.replace("kind: classifier", "kind: classifier\n    token_sha256: ${"a".repeat(64)}") }
        // Your own Markdown note, without chiro's frontmatter, is valid as it is.
        vault.resolve("$strom/Notiz.md").writeText("---\ntags: [strom]\n---\n# Zählerstand\n")

        val found = violations()
        assertEquals(
            setOf(
                bill,
                "$strom/52.01 Stadtwerke Musterstadt Strom.md",
                "$system/policies.yaml",
                "$system/clients.yaml",
            ),
            found.keys,
        )
        assertContains(found.getValue(bill), "/date")
        assertContains(found.getValue(bill), "title")
        assertContains(found.getValue("$strom/52.01 Stadtwerke Musterstadt Strom.md"), "/ocr")
        assertContains(found.getValue("$system/policies.yaml"), "/tiers/0/cloud")
    }

    @Test
    fun `a cache without its tag is reported, and chiro writes it again`() {
        assertNull(CacheDir.problem(vault)) // no .chiro at all: nothing to tag
        val cache = vault.resolve(".chiro").also { it.toFile().mkdirs() }
        assertNotNull(CacheDir.problem(vault))
        CacheDir.ensure(cache)
        assertNull(CacheDir.problem(vault))
        assertTrue(cache.resolve("CACHEDIR.TAG").readText().startsWith("Signature: 8a477f597d28d172789f06886806bc55"))
    }
}
