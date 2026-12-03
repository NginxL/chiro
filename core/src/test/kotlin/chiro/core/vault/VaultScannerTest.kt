package chiro.core.vault

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import kotlin.io.path.createDirectories
import kotlin.io.path.createTempDirectory
import kotlin.io.path.exists
import kotlin.io.path.getLastModifiedTime
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class VaultScannerTest {
    private val root: Path = createTempDirectory("chiro-vault")

    @AfterTest
    fun cleanUp() {
        root.toFile().deleteRecursively()
    }

    private fun file(
        path: String,
        content: String,
    ) {
        val target = root.resolve(path)
        target.parent.createDirectories()
        target.writeText(content)
    }

    private fun notes(
        file: String,
        content: String,
        id: String = "01JDX4Q8M3K7R2B6YQ9T0C5W1E",
    ) = "---\nchiro: 0\nid: $id\nfile: \"$file\"\nsha256: ${VaultScanner.sha256(
        content.toByteArray(),
    )}\ntitle: T\n---\n![[$file]]\n"

    private fun codes() =
        VaultScanner(root)
            .scan()
            .problems
            .map { it.code to it.path }
            .toSet()

    @Test
    fun `a quick scan reuses a notes file whose size and time are unchanged, a full scan reads it again`() {
        val content = "%PDF-1.4 bill"
        file("10-19 Finanzen/11 Konto/11.01 Girokonto/bill.pdf", content)
        file("10-19 Finanzen/11 Konto/11.01 Girokonto/bill.pdf.md", notes("bill.pdf", content))
        val path = "10-19 Finanzen/11 Konto/11.01 Girokonto/bill.pdf.md"
        // Written long ago: a file changed just before a scan is read again anyway.
        Files.setLastModifiedTime(root.resolve(path), FileTime.fromMillis(1_767_258_000_000))
        val cache = NotesCache()

        fun title(trust: Boolean) =
            VaultScanner(root, trustCache = trust, notes = cache)
                .scan()
                .documents
                .single()
                .meta.title
        assertEquals("T", title(trust = true))

        // Other text under the same size and modification time: a quick scan keeps what it read.
        val notesFile = root.resolve(path)
        val time = notesFile.getLastModifiedTime()
        notesFile.writeText(notesFile.readText().replace("title: T", "title: U"))
        Files.setLastModifiedTime(notesFile, time)
        assertEquals("T", title(trust = true))
        assertEquals("U", title(trust = false), "a full scan reads every notes file")

        // Any edit that changes the time is read at once.
        notesFile.writeText(notesFile.readText().replace("title: U", "title: V"))
        Files.setLastModifiedTime(notesFile, FileTime.fromMillis(time.toMillis() + 5_000))
        assertEquals("V", title(trust = true))
    }

    @Test
    fun `a fingerprint cache is written only when it changed`() {
        val content = "%PDF-1.4 bill"
        file("10-19 Finanzen/11 Konto/11.01 Girokonto/bill.pdf", content)
        file("10-19 Finanzen/11 Konto/11.01 Girokonto/bill.pdf.md", notes("bill.pdf", content))
        val fingerprints = root.resolve(".chiro/fingerprints.json")

        fun scan() =
            FingerprintCache(fingerprints).let { cache ->
                VaultScanner(root, cache = cache).scan().also { cache.save(it.hashes.keys) }
            }
        // The scan only reads the cache; whoever scans saves it, once it may write.
        VaultScanner(root, cache = FingerprintCache(fingerprints)).scan()
        assertFalse(fingerprints.exists())
        scan()
        val written = fingerprints.getLastModifiedTime()
        Files.setLastModifiedTime(fingerprints, FileTime.fromMillis(written.toMillis() - 60_000))
        val before = fingerprints.getLastModifiedTime()
        scan()
        assertEquals(before, fingerprints.getLastModifiedTime(), "nothing changed, nothing written")
        file("10-19 Finanzen/11 Konto/11.01 Girokonto/other.pdf", "%PDF-1.4 other")
        scan()
        assertTrue(fingerprints.getLastModifiedTime() > before)
    }

    @Test
    fun `a clean pair has no problems`() {
        file("10-19 Finanzen/11 Bank/11.01 Musterbank/2026-01-31 Musterbank - Auszug.pdf", "pdf")
        file(
            "10-19 Finanzen/11 Bank/11.01 Musterbank/2026-01-31 Musterbank - Auszug.pdf.md",
            notes("2026-01-31 Musterbank - Auszug.pdf", "pdf"),
        )
        assertEquals(emptySet(), codes())
    }

    @Test
    fun `finds the document of an orphaned notes file by its hash`() {
        file("10-19 Finanzen/11 Bank/11.01 Musterbank/moved.pdf", "pdf")
        file("10-19 Finanzen/11 Bank/11.02 Hanse Direktbank/old.pdf.md", notes("old.pdf", "pdf"))
        val problems = VaultScanner(root).scan().problems
        val orphan = problems.single { it.code == Problem.Code.ORPHANED_NOTES_FILE }
        assertTrue(
            orphan.message.endsWith("its document is at 10-19 Finanzen/11 Bank/11.01 Musterbank/moved.pdf"),
            orphan.message,
        )
        assertTrue(problems.any { it.code == Problem.Code.MISSING_NOTES_FILE })
    }

    @Test
    fun `reports edits, copied pairs and names that break the rules`() {
        val dir = "10-19 Finanzen/11 Bank/11.01 Musterbank"
        file("$dir/a.pdf", "changed")
        file("$dir/a.pdf.md", notes("a.pdf", "original"))
        file("$dir/b.pdf", "other")
        file("$dir/b.pdf.md", notes("b.pdf", "other")) // same id as a.pdf: a copied pair
        val codes = codes().map { it.first }.toSet()
        assertTrue(Problem.Code.HASH_MISMATCH in codes)
        assertTrue(Problem.Code.DUPLICATE_ID in codes)
    }

    @Test
    fun `names that differ only in case collide`() {
        // Tested on names, not files: a case-insensitive file system cannot hold both.
        assertEquals(
            listOf(listOf("Brief.PDF", "brief.pdf")),
            VaultScanner.caseCollisions(listOf("brief.pdf", "Brief.PDF", "a.pdf")),
        )
    }

    @Test
    fun `reports folders and documents outside the Johnny Decimal tree`() {
        file("10 Finanzen/Allbund/police.pdf", "x")
        file("10 Finanzen/Allbund/police.pdf.md", notes("police.pdf", "x"))
        file("00-09 System/01 Chiro/notes.txt", "?")
        val codes = codes()
        assertTrue(Problem.Code.FOLDER_NAME to "10 Finanzen" in codes) // short area form
        assertTrue(Problem.Code.FOLDER_NAME to "10 Finanzen/Allbund" in codes)
        assertTrue(Problem.Code.OUTSIDE_ID to "10 Finanzen/Allbund/police.pdf" in codes)
        assertTrue(Problem.Code.UNEXPECTED_SYSTEM_FILE to "00-09 System/01 Chiro/notes.txt" in codes)
    }

    @Test
    fun `ignores Obsidian settings, the cache and sync leftovers`() {
        file(".obsidian/app.json", "{}")
        file(".chiro/index/segments", "x")
        file("10-19 Finanzen/11 Bank/11.01 Musterbank/a.sync-conflict-20261128.pdf", "x")
        file("10-19 Finanzen/11 Bank/11.01 Musterbank/Thumbs.db", "x")
        val snapshot = VaultScanner(root).scan()
        assertEquals(emptyList(), snapshot.documents)
        assertEquals(emptyList(), snapshot.problems)
    }

    @Test
    fun `both ways of walking the folder find the same`() {
        val sample = Path.of(System.getProperty("chiro.sampleVault") ?: "../sample-vault")
        sample.toFile().copyRecursively(root.toFile())
        file(".obsidian/workspace.json", "{}")
        file(".trash/2026-03-01 Musterbank - Brief.pdf", "pdf")
        file(".trash/.hidden folder/x.pdf", "pdf")
        file("10-19 Finanzen/bad name/x.pdf", "pdf")
        file("10-19 Finanzen/~\$lock.docx", "lock")
        java.nio.file.Files
            .createSymbolicLink(root.resolve("10-19 Finanzen/link.pdf"), root.resolve(".trash"))
        val secure = VaultScanner(root, verifyHashes = true).scan()
        val tree = VaultScanner(root, verifyHashes = true, secureWalk = false).scan()
        assertEquals(tree.documents.map { it.path }.sorted(), secure.documents.map { it.path }.sorted())
        assertEquals(tree.problems.toSet(), secure.problems.toSet())
        assertEquals(tree.folderNotes, secure.folderNotes)
        assertEquals(tree.hashes, secure.hashes)
        assertTrue(secure.documents.any { it.path == ".trash/.hidden folder/x.pdf" })
        assertTrue(secure.documents.none { it.path.startsWith(".obsidian") || it.path.endsWith("link.pdf") })
    }
}
