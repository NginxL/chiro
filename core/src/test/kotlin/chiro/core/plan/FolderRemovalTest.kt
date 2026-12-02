package chiro.core.plan

import chiro.core.journal.JournalEvent
import chiro.core.service.VaultService
import chiro.core.vault.Frontmatter
import chiro.core.vault.NotesMeta
import chiro.core.vault.VaultScanner
import java.nio.file.Path
import java.time.LocalDate
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.moveTo
import kotlin.io.path.name
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Deleting an empty ID folder, its folder note in the trash, and what brings it back. */
class FolderRemovalTest {
    private val sample = Path.of(System.getProperty("chiro.sampleVault") ?: "../sample-vault")
    private val vault: Path =
        createTempDirectory().resolve("vault").also {
            sample.toFile().copyRecursively(it.toFile())
            it.resolve(".chiro").toFile().deleteRecursively()
        }
    private val service = VaultService(vault).also { it.sync() }

    private val category = "50-59 Zuhause/52 Energie & Wasser"
    private val strom = "$category/52.01 Stadtwerke Musterstadt Strom"
    private val today = LocalDate.now(service.zone)

    @AfterTest
    fun cleanUp() {
        vault.parent.toFile().deleteRecursively()
    }

    private fun createTempDirectory() = kotlin.io.path.createTempDirectory("chiro-folders")

    private fun id(sampleKey: String): String =
        service.snapshot!!
            .documents
            .first { it.meta.raw["sample"] == sampleKey }
            .meta.id!!

    private fun scan() = VaultScanner(vault, verifyHashes = false).scan()

    private fun note(folder: String) = vault.resolve("$folder/${folder.substringAfterLast('/')}.md")

    /** A new empty ID folder whose note says more than a tier: settings and the owner's own text. */
    private fun emptyFolder(name: String = "52.09 Fernwärme"): Pair<String, String> {
        val folder = "$category/$name"
        service.apply(service.propose(listOf(CreateFolder(folder, tier = "sealed")), "user").id)
        val text = "---\nchiro: 0\ntier: sealed\nocr: off\ninjection: patterns\n---\n# $name\n\nAblesung im Keller.\n"
        note(folder).writeText(text)
        service.sync()
        return folder to text
    }

    /** Trashes both documents of 52.01, then deletes the folder. */
    private fun emptyAndDeleteStrom(): Pair<String, String> {
        val annual = id("electricity-annual-2025")
        val advance = id("electricity-advance-2026")
        service.apply(service.propose(listOf(Trash(annual), Trash(advance)), "user").id)
        service.apply(service.propose(listOf(RemoveFolder(strom)), "user").id)
        assertFalse(vault.resolve(strom).exists())
        return annual to advance
    }

    @Test
    fun `an empty ID folder goes, its folder note to the trash, and undo brings both back as they were`() {
        val (folder, text) = emptyFolder()
        vault.resolve("$folder/.DS_Store").writeText("finder")

        val plan = service.propose(listOf(RemoveFolder(folder)), "user")
        val op = plan.ops.single() as RemoveFolder
        assertTrue(op.trash != null, "the trash entry is named when the plan is made")
        assertEquals(
            listOf("delete empty folder 52.09 Fernwärme; its folder note goes to the trash"),
            plan.effects.map { it.summary },
        )
        assertEquals(setOf("$folder/52.09 Fernwärme.md"), plan.before.keys)

        val events = service.apply(plan.id)
        val trashed = ".trash/${today}_${op.trash}/52.09 Fernwärme.md"
        assertEquals(
            listOf(Triple(JournalEvent.FOLDER_REMOVED, folder, trashed)),
            events.map {
                Triple(it.type, it.path, it.to)
            },
        )
        assertFalse(vault.resolve(folder).exists(), "the folder and what Finder wrote there are gone")
        val data = Frontmatter.parse(vault.resolve(trashed).readText())!!
        assertEquals(folder, data.data[NotesMeta.TRASHED_FROM])
        assertEquals("user", data.data[NotesMeta.TRASHED_BY])
        assertEquals(plan.id, data.data[NotesMeta.TRASHED_PLAN])
        assertEquals("sealed", data.data["tier"])
        assertTrue("Ablesung im Keller." in data.body)

        // In the trash it is a folder note of a folder that is gone: no document, no folder of the vault.
        val snapshot = scan()
        assertEquals(listOf(folder), snapshot.trashedFolderNotes.map { it.folder })
        assertTrue(snapshot.documents.none { it.path == trashed })
        assertNull(snapshot.folderNotes[folder])
        assertEquals(emptyList(), service.sync(), "nothing to journal again")

        val undo = service.undo(plan.id)
        assertEquals(listOf<Op>(RestoreFolder(folder, op.trash)), undo.ops)
        assertEquals(listOf("restore folder 52.09 Fernwärme with its folder note"), undo.effects.map { it.summary })
        assertEquals(listOf("sealed"), undo.effects.map { it.tierAfter })
        val back = service.apply(undo.id)
        assertEquals(
            listOf(Triple(JournalEvent.FOLDER_CREATED, folder, trashed)),
            back.map {
                Triple(it.type, it.path, it.from)
            },
        )
        assertEquals(text, note(folder).readText(), "settings and text as they were, without the trashed keys")
        assertFalse(vault.resolve(trashed).parent.exists(), "the trash entry went with its note")
        assertEquals(emptyList(), scan().trashedFolderNotes)
    }

    @Test
    fun `only an empty folder is deleted, and only by you or chiro`() {
        fun refused(
            op: Op,
            by: String = "user",
        ) = assertFailsWith<PlanRejected> { service.propose(listOf(op), by) }.reasons.single()

        assertEquals(
            "operation 1: 52.01 Stadtwerke Musterstadt Strom still holds 2 documents; move them to another folder " +
                "or put them in the trash first",
            refused(RemoveFolder(strom)),
        )
        // An area or category is deleted only when empty too; the System area never.
        assertEquals(
            "operation 1: 52 Energie & Wasser still holds 2 documents; move them to another folder or put them in the trash first",
            refused(RemoveFolder(category)),
        )
        assertTrue("50-59 Zuhause still holds" in refused(RemoveFolder("50-59 Zuhause")))
        assertTrue("not an area, a category or an ID folder" in refused(RemoveFolder("00-09 System/02 Eingang")))
        assertTrue("not an area, a category or an ID folder" in refused(RemoveFolder("00-09 System")))
        val (folder, _) = emptyFolder()
        assertEquals(
            "operation 1: only chiro and you remove folders",
            refused(RemoveFolder(folder), by = "client:01JDX7B2K9Q4M8R6T1V3W5Y7Z0"),
        )

        // A sync conflict and a subfolder are no documents, and nobody's to delete either.
        vault.resolve("$folder/Zähler.sync-conflict-20261130.pdf").writeText("%PDF")
        vault.resolve("$folder/Fotos").createDirectories()
        assertEquals(
            "operation 1: 52.09 Fernwärme holds Fotos/, Zähler.sync-conflict-20261130.pdf, which are no document; move them out first",
            refused(RemoveFolder(folder)),
        )

        // Documents an earlier operation of the plan trashes no longer count.
        val annual = id("electricity-annual-2025")
        val advance = id("electricity-advance-2026")
        val plan = service.propose(listOf(Trash(annual), Trash(advance), RemoveFolder(strom)), "user")
        assertEquals(3, plan.effects.size)
    }

    @Test
    fun `a document whose folder is gone brings the folder back, with its note, when it is restored`() {
        note(strom).writeText("---\nchiro: 0\ntier: ask\n---\n# 52.01 Stadtwerke Musterstadt Strom\n")
        service.sync()
        val (annual, advance) = emptyAndDeleteStrom()
        val entry = scan().trashedFolderNotes.single().entry

        val plan = service.propose(listOf(Restore(annual)), "user")
        assertEquals(listOf(RestoreFolder(strom, entry), Restore(annual)), plan.ops)
        assertEquals(
            listOf("restore folder 52.01 Stadtwerke Musterstadt Strom with its folder note", "restore ${doc(annual)}"),
            plan.effects.map { it.summary },
        )
        // It comes back as it left: no risk to confirm.
        assertEquals(listOf("ask", "ask"), plan.effects.map { it.tierAfter })
        assertEquals(emptyList(), plan.risks)
        service.apply(plan.id)
        assertEquals("ask", scan().folderNotes[strom]?.tier)
        assertEquals(
            strom,
            scan()
                .documents
                .single { it.meta.id == annual }
                .location.folder,
        )

        // The second one finds its folder there.
        assertEquals(listOf<Op>(Restore(advance)), service.propose(listOf(Restore(advance)), "user").ops)

        // Undoing the restore trashes the document and deletes the folder again.
        val undo = service.undo(plan.id)
        assertEquals(listOf(Trash::class, RemoveFolder::class), undo.ops.map { it::class })
        service.apply(undo.id)
        assertFalse(vault.resolve(strom).exists())
    }

    @Test
    fun `restoring goes by number, to the folder that has it now, with a looser tier a risk`() {
        note(strom).writeText("---\nchiro: 0\ntier: sealed\n---\n# 52.01 Stadtwerke Musterstadt Strom\n")
        service.sync()
        val (annual, _) = emptyAndDeleteStrom()
        val now = "$category/52.01 Stromanbieter"
        service.apply(service.propose(listOf(CreateFolder(now, tier = null)), "user").id)

        val plan = service.propose(listOf(Restore(annual)), "user")
        assertEquals(listOf<Op>(Restore(annual, to = now)), plan.ops)
        val effect = plan.effects.single()
        assertEquals(
            "restore ${doc(annual)} to 52.01 Stromanbieter (it came from 52.01 Stadtwerke Musterstadt Strom)",
            effect.summary,
        )
        assertEquals("sealed" to "redacted", effect.tierBefore to effect.tierAfter)
        assertEquals(listOf("operation 1 restores ${doc(annual)} as redacted; it was sealed"), plan.risks)
        service.apply(plan.id)
        assertEquals(
            now,
            scan()
                .documents
                .single { it.meta.id == annual }
                .location.folder,
        )

        // The trashed note cannot come back beside it: one number names one folder.
        val entry = scan().trashedFolderNotes.single().entry
        val refused =
            assertFailsWith<PlanRejected> { service.propose(listOf(RestoreFolder(strom, entry)), "user") }
        assertEquals(
            listOf("operation 1: 52.01 is 52.01 Stromanbieter now; one number names one folder"),
            refused.reasons,
        )
    }

    @Test
    fun `a plain folder inside an ID folder is made again on restore, as before`() {
        val scans = "$strom/Scans"
        vault.resolve(scans).createDirectories()
        val annual = id("electricity-annual-2025")
        service.apply(service.propose(listOf(Move(annual, scans)), "user").id)
        service.apply(service.propose(listOf(Trash(annual)), "user").id)
        vault.resolve(scans).toFile().delete()
        service.sync()

        val plan = service.propose(listOf(Restore(annual)), "user")
        assertEquals(listOf<Op>(Restore(annual)), plan.ops)
        service.apply(plan.id)
        assertEquals(
            scans,
            scan()
                .documents
                .single { it.meta.id == annual }
                .location.folder,
        )
    }

    @Test
    fun `a renamed category takes the folder back under its new name`() {
        val (annual, _) = emptyAndDeleteStrom()
        val renamed = "50-59 Zuhause/52 Energie"
        vault.resolve(category).moveTo(vault.resolve(renamed))
        vault.resolve("$renamed/52 Energie & Wasser.md").moveTo(vault.resolve("$renamed/52 Energie.md"))
        service.sync()

        val plan = service.propose(listOf(Restore(annual)), "user")
        val back = "$renamed/52.01 Stadtwerke Musterstadt Strom"
        assertEquals(listOf(RestoreFolder::class, Restore::class), plan.ops.map { it::class })
        assertEquals(back, (plan.ops[0] as RestoreFolder).path)
        assertEquals(back, (plan.ops[1] as Restore).to)
        service.apply(plan.id)
        assertTrue(note(back).exists())
        assertEquals(
            back,
            scan()
                .documents
                .single { it.meta.id == annual }
                .location.folder,
        )
    }

    @Test
    fun `the note of a gone folder keeps what was trashed from it held, and goes with the last of it`() {
        note(strom).writeText("---\nchiro: 0\nhold: true\n---\n# 52.01 Stadtwerke Musterstadt Strom\n")
        service.sync()
        val (annual, advance) = emptyAndDeleteStrom()

        // The sample's own trashed advance came from there too.
        val fromStrom = service.trash(today).filter { it.document.meta.trashedFrom == strom }
        assertEquals(listOf(true, true, true), fromStrom.map { it.held })
        assertEquals(emptyList(), service.purgeTrash(today.plusDays(400), by = "user", everything = true))
        assertEquals(1, service.trashedFolders(today).size, "held, the note stays too")

        // Without the hold: its own days in the trash, then the note after the last document.
        val trashed = vault.resolve(scan().trashedFolderNotes.single().path)
        trashed.writeText(trashed.readText().replace("hold: true\n", "trash_retention_days: 5\n"))
        service.sync()
        val mine = service.trash(today).filter { it.document.meta.id in setOf(annual, advance) }
        assertEquals(listOf(today.plusDays(5), today.plusDays(5)), mine.map { it.purgeOn })
        val folder = service.trashedFolders(today).single()
        assertEquals(3, folder.documents)
        assertFalse(folder.due(today.plusDays(6)), "not while documents from it are in the trash")

        val events = service.purgeTrash(today.plusDays(6))
        assertEquals(
            List(3) { JournalEvent.DOCUMENT_PURGED } + JournalEvent.FOLDER_PURGED,
            events.map { it.type },
        )
        assertEquals(strom, events.last().from)
        assertEquals(emptyList(), service.trashedFolders(today))
        assertFalse(trashed.parent.exists())
    }

    @Test
    fun `emptying the trash takes the note of an empty folder deleted today`() {
        val (folder, _) = emptyFolder()
        service.apply(service.propose(listOf(RemoveFolder(folder)), "user").id)
        assertEquals(emptyList(), service.purgeTrash(today), "not due yet")
        val events = service.purgeTrash(today, by = "user", everything = true)
        assertEquals(
            listOf(JournalEvent.FOLDER_PURGED to folder),
            events.filter { it.type == JournalEvent.FOLDER_PURGED }.map { it.type to it.from },
        )
        assertTrue(vault.resolve(".trash").listDirectoryEntries().none { it.name.startsWith("${today}_") })
    }

    private fun doc(id: String) = scan().documents.single { it.meta.id == id }.fileName
}
