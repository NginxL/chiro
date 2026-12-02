package chiro.core.vault

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.time.Instant
import kotlin.io.path.createDirectories
import kotlin.io.path.createTempDirectory
import kotlin.io.path.walk
import kotlin.io.path.writeText
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** A scan reads only the notes files that changed since the last one. */
class NotesCacheTest {
    private val root: Path = createTempDirectory("chiro-notes-cache")
    private val pdf = "10-19 Finanzen/11 Bank/11.01 Musterbank/2026-01-31 Musterbank - Auszug.pdf"
    private val past = FileTime.from(Instant.parse("2026-01-01T10:00:00Z"))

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

    private fun notes(title: String) =
        "---\nchiro: 0\nid: 01JDX4Q8M3K7R2B6YQ9T0C5W1E\nfile: \"${pdf.substringAfterLast('/')}\"\nsha256: " +
            "${VaultScanner.sha256("pdf".toByteArray())}\ntitle: $title\n---\n![[${pdf.substringAfterLast('/')}]]\n"

    /** Every file as if written long ago, so a scan may trust its time. */
    private fun settle() {
        @OptIn(kotlin.io.path.ExperimentalPathApi::class)
        root.walk().forEach { Files.setLastModifiedTime(it, past) }
    }

    private fun scan(cache: NotesCache) = VaultScanner(root, notes = cache).scan()

    @Test
    fun `an unchanged notes file is not read again, an edited one is`() {
        file(pdf, "pdf")
        file("$pdf.md", notes("Auszug"))
        file("10-19 Finanzen/11 Bank/11 Bank.md", "---\ntier: Open\n---\n")
        settle()
        val cache = NotesCache()
        assertEquals(
            "Auszug",
            scan(cache)
                .documents
                .single()
                .meta.title,
        )
        assertEquals(2, cache.reads)

        assertEquals(
            "Auszug",
            scan(cache)
                .documents
                .single()
                .meta.title,
        )
        assertEquals(2, cache.reads, "nothing changed, nothing read")

        // Same size, other time: read again.
        file("$pdf.md", notes("Auszuh"))
        Files.setLastModifiedTime(root.resolve("$pdf.md"), FileTime.from(Instant.parse("2026-02-01T10:00:00Z")))
        assertEquals(
            "Auszuh",
            scan(cache)
                .documents
                .single()
                .meta.title,
        )
        assertEquals(3, cache.reads)
    }

    @Test
    fun `a file changed just before the scan is read again, in case a second edit keeps its time`() {
        file(pdf, "pdf")
        file("$pdf.md", notes("Auszug"))
        val cache = NotesCache()
        scan(cache)
        val reads = cache.reads
        val time = Files.getLastModifiedTime(root.resolve("$pdf.md"))
        // An edit of the same size within the time's resolution: size and time stay.
        file("$pdf.md", notes("Auszuh"))
        Files.setLastModifiedTime(root.resolve("$pdf.md"), time)
        assertEquals(
            "Auszuh",
            scan(cache)
                .documents
                .single()
                .meta.title,
        )
        assertEquals(reads + 1, cache.reads)
    }

    @Test
    fun `a broken notes file stays a problem in every scan, and a full scan reads everything`() {
        file(pdf, "pdf")
        file("$pdf.md", "---\ntitle: [unclosed\n---\n")
        settle()
        val cache = NotesCache()
        repeat(2) {
            assertTrue(scan(cache).problems.any { it.code == Problem.Code.BAD_FRONTMATTER && it.path == "$pdf.md" })
        }
        assertEquals(1, cache.reads)
        VaultScanner(root, trustCache = false, notes = cache).scan()
        assertEquals(2, cache.reads)
    }

    @Test
    fun `a vault scanned with the cache reads as one scanned without`() {
        val sample = Path.of(System.getProperty("chiro.sampleVault") ?: "../sample-vault")
        sample.toFile().copyRecursively(root.resolve("v").toFile())
        val vault = root.resolve("v")
        @OptIn(kotlin.io.path.ExperimentalPathApi::class)
        vault.walk().forEach { Files.setLastModifiedTime(it, past) }
        val cache = NotesCache()
        VaultScanner(vault, verifyHashes = false, notes = cache).scan()
        val cached = VaultScanner(vault, verifyHashes = false, notes = cache).scan()
        val plain = VaultScanner(vault, verifyHashes = false).scan()
        assertEquals(plain.documents, cached.documents)
        assertEquals(plain.folderNotes, cached.folderNotes)
        assertEquals(plain.problems.toSet(), cached.problems.toSet())
        assertEquals(plain.orphans, cached.orphans)
        assertTrue(cache.size > 10)
    }
}
