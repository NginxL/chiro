package chiro.core.journal

import chiro.core.vault.VaultScanner
import java.nio.file.Path
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlin.io.path.appendText
import kotlin.io.path.createDirectories
import kotlin.io.path.createTempDirectory
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.moveTo
import kotlin.io.path.name
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

class JournalTest {
    private val temp: Path = createTempDirectory("chiro-journal")

    @AfterTest
    fun cleanUp() {
        temp.toFile().deleteRecursively()
    }

    private fun clockAt(ts: String) = Clock.fixed(Instant.parse(ts), ZoneOffset.UTC)

    @Test
    fun `numbers events across monthly files and resumes after a restart`() {
        val dir = temp.resolve("journal")
        Journal(dir, clockAt("2026-11-30T23:59:00Z")).append(
            listOf(
                JournalEvent(type = JournalEvent.DOCUMENT_ADDED, by = "user", path = "a.pdf"),
                JournalEvent(type = JournalEvent.DOCUMENT_ADDED, by = "user", path = "b.pdf"),
            ),
        )
        // A new process in a new month continues the sequence in a new file.
        val written =
            Journal(
                dir,
                clockAt("2026-12-01T00:01:00Z"),
            ).append(JournalEvent(type = JournalEvent.DOCUMENT_MISSING, by = "external", path = "a.pdf"))
        assertEquals(3, written.seq)
        assertEquals(listOf("2026-11.jsonl", "2026-12.jsonl"), dir.listDirectoryEntries().map { it.name }.sorted())
        assertEquals(listOf(3L), Journal(dir).read(afterSeq = 2).map { it.seq })
        assertEquals(
            """{"v":0,"seq":1,"ts":"2026-11-30T23:59:00Z","type":"document.added","by":"user","path":"a.pdf"}""",
            dir
                .resolve("2026-11.jsonl")
                .readText()
                .lines()
                .first(),
        )
    }

    @Test
    fun `survives a line torn by a crash`() {
        val dir = temp.resolve("journal")
        val journal = Journal(dir, clockAt("2026-11-28T10:00:00Z"))
        journal.append(JournalEvent(type = JournalEvent.DOCUMENT_ADDED, by = "user", path = "a.pdf"))
        dir.resolve("2026-11.jsonl").appendText("""{"v":0,"seq":2,"ts":"2026-11""")
        val next =
            Journal(
                dir,
                clockAt("2026-11-28T10:05:00Z"),
            ).append(JournalEvent(type = JournalEvent.DOCUMENT_ADDED, by = "user", path = "b.pdf"))
        assertEquals(2, next.seq)
        assertEquals(listOf("a.pdf", "b.pdf"), Journal(dir).read().map { it.path })
    }

    @Test
    fun `detects outside moves, edits, metadata changes, trash and deletes`() {
        val vault = temp.resolve("vault")
        val id = "10-19 Finanzen/11 Bank/11.01 Musterbank"
        val other = "10-19 Finanzen/11 Bank/11.02 Hanse Direktbank"

        fun write(
            path: String,
            text: String,
        ) = vault.resolve(path).also { it.parent.createDirectories() }.writeText(text)

        fun notes(
            ulid: String,
            file: String,
            content: String,
            title: String = "T",
        ) = "---\nchiro: 0\nid: $ulid\nfile: \"$file\"\nsha256: ${VaultScanner.sha256(
            content.toByteArray(),
        )}\ntitle: $title\n---\n"

        write("$id/a.pdf", "a")
        write("$id/a.pdf.md", notes("01JDX4Q8M3K7R2B6YQ9T0C5W1A", "a.pdf", "a"))
        write("$id/b.pdf", "b")
        write("$id/b.pdf.md", notes("01JDX4Q8M3K7R2B6YQ9T0C5W1B", "b.pdf", "b"))
        write("$id/c.pdf", "c")
        write("$id/c.pdf.md", notes("01JDX4Q8M3K7R2B6YQ9T0C5W1C", "c.pdf", "c"))
        write("$id/d.pdf", "d")
        write("$id/d.pdf.md", notes("01JDX4Q8M3K7R2B6YQ9T0C5W1D", "d.pdf", "d"))
        val before = VaultScanner(vault).scan()

        // a: moved to another ID with its notes file
        vault.resolve(other).createDirectories()
        vault.resolve("$id/a.pdf").moveTo(vault.resolve("$other/a.pdf"))
        vault.resolve("$id/a.pdf.md").moveTo(vault.resolve("$other/a.pdf.md"))
        // b: content edited in place, and its title changed
        write("$id/b.pdf", "b2")
        write("$id/b.pdf.md", notes("01JDX4Q8M3K7R2B6YQ9T0C5W1B", "b.pdf", "b", title = "New"))
        // c: moved to the trash
        vault.resolve(".trash/2026-11-28_01JDX4Q8M3K7R2B6YQ9T0C5W1C").createDirectories()
        vault.resolve("$id/c.pdf").moveTo(vault.resolve(".trash/2026-11-28_01JDX4Q8M3K7R2B6YQ9T0C5W1C/c.pdf"))
        vault.resolve("$id/c.pdf.md").moveTo(vault.resolve(".trash/2026-11-28_01JDX4Q8M3K7R2B6YQ9T0C5W1C/c.pdf.md"))
        // d: deleted outright; e: a new file without notes file
        vault.resolve("$id/d.pdf").toFile().delete()
        vault.resolve("$id/d.pdf.md").toFile().delete()
        write("$id/e.pdf", "e")

        val events =
            ChangeDetector
                .diff(
                    before,
                    VaultScanner(vault).scan(),
                ).map { "${it.type} ${it.path ?: it.to}" }
                .toSet()
        assertEquals(
            setOf(
                "document.moved $other/a.pdf",
                "document.changed $id/b.pdf",
                "document.metadata $id/b.pdf",
                "document.trashed .trash/2026-11-28_01JDX4Q8M3K7R2B6YQ9T0C5W1C/c.pdf",
                "document.missing $id/d.pdf",
                "document.added $id/e.pdf",
            ),
            events,
        )
    }
}
