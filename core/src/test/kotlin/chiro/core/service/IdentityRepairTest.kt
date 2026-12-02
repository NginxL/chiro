package chiro.core.service

import chiro.core.journal.JournalEvent
import chiro.core.plan.Move
import chiro.core.text.TestPdfs
import chiro.core.vault.Flags
import chiro.core.vault.Frontmatter
import chiro.core.vault.Problem
import chiro.core.vault.VaultScanner
import java.nio.file.Path
import kotlin.io.path.appendBytes
import kotlin.io.path.copyTo
import kotlin.io.path.createDirectories
import kotlin.io.path.createTempDirectory
import kotlin.io.path.exists
import kotlin.io.path.moveTo
import kotlin.io.path.readText
import kotlin.io.path.writeBytes
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The repairs chiro makes by itself when a sync finds things out of step. */
class IdentityRepairTest {
    private val sample = Path.of(System.getProperty("chiro.sampleVault") ?: "../sample-vault")
    private val vault: Path =
        createTempDirectory("chiro-repair").resolve("vault").also {
            sample.toFile().copyRecursively(it.toFile())
            it.resolve(".chiro").toFile().deleteRecursively()
        }
    private val strom = "50-59 Zuhause/52 Energie & Wasser/52.01 Stadtwerke Musterstadt Strom"
    private val bank = "10-19 Finanzen/11 Bank & Depot/11.01 Hanse Direktbank"
    private val bill = "2026-02-14 Stadtwerke Musterstadt - Jahresabrechnung Strom 2025.pdf"

    @AfterTest
    fun cleanUp() {
        vault.parent.toFile().deleteRecursively()
    }

    private fun notesOf(path: String) = Frontmatter.parse(vault.resolve("$path.md").readText())!!

    private fun problems(vararg codes: Problem.Code) = VaultScanner(vault).scan().problems.filter { it.code in codes }

    private fun List<JournalEvent>.kinds() = map { it.type to it.by }

    @Test
    fun `a document moved without its notes file gets it back, and keeps its id`() {
        val service = VaultService(vault).also { it.sync() }
        val id =
            service.snapshot!!
                .documents
                .single { it.path == "$strom/$bill" }
                .meta.id!!
        // Moved in a file manager, the notes file left behind.
        vault.resolve("$strom/$bill").moveTo(vault.resolve("$bank/$bill"))
        val events = service.sync()
        assertEquals(
            listOf(
                JournalEvent.DOCUMENT_ADDED to "external",
                JournalEvent.DOCUMENT_MISSING to "external",
                JournalEvent.DOCUMENT_MOVED to "chiro",
            ),
            events.kinds(),
        )
        assertEquals("$strom/$bill" to "$bank/$bill", events.last().from to events.last().to)
        assertEquals("$bank/$bill.md", service.snapshot!!.document(id)!!.notesPath)
        assertFalse(vault.resolve("$strom/$bill.md").exists())
        assertEquals(emptyList(), problems(Problem.Code.ORPHANED_NOTES_FILE, Problem.Code.MISSING_NOTES_FILE))

        // Renamed in place: the notes file follows the name, in `file:` and in the embed.
        val renamed = "Stromrechnung 2025.pdf"
        vault.resolve("$bank/$bill").moveTo(vault.resolve("$bank/$renamed"))
        service.sync()
        val notes = notesOf("$bank/$renamed")
        assertEquals(id, notes.data["id"])
        assertEquals(renamed, notes.data["file"])
        assertTrue(notes.body.startsWith("![[$renamed]]"), notes.body)
        assertEquals(emptyList(), service.sync()) // in step now

        // chiro's repairs have nothing to undo: the next sync would only make them again.
        assertFailsWith<IllegalArgumentException> { service.undo(events.last().plan!!) }
    }

    @Test
    fun `a new file in an ID folder becomes a document, named by its file name and checked`() {
        val service = VaultService(vault).also { it.sync() }
        val letter = "2026-11-20 Stadtwerke Musterstadt - Abschlag Dezember 2026.pdf"
        TestPdfs.letter(vault.resolve("$strom/$letter"), listOf("Abschlag Dezember 2026"), hidden = TestPdfs.INJECTION)
        vault.resolve("$strom/Zaehlerstand_Foto.jpg").writeBytes(byteArrayOf(1, 2, 3))
        // Outside an ID folder chiro never files, and the inbox is intake's.
        vault.resolve("50-59 Zuhause/52 Energie & Wasser/lose.pdf").writeBytes(byteArrayOf(4, 5, 6))
        vault.resolve("00-09 System/02 Eingang/neu.pdf").writeBytes(byteArrayOf(7, 8, 9))

        val events = service.sync()
        assertEquals(4, events.count { it.type == JournalEvent.DOCUMENT_ADDED && it.by == "external" })
        assertEquals(2, events.count { it.type == JournalEvent.DOCUMENT_ADDED && it.by == "chiro" })

        val pdf = notesOf("$strom/$letter").data
        assertEquals("external", pdf["source"])
        assertEquals("2026-11-20", pdf["date"])
        assertEquals("document", pdf["date_source"])
        assertEquals("Stadtwerke Musterstadt", pdf["correspondent"])
        assertEquals("Abschlag Dezember 2026", pdf["title"])
        assertEquals(VaultScanner.sha256(vault.resolve("$strom/$letter")), pdf["sha256"])
        assertEquals(listOf(Flags.INJECTION_SUSPECT, Flags.HIDDEN_TEXT), pdf["flags"])

        val photo = notesOf("$strom/Zaehlerstand_Foto.jpg").data
        assertEquals("Zaehlerstand Foto", photo["title"])
        assertEquals("received", photo["date_source"])
        assertNull(photo["flags"])

        assertFalse(vault.resolve("50-59 Zuhause/52 Energie & Wasser/lose.pdf.md").exists())
        assertFalse(vault.resolve("00-09 System/02 Eingang/neu.pdf.md").exists())
    }

    @Test
    fun `a copied pair gives the copy an id of its own`() {
        val service = VaultService(vault).also { it.sync() }
        val id =
            service.snapshot!!
                .documents
                .single { it.path == "$strom/$bill" }
                .meta.id!!
        vault.resolve("$strom/$bill").copyTo(vault.resolve("$bank/$bill"))
        vault.resolve("$strom/$bill.md").copyTo(vault.resolve("$bank/$bill.md"))

        val events = service.sync()
        assertEquals(
            listOf(JournalEvent.DOCUMENT_ADDED to "external", JournalEvent.DOCUMENT_METADATA to "chiro"),
            events.kinds(),
        )
        assertNull(events.first().doc) // the copy is not the original, not even for a moment
        assertEquals(id, notesOf("$strom/$bill").data["id"])
        val copy = notesOf("$bank/$bill").data["id"]
        assertNotEquals(id, copy)
        assertEquals(copy, events.last().doc)
        assertEquals(emptyList(), problems(Problem.Code.DUPLICATE_ID))

        // Without chiro's state (`.chiro/` deleted), the journal tells which one is the original.
        val hanse = "10-19 Finanzen/12 Rechnungen & Belege/12.02 Bohnenglück"
        service.apply(service.propose(listOf(Move(id, hanse)), "user").id)
        vault.resolve(".chiro").toFile().deleteRecursively()
        val elsewhere = vault.resolve("$strom/Kopie").createDirectories()
        vault.resolve("$hanse/$bill").copyTo(elsewhere.resolve(bill))
        vault.resolve("$hanse/$bill.md").copyTo(elsewhere.resolve("$bill.md"))
        val restarted = VaultService(vault)
        restarted.sync()
        assertEquals(id, notesOf("$hanse/$bill").data["id"])
        assertNotEquals(id, notesOf("$strom/Kopie/$bill").data["id"])
    }

    @Test
    fun `an outside edit is accepted, with the flags the new bytes call for`() {
        val service = VaultService(vault).also { it.sync() }
        val file = vault.resolve("$strom/$bill")
        file.appendBytes("\n% edited outside chiro\n".toByteArray())
        val events = service.sync()
        assertEquals(
            listOf(JournalEvent.DOCUMENT_CHANGED to "external", JournalEvent.DOCUMENT_METADATA to "chiro"),
            events.kinds(),
        )
        assertEquals(VaultScanner.sha256(file), notesOf("$strom/$bill").data["sha256"])
        assertEquals(emptyList(), problems(Problem.Code.HASH_MISMATCH))
        assertEquals(emptyList(), service.sync())

        // A PDF replaced by one with hidden instructions gets its flags.
        TestPdfs.letter(file, listOf("Jahresabrechnung Strom 2025"), hidden = TestPdfs.INJECTION)
        service.sync()
        assertEquals(listOf(Flags.INJECTION_SUSPECT, Flags.HIDDEN_TEXT), notesOf("$strom/$bill").data["flags"])
    }

    @Test
    fun `bytes that changed under the same size and time are damage, accepted only once touched`() {
        val service = VaultService(vault).also { it.sync() }
        val file = vault.resolve("$strom/$bill").toFile()
        val hash = notesOf("$strom/$bill").data["sha256"]
        val modified = file.lastModified()
        val bytes = file.readBytes()
        bytes[bytes.size / 2] = (bytes[bytes.size / 2] + 1).toByte() // one flipped byte: bit rot
        file.writeBytes(bytes)
        file.setLastModified(modified)

        assertEquals(listOf(JournalEvent.DOCUMENT_CHANGED to "external"), service.sync(full = true).kinds())
        assertEquals(setOf("$strom/$bill"), service.snapshot!!.rot)
        assertEquals(hash, notesOf("$strom/$bill").data["sha256"])
        assertEquals(emptyList(), service.sync()) // a quick scan remembers it
        assertEquals(1, problems(Problem.Code.HASH_MISMATCH).size)

        // A new modification time says something wrote the file: the bytes are accepted then.
        file.setLastModified(modified + 60_000)
        assertEquals(listOf(JournalEvent.DOCUMENT_METADATA to "chiro"), service.sync().kinds())
        assertEquals(VaultScanner.sha256(file.toPath()), notesOf("$strom/$bill").data["sha256"])
    }

    @Test
    fun `what does not fit one repair exactly is left for chiro doctor`() {
        val service = VaultService(vault).also { it.sync() }
        // The bill copied to one folder and moved to another, its notes file left behind:
        // one orphan, two files with its bytes and its name. Neither is certain.
        vault.resolve("$strom/$bill").copyTo(vault.resolve("$bank/$bill"))
        val other = "10-19 Finanzen/12 Rechnungen & Belege/12.02 Bohnenglück"
        vault.resolve("$strom/$bill").moveTo(vault.resolve("$other/$bill"))
        val events = service.sync()
        assertTrue(events.none { it.by == "chiro" }, events.toString())
        assertTrue(vault.resolve("$strom/$bill.md").exists())
        assertEquals(1, problems(Problem.Code.ORPHANED_NOTES_FILE).size)
        assertEquals(2, problems(Problem.Code.MISSING_NOTES_FILE).size)
    }
}
