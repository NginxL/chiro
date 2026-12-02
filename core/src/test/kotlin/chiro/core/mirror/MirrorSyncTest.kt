package chiro.core.mirror

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import kotlin.io.path.createDirectories
import kotlin.io.path.createTempDirectory
import kotlin.io.path.exists
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The file mechanics of one mirror, on made-up files. */
class MirrorSyncTest {
    private val temp: Path = createTempDirectory("chiro-mirror-sync")
    private val source: Path = temp.resolve("vault").createDirectories()
    private val root: Path = temp.resolve("mirrors")
    private val sync = MirrorSync(root)
    private val folder: Path get() = sync.folder("laptop")

    @AfterTest
    fun cleanUp() {
        temp.toFile().deleteRecursively()
    }

    private fun file(
        path: String,
        text: String,
    ): Wanted {
        val f = source.resolve(path)
        f.parent.createDirectories()
        f.writeText(text)
        return Wanted(path, f, MirrorSync.sha256(f), "ID-$path")
    }

    @Test
    fun `copies what it should hold, and nothing more`() {
        val wanted =
            listOf(file("10-19 Money/11 Bank/11.01 Giro/statement.pdf", "one"), file("50-59 Home/lease.pdf", "two"))
        val run = sync.run("laptop", wanted)
        assertEquals(2, run.copied.size)
        assertEquals("one", folder.resolve("10-19 Money/11 Bank/11.01 Giro/statement.pdf").readText())
        // A second run with nothing new does nothing.
        val again = sync.run("laptop", wanted)
        assertTrue(again.copied.isEmpty() && again.removed.isEmpty() && again.moved == 0)
        assertEquals(2, sync.state("laptop").files.size)
    }

    @Test
    fun `a move is a rename in the mirror, not a new copy`() {
        val a = file("10-19 Money/old.pdf", "same bytes")
        sync.run("laptop", listOf(a))
        val moved = Wanted("10-19 Money/11 Bank/new.pdf", a.source, a.sha256, a.doc)
        val run = sync.run("laptop", listOf(moved))
        assertEquals(1, run.moved)
        assertTrue(run.copied.isEmpty() && run.removed.isEmpty())
        assertTrue(folder.resolve("10-19 Money/11 Bank/new.pdf").exists())
        assertFalse(folder.resolve("10-19 Money/old.pdf").exists())
    }

    @Test
    fun `a file changed on a device goes into Inbox before the vault's comes back`() {
        val a = file("10-19 Money/statement.pdf", "the vault's")
        sync.run("laptop", listOf(a))
        val mirrored = folder.resolve("10-19 Money/statement.pdf")
        mirrored.writeText("edited on the laptop")
        Files.setLastModifiedTime(mirrored, FileTime.fromMillis(System.currentTimeMillis() + 5_000))
        val run = sync.run("laptop", listOf(a))
        assertEquals(listOf("10-19 Money/statement.pdf"), run.edited)
        assertEquals("the vault's", mirrored.readText())
        assertEquals("edited on the laptop", folder.resolve("Inbox/statement.pdf").readText())
        assertEquals(1, sync.state("laptop").edited)
    }

    @Test
    fun `Markdown a device changed waits in Changed, not in the inbox, and stays there`() {
        val notes = file("10-19 Money/statement.pdf.md", "---\ntitle: Statement\n---\n![[statement.pdf]]\n")
        sync.run("laptop", listOf(notes))
        val mirrored = folder.resolve("10-19 Money/statement.pdf.md")
        mirrored.writeText("---\ntitle: Statement, read\n---\n![[statement.pdf]]\n")
        Files.setLastModifiedTime(mirrored, FileTime.fromMillis(System.currentTimeMillis() + 5_000))
        sync.run("laptop", listOf(notes))
        assertTrue(mirrored.readText().contains("title: Statement\n"), "the vault's back")
        assertTrue(folder.resolve("Changed/statement.pdf.md").readText().contains("read"))
        assertFalse(folder.resolve("Inbox/statement.pdf.md").exists())
        assertEquals(1, sync.state("laptop").changed)
        assertEquals(0, sync.state("laptop").edited)
        // Nothing removes it or looks into it.
        sync.run("laptop", emptyList())
        assertTrue(folder.resolve("Changed/statement.pdf.md").exists())
        assertEquals(0, sync.state("laptop").foreign)
    }

    @Test
    fun `a document that goes is removed, a device's deletion is undone, foreign and dot files stay`() {
        val a = file("10-19 Money/a.pdf", "a")
        val b = file("10-19 Money/b.pdf", "b")
        sync.run("laptop", listOf(a, b))
        folder.resolve(".stfolder").createDirectories()
        folder.resolve("10-19 Money/notes from the laptop.txt").writeText("mine")
        Files.delete(folder.resolve("10-19 Money/a.pdf"))
        val run = sync.run("laptop", listOf(a))
        assertEquals(listOf("10-19 Money/b.pdf"), run.removed)
        assertTrue(folder.resolve("10-19 Money/a.pdf").exists(), "one way: a deleted file comes back")
        assertTrue(folder.resolve(".stfolder").exists())
        assertTrue(folder.resolve("10-19 Money/notes from the laptop.txt").exists())
        assertEquals(1, sync.state("laptop").foreign)
    }

    @Test
    fun `the brake - removing much of the mirror at once waits for the owner`() {
        val all = (1..40).map { file("10-19 Money/doc-$it.pdf", "content $it") }
        sync.run("laptop", all)
        // The vault seems empty: a missing mount, a wrong tier limit.
        val run = sync.run("laptop", emptyList())
        val pause = assertNotNull(run.pause)
        assertEquals("deletes", pause.reason)
        assertEquals(40, pause.count)
        assertTrue(run.removed.isEmpty())
        assertEquals(40, folder.resolve("10-19 Money").listDirectoryEntries().size)
        // Still held on the next run, …
        assertNotNull(sync.run("laptop", emptyList()).pause)
        // … until the owner says so.
        val allowed = sync.run("laptop", emptyList(), allow = true)
        assertEquals(40, allowed.removed.size)
        assertNull(sync.state("laptop").pause)
        assertFalse(folder.resolve("10-19 Money").exists(), "empty folders go too")
    }

    @Test
    fun `a few removals pass the brake`() {
        val all = (1..40).map { file("10-19 Money/doc-$it.pdf", "content $it") }
        sync.run("laptop", all)
        val run = sync.run("laptop", all.drop(3))
        assertNull(run.pause)
        assertEquals(3, run.removed.size)
    }

    @Test
    fun `a vanished folder is not filled again until the owner says so`() {
        val a = file("10-19 Money/a.pdf", "a")
        sync.run("laptop", listOf(a))
        folder.toFile().deleteRecursively()
        val run = sync.run("laptop", listOf(a))
        assertEquals("vanished", run.pause?.reason)
        assertFalse(folder.exists())
        sync.run("laptop", listOf(a), allow = true)
        assertTrue(folder.resolve("10-19 Money/a.pdf").exists())
        assertNull(sync.state("laptop").pause)
    }

    @Test
    fun `the state lives beside the mirrors, never in a mirror`() {
        sync.run("laptop", listOf(file("a.pdf", "a")))
        assertTrue(root.resolve(MirrorSync.STATE_DIR).resolve("laptop.json").exists())
        assertEquals(listOf("a.pdf"), folder.listDirectoryEntries().map { it.name })
    }
}
