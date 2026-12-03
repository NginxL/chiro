package chiro.core.plan

import chiro.core.intake.Filing
import chiro.core.intake.Inbox
import chiro.core.journal.JournalEvent
import chiro.core.service.VaultService
import chiro.core.vault.VaultScanner
import java.nio.file.Path
import java.time.LocalDate
import kotlin.io.path.createDirectories
import kotlin.io.path.createTempDirectory
import kotlin.io.path.exists
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Renaming and creating areas, categories and ID folders, and deleting empty ones. */
class FolderRenameTest {
    private val sample = Path.of(System.getProperty("chiro.sampleVault") ?: "../sample-vault")
    private val vault: Path =
        createTempDirectory("chiro-rename").resolve("vault").also {
            sample.toFile().copyRecursively(it.toFile())
            it.resolve(".chiro").toFile().deleteRecursively()
        }
    private val service = VaultService(vault).also { it.sync() }

    private val area = "50-59 Zuhause"
    private val category = "$area/52 Energie & Wasser"
    private val strom = "$category/52.01 Stadtwerke Musterstadt Strom"
    private val renamed = "$category/52.01 Stadtwerke Strom"
    private val personal = "90-99 Persönlich"

    @AfterTest
    fun cleanUp() {
        vault.parent.toFile().deleteRecursively()
    }

    private fun scan() = VaultScanner(vault, verifyHashes = false).scan()

    private fun note(folder: String) = vault.resolve("$folder/${folder.substringAfterLast('/')}.md")

    private fun refused(
        op: Op,
        by: String = "user",
    ) = assertFailsWith<PlanRejected> { service.propose(listOf(op), by) }.reasons.single()

    private fun applied(vararg ops: Op) = service.apply(service.propose(ops.toList(), "user").id)

    private fun documentsIn(folder: String) =
        service.snapshot!!.documents.filter {
            it.location.folder == folder ||
                it.location.folder.startsWith(
                    "$folder/",
                )
        }

    @Test
    fun `an ID folder is renamed with its folder note, its documents move, and undo names it back`() {
        val ids = documentsIn(strom).map { it.meta.id!! }.sorted()
        assertEquals(2, ids.size)

        val plan = service.propose(listOf(RenameFolder(strom, "52.01 Stadtwerke Strom")), "user")
        assertEquals(
            listOf(
                "rename folder 52.01 Stadtwerke Musterstadt Strom to 52.01 Stadtwerke Strom; " +
                    "the 2 documents below it move with it",
            ),
            plan.effects.map { it.summary },
        )
        assertEquals(strom to renamed, plan.effects.single().from to plan.effects.single().to)
        // Planned against its folder note, and against no note under the new name; not the documents' bytes.
        assertEquals(
            mapOf(
                "$strom/52.01 Stadtwerke Musterstadt Strom.md" to VaultScanner.sha256(note(strom)),
                "$renamed/52.01 Stadtwerke Strom.md" to PlanEngine.ABSENT,
            ),
            plan.before,
        )

        val events = service.apply(plan.id)
        assertEquals(
            listOf(Triple(JournalEvent.FOLDER_MOVED, strom, renamed)),
            events.take(1).map {
                Triple(it.type, it.from, it.to)
            },
        )
        assertEquals(ids, events.filter { it.type == JournalEvent.DOCUMENT_MOVED }.mapNotNull { it.doc }.sorted())
        assertTrue(events.filter { it.type == JournalEvent.DOCUMENT_MOVED }.all { it.to!!.startsWith("$renamed/") })
        assertFalse(vault.resolve(strom).exists())
        // The note is named after the folder, its heading follows, and the owner's text stays.
        assertEquals(
            "---\nchiro: 0\n---\n# 52.01 Stadtwerke Strom\n\nStromvertrag, Zählernummer 1ESY1160447123.\n",
            note(renamed).readText(),
        )
        val snapshot = scan()
        assertEquals(
            ids,
            snapshot.documents
                .filter { it.location.folder == renamed }
                .map { it.meta.id!! }
                .sorted(),
        )
        assertFalse(snapshot.folderNotes.getValue(renamed).lost)
        assertEquals(emptyList(), service.sync(), "chiro journalled its rename; the next sync has nothing to add")

        val undo = service.undo(plan.id)
        assertEquals(listOf<Op>(RenameFolder(renamed, "52.01 Stadtwerke Musterstadt Strom")), undo.ops)
        service.apply(undo.id)
        assertTrue(note(strom).readText().contains("# 52.01 Stadtwerke Musterstadt Strom\n"))
        assertFalse(vault.resolve(renamed).exists())
    }

    @Test
    fun `an area and a category are renamed with everything below, and a heading of the owner's stays`() {
        val below = documentsIn(area).count { it.meta.id != null }
        note(category).writeText("---\nchiro: 0\n---\n# Strom, Gas, Wasser\n")
        service.sync()

        val events = applied(RenameFolder(area, "50-59 Haus & Hof"))
        val moved = "50-59 Haus & Hof"
        assertEquals(
            listOf(JournalEvent.FOLDER_MOVED to area),
            events.filter { it.type.startsWith("folder.") }.map {
                it.type to
                    it.from
            },
        )
        assertEquals(below, events.count { it.type == JournalEvent.DOCUMENT_MOVED })
        assertTrue(note(moved).readText().contains("# 50-59 Haus & Hof"))
        assertTrue(scan().folderNotes.containsKey("$moved/52 Energie & Wasser"), "the notes below keep their names")

        applied(RenameFolder("$moved/52 Energie & Wasser", "52 Energie"))
        assertEquals("---\nchiro: 0\n---\n# Strom, Gas, Wasser\n", note("$moved/52 Energie").readText())
        assertTrue(vault.resolve("$moved/52 Energie/52.01 Stadtwerke Musterstadt Strom").exists())
    }

    @Test
    fun `a renamed folder keeps its number, takes a free name, and only you rename`() {
        assertEquals(
            "operation 1: \"52.02 Stadtwerke\" is not 52.01 and a name; a folder keeps its number when it is renamed",
            refused(RenameFolder(strom, "52.02 Stadtwerke")),
        )
        assertEquals(
            "operation 1: \"53 Energie\" is not 52 and a name; a folder keeps its number when it is renamed",
            refused(RenameFolder(category, "53 Energie")),
        )
        assertContains(refused(RenameFolder(area, "50 Haus")), "is not 50-59 and a name")
        assertContains(refused(RenameFolder(strom, "52.01")), "is not 52.01 and a name")
        assertEquals(
            "operation 1: \"52.01 Strom: alt\" contains a character folder names may not have",
            refused(RenameFolder(strom, "52.01 Strom: alt")),
        )
        assertEquals(
            "operation 1: 52.01 Stadtwerke Musterstadt Strom has that name already",
            refused(RenameFolder(strom, "52.01 Stadtwerke Musterstadt Strom")),
        )
        assertContains(
            refused(RenameFolder("00-09 System", "00-09 Chiro")),
            "is not an area, a category or an ID folder",
        )
        assertContains(
            refused(RenameFolder("00-09 System/02 Eingang", "02 Inbox")),
            "is not an area, a category or an ID folder",
        )
        assertEquals(
            "operation 1: only chiro and you rename folders",
            refused(RenameFolder(strom, "52.01 Strom"), by = "client:01JDX7B2K9Q4M8R6T1V3W5Y7Z0"),
        )
        // Another folder there already has the name, or a file in it would become its note.
        vault.resolve("$category/52.01 Strom").createDirectories()
        assertEquals("operation 1: \"52.01 Strom\" already exists", refused(RenameFolder(strom, "52.01 Strom")))
        vault.resolve("$strom/52.01 Zähler.md").writeText("# Zählerstände\n")
        assertEquals(
            "operation 1: 52.01 Stadtwerke Musterstadt Strom holds a file named 52.01 Zähler.md, which would become its folder note",
            refused(RenameFolder(strom, "52.01 Zähler")),
        )
    }

    @Test
    fun `a change of case only renames the folder and its note on any disk`() {
        applied(RenameFolder(strom, "52.01 Stadtwerke musterstadt strom"))
        val names = vault.resolve(category).listDirectoryEntries().map { it.name }
        assertTrue("52.01 Stadtwerke musterstadt strom" in names, names.toString())
        assertFalse("52.01 Stadtwerke Musterstadt Strom" in names, names.toString())
        val inside =
            vault
                .resolve(
                    "$category/52.01 Stadtwerke musterstadt strom",
                ).listDirectoryEntries()
                .map { it.name }
        assertTrue("52.01 Stadtwerke musterstadt strom.md" in inside, inside.toString())
        assertTrue(inside.none { it.startsWith(".chiro-rename") })
    }

    @Test
    fun `a rule that no longer matches the path is a risk you see`() {
        val policies = vault.resolve("00-09 System/01 Chiro/policies.yaml")
        policies.writeText(
            policies.readText().replace(
                "rules:\n",
                "rules:\n  - name: Strom\n    match: { path: \"$strom/*\" }\n    tier: sealed\n",
            ),
        )
        service.sync()
        val plan = service.propose(listOf(RenameFolder(strom, "52.01 Stadtwerke Strom")), "user")
        assertEquals(1, plan.risks.size, plan.risks.toString())
        assertContains(plan.risks.single(), "operation 1 loosens the tier of 2 documents below 52.01 Stadtwerke Strom")
        assertContains(plan.risks.single(), "from sealed to")
    }

    @Test
    fun `an undo or move planned with the old name finds the folder by its number`() {
        val doc = documentsIn(strom).first().meta.id!!
        val elsewhere = "$personal/91 Ausweise/91.01 Personalausweis"
        val away = service.propose(listOf(Move(doc, elsewhere)), "user")
        service.apply(away.id)
        applied(RenameFolder(strom, "52.01 Stadtwerke Strom"))

        // Undo of the move made before the rename: back to 52.01, under its new name.
        val back = service.undo(away.id)
        assertEquals(renamed, (back.ops.first() as Move).to)
        service.apply(back.id)
        assertEquals(renamed, scan().document(doc)!!.location.folder)
    }

    @Test
    fun `a plan that waits does not file into a folder renamed since`() {
        val doc = documentsIn("$personal/91 Ausweise").first().meta.id!!
        val waiting = service.propose(listOf(Move(doc, strom)), "user")
        applied(RenameFolder(strom, "52.01 Stadtwerke Strom"))
        val e = assertFailsWith<PlanRejected> { service.apply(waiting.id) }
        assertEquals(listOf("52.01 Stadtwerke Musterstadt Strom is no longer there; plan again"), e.reasons)
        assertFalse(vault.resolve(strom).exists(), "no second folder with 52.01")
    }

    @Test
    fun `areas, categories and IDs are made where their number fits and is free`() {
        val clubs = "$personal/96 Vereine"
        val events = applied(CreateFolder(clubs, tier = null), CreateFolder("$clubs/96.01 Sportverein", tier = null))
        assertEquals(listOf(clubs, "$clubs/96.01 Sportverein"), events.map { it.path })
        assertEquals("---\nchiro: 0\n---\n# 96 Vereine\n", note(clubs).readText())

        assertEquals(
            "operation 1: 91 is 91 Ausweise already; one number names one folder",
            refused(CreateFolder("$personal/91 Pässe", tier = null)),
        )
        assertEquals(
            "operation 1: \"82 Vereine\" is no folder name chiro makes there; a category in 90-99 Persönlich " +
                "is named like \"91 Name\", from 90 to 99",
            refused(CreateFolder("$personal/82 Vereine", tier = null)),
        )
        assertContains(refused(CreateFolder("$clubs/96.00 Allgemein", tier = null)), "from 96.01 to 96.99")
        assertContains(
            refused(CreateFolder("$personal/93 Ehrenamt/93.01 Verein", tier = null)),
            "category \"$personal/93 Ehrenamt\" does not exist",
        )
        assertContains(refused(CreateFolder("00-09 System/03 Archiv", tier = null)), "the System area is chiro's")
        assertEquals(
            "operation 1: 10-19 is 10-19 Finanzen already; one number names one folder",
            refused(CreateFolder("10-19 Geld", tier = null)),
        )
        assertContains(refused(CreateFolder("Archiv", tier = null)), "an area is named like \"40-49 Name\"")

        // A free area number: made in the canonical form only.
        vault.resolve("70-79 Bildung").toFile().deleteRecursively()
        service.sync()
        assertContains(refused(CreateFolder("70 Lernen", tier = null)), "an area is named like")
        applied(CreateFolder("70-79 Lernen", tier = "sealed"))
        assertEquals("sealed", scan().folderNotes.getValue("70-79 Lernen").tier)
    }

    @Test
    fun `an empty area or category is deleted, a full one is refused, and undo brings it back`() {
        val clubs = "$personal/96 Vereine"
        applied(CreateFolder(clubs, tier = null), CreateFolder("$clubs/96.01 Sportverein", tier = null))
        assertEquals(
            "operation 1: 96 Vereine still holds 96.01 Sportverein; delete it first",
            refused(RemoveFolder(clubs)),
        )
        assertContains(refused(RemoveFolder(personal)), "90-99 Persönlich still holds")

        applied(RemoveFolder("$clubs/96.01 Sportverein"))
        val removal = service.propose(listOf(RemoveFolder(clubs)), "user")
        assertEquals(
            listOf("delete empty folder 96 Vereine; its folder note goes to the trash"),
            removal.effects.map {
                it.summary
            },
        )
        service.apply(removal.id)
        assertFalse(vault.resolve(clubs).exists())
        assertEquals(listOf("96", "96.01"), scan().trashedFolderNotes.mapNotNull { it.number }.sorted())

        service.apply(service.undo(removal.id).id)
        assertEquals("---\nchiro: 0\n---\n# 96 Vereine\n", note(clubs).readText())
    }

    @Test
    fun `a document comes back with its ID folder and category when both were deleted`() {
        val ausweise = "$personal/91 Ausweise"
        val id = "$ausweise/91.01 Personalausweis"
        val doc = documentsIn(id).single().meta.id!!
        applied(Trash(doc))
        applied(RemoveFolder(id))
        applied(RemoveFolder(ausweise))

        val restore = service.propose(listOf(Restore(doc)), "user")
        assertEquals(listOf("restore_folder", "restore_folder", "restore"), restore.ops.map { opName(it) })
        service.apply(restore.id)
        assertEquals(id, scan().document(doc)!!.location.folder)
        assertTrue(note(ausweise).exists())
    }

    @Test
    fun `filing from the inbox makes a new category and its first ID in one plan`() {
        val box = Inbox(service)
        val document = service.snapshot!!.documents.first { it.path.endsWith("Rechnung_8817.pdf") }
        val folder = "$personal/96 Vereine/96.01 Sportverein"
        val plan =
            box.file(
                document.meta.id!!,
                Filing(folder, "Mitgliedsbeitrag", LocalDate.of(2026, 10, 1), "TSV Musterstadt", createFolder = true),
            )
        assertEquals(
            listOf("create_folder", "create_folder", "move", "rename", "set_metadata"),
            plan.ops.map { opName(it) },
        )
        assertEquals("$personal/96 Vereine", (plan.ops[0] as CreateFolder).path)
        assertEquals(null, (plan.ops[0] as CreateFolder).tier, "the new category inherits")
        service.apply(plan.id)
        assertEquals(folder, scan().document(document.meta.id!!)!!.location.folder)
    }

    private fun opName(op: Op) = op::class.simpleName!!.replace(Regex("([a-z])([A-Z])"), "$1_$2").lowercase()
}
