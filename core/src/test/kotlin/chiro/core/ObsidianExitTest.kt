package chiro.core

import chiro.core.vault.Document
import chiro.core.vault.Frontmatter
import chiro.core.vault.Location
import chiro.core.vault.Problem
import chiro.core.vault.VaultScanner
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.createTempDirectory
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The Obsidian exit: copy the vault, delete `.chiro/`, open it in Obsidian, and every
 * filed document is reachable and every metadata field shows as a property. Checked as Obsidian
 * would see the files: embeds resolve to a file beside the note, properties are values or lists.
 */
class ObsidianExitTest {
    private val sample = Path.of(System.getProperty("chiro.sampleVault") ?: "../sample-vault")
    private val temp: Path = createTempDirectory("chiro-obsidian")

    @AfterTest
    fun cleanUp() {
        temp.toFile().deleteRecursively()
    }

    @Test
    fun `every filed document is reachable and every property is showable`() {
        val snapshot = VaultScanner(sample, verifyHashes = false).scan()
        val filed = snapshot.documents.filter { it.location.zone == Location.Zone.VAULT }
        assertEquals(54, filed.size)

        for (document in filed) {
            val note = sample.resolve(document.notesPath ?: document.path)
            val frontmatter = Frontmatter.parse(note.readText())
            if (document.kind == Document.Kind.FILE) {
                val embed = Regex("""!\[\[([^\]|#^]+)]]""").find(frontmatter!!.body)?.groupValues?.get(1)
                assertEquals(document.fileName, embed, "${document.notesPath} embeds the wrong file")
                assertTrue(
                    note.resolveSibling(embed!!).exists(),
                    "${document.notesPath}: ![[$embed]] resolves to nothing",
                )
            }
            frontmatter?.data?.forEach { (key, value) ->
                assertTrue(VaultScanner.isObsidianProperty(value), "${document.path}: property $key is not showable")
            }
        }
        val obsidian =
            setOf(Problem.Code.MISSING_EMBED, Problem.Code.PROPERTY_NOT_OBSIDIAN, Problem.Code.NAME_FORBIDDEN_CHARACTER)
        assertEquals(emptyList(), snapshot.problems.filter { it.code in obsidian })
    }

    @Test
    fun `doctor reports what would break the exit`() {
        val dir = temp.resolve("10-19 Finanzen/11 Bank/11.01 Musterbank").also { it.createDirectories() }
        dir.resolve("Rechnung #1124.pdf").writeText("x")
        dir.resolve("Rechnung #1124.pdf.md").writeText("---\nchiro: 0\ntitle: R\n---\nno embed here\n")
        dir.resolve("a.pdf").writeText("y")
        dir.resolve("a.pdf.md").writeText("---\nchiro: 0\nnested:\n  x: 1\n---\n![[a.pdf]]\n")
        val codes =
            VaultScanner(temp, verifyHashes = false)
                .scan()
                .problems
                .map {
                    it.code to
                        it.path.substringAfterLast('/')
                }.toSet()
        assertTrue(Problem.Code.NAME_FORBIDDEN_CHARACTER to "Rechnung #1124.pdf" in codes, codes.toString())
        assertTrue(Problem.Code.MISSING_EMBED to "Rechnung #1124.pdf.md" in codes, codes.toString())
        assertTrue(Problem.Code.PROPERTY_NOT_OBSIDIAN to "a.pdf.md" in codes, codes.toString())
    }
}
