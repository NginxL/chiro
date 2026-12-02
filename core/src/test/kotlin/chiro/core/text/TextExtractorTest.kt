package chiro.core.text

import chiro.core.search.SearchIndex
import chiro.core.vault.VaultScanner
import java.nio.file.Path
import kotlin.io.path.createTempDirectory
import kotlin.io.path.writeBytes
import kotlin.io.path.writeText
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class TextExtractorTest {
    private val sample = Path.of(System.getProperty("chiro.sampleVault") ?: "../sample-vault")
    private val vault: Path =
        createTempDirectory("chiro-text").resolve("vault").also {
            sample.toFile().copyRecursively(it.toFile())
            it.resolve(".chiro").toFile().deleteRecursively()
        }
    private val folder = "50-59 Zuhause/52 Energie & Wasser/52.01 Stadtwerke Musterstadt Strom"

    @AfterTest
    fun cleanUp() {
        vault.parent.toFile().deleteRecursively()
    }

    /** Plain text files have their text read, like PDFs and Markdown. */
    @Test
    fun `a plain text file is read, with its notes, and found by search`() {
        val file = vault.resolve("$folder/Zählerstände.txt")
        file.writeBytes(
            byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) + "Zählerstand 2026: 4711 kWh\r\n".toByteArray(),
        )
        val notes =
            "---\nchiro: 0\nid: 01KHKR0ZE01ZTMVVT4BEFSFX01\nfile: Zählerstände.txt\n---\n" +
                "![[Zählerstände.txt]]\n\n## Notes\nAbgelesen im Keller.\n"
        vault.resolve("$folder/Zählerstände.txt.md").writeText(notes)
        val snapshot = VaultScanner(vault, verifyHashes = false).scan()
        val document = snapshot.documents.single { it.fileName == "Zählerstände.txt" }

        val text = TextExtractor(vault).extract(document)
        assertEquals("Zählerstand 2026: 4711 kWh\n\n## Notes\nAbgelesen im Keller.", text)
        assertFalse("\uFEFF" in text)

        val index = SearchIndex(vault).also { it.rebuild(snapshot) }
        assertContains(index.search("4711 kWh", 3).map { it.path }, document.path)
    }
}
