package chiro.core.plan

import chiro.core.journal.JournalEvent
import chiro.core.service.CloseGaps
import chiro.core.service.VaultService
import chiro.core.vault.JohnnyDecimal
import chiro.core.vault.Location
import java.nio.file.Path
import kotlin.io.path.createTempDirectory
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** Closing a category's gaps by renumbering its ID folders, and what finds them afterwards. */
class CloseGapsTest {
    private val sample = Path.of(System.getProperty("chiro.sampleVault") ?: "../sample-vault")
    private val vault: Path =
        createTempDirectory("chiro-gaps").resolve("vault").also {
            sample.toFile().copyRecursively(it.toFile())
            it.resolve(".chiro").toFile().deleteRecursively()
        }
    private val service = VaultService(vault).also { it.sync() }

    private val category = "50-59 Zuhause/52 Energie & Wasser"
    private val strom = "$category/52.01 Stadtwerke Musterstadt Strom"

    @AfterTest
    fun cleanUp() {
        vault.parent.toFile().deleteRecursively()
    }

    private fun applied(vararg ops: Op) = service.apply(service.propose(ops.toList(), "user").id)

    private fun close(): Plan {
        val proposal = CloseGaps.propose(vault, service.snapshot!!, category, service.pendingPlans())
        return service.propose(proposal.ops, "user", proposal.risks)
    }

    private fun idFolders() =
        JohnnyDecimal
            .folders(vault)
            .filter { it.startsWith("$category/") }
            .map { it.substringAfterLast('/') }
            .sorted()

    private fun docsIn(folder: String) = service.snapshot!!.documents.filter { it.location.folder == folder }

    @Test
    fun `the gaps close in one plan, notes and documents move along, and undo gives the numbers back`() {
        applied(CreateFolder("$category/52.04 Wasser"), CreateFolder("$category/52.07 Gas"))
        // A document in 52.07, so something moves with it.
        val doc = docsIn(strom).first()
        applied(Move(doc.meta.id!!, "$category/52.07 Gas"))

        val plan = close()
        assertEquals(
            listOf(
                RenameFolder("$category/52.04 Wasser", "52.02 Wasser", renumber = true),
                RenameFolder("$category/52.07 Gas", "52.03 Gas", renumber = true),
            ),
            plan.ops,
        )
        assertEquals(
            listOf(
                "renumber folder 52.04 Wasser to 52.02",
                "renumber folder 52.07 Gas to 52.03; the document below it moves with it",
            ),
            plan.effects.map { it.summary },
        )
        assertContains(plan.risks.first(), "numbers change: 52.04 → 52.02, 52.07 → 52.03")
        assertTrue(plan.risks.any { "links in Markdown notes" in it })

        val events = service.apply(plan.id)
        assertEquals(
            listOf("52.01 Stadtwerke Musterstadt Strom", "52.02 Wasser", "52.03 Gas"),
            idFolders(),
        )
        assertTrue(vault.resolve("$category/52.03 Gas/52.03 Gas.md").exists())
        assertContains(vault.resolve("$category/52.03 Gas/52.03 Gas.md").readText(), "# 52.03 Gas")
        assertEquals(1, docsIn("$category/52.03 Gas").size)
        assertTrue(events.any { it.type == JournalEvent.FOLDER_MOVED && it.to == "$category/52.03 Gas" })
        assertTrue(events.any { it.type == JournalEvent.DOCUMENT_MOVED && it.doc == doc.meta.id })

        service.apply(service.undo(plan.id).id)
        assertEquals(
            listOf("52.01 Stadtwerke Musterstadt Strom", "52.04 Wasser", "52.07 Gas"),
            idFolders(),
        )
    }

    @Test
    fun `a folder that was renumbered is found by its name, by an undo and by an inbox suggestion`() {
        applied(CreateFolder("$category/52.07 Gas"))
        val doc = docsIn(strom).first()
        val moved = service.propose(listOf(Move(doc.meta.id!!, "$category/52.07 Gas")), "user")
        service.apply(moved.id)
        // Moved back out, then the gap closed: an undo of that move back out names 52.07 Gas.
        val back = service.propose(listOf(Move(doc.meta.id!!, strom)), "user")
        service.apply(back.id)
        service.apply(close().id)
        assertEquals(listOf("52.01 Stadtwerke Musterstadt Strom", "52.02 Gas"), idFolders())
        val undo = service.undo(back.id)
        assertEquals("$category/52.02 Gas", (undo.ops.single() as Move).to)
        // An inbox suggestion of the old path finds it too.
        assertEquals("$category/52.02 Gas", JohnnyDecimal.current(vault, "$category/52.07 Gas"))
    }

    @Test
    fun `a number a deleted folder holds in the trash stays free`() {
        applied(
            CreateFolder("$category/52.02 Wasser"),
            CreateFolder("$category/52.03 Gas"),
            CreateFolder("$category/52.05 Fernwärme"),
        )
        applied(RemoveFolder("$category/52.02 Wasser"))
        val proposal = CloseGaps.propose(vault, service.snapshot!!, category, emptyList())
        assertEquals(setOf("52.02"), proposal.held.keys)
        // 52.03 stays, 52.05 takes 52.04: 52.02 is the deleted folder's, restored by its number.
        assertEquals(
            listOf(RenameFolder("$category/52.05 Fernwärme", "52.04 Fernwärme", renumber = true)),
            proposal.ops,
        )
        assertTrue(proposal.risks.any { "52.02 stays free" in it && "in the trash" in it }, proposal.risks.toString())
        service.apply(service.propose(proposal.ops, "user", proposal.risks).id)
        // The deleted folder still comes back with its number.
        val entry =
            service
                .trashedFolders()
                .single()
                .note.entry
        applied(RestoreFolder("$category/52.02 Wasser", entry))
        assertEquals(
            listOf("52.01 Stadtwerke Musterstadt Strom", "52.02 Wasser", "52.03 Gas", "52.04 Fernwärme"),
            idFolders(),
        )
    }

    @Test
    fun `refused while a waiting plan touches the category, and when there is nothing to close`() {
        assertContains(
            assertFailsWith<PlanRejected> { close() }.reasons.single(),
            "has no gaps to close",
        )
        applied(CreateFolder("$category/52.04 Wasser"))
        val waiting = service.propose(listOf(Trash(docsIn(strom).first().meta.id!!)), "user")
        assertContains(
            assertFailsWith<PlanRejected> { close() }.reasons.single(),
            "a waiting plan touches 52 Energie & Wasser (${waiting.id.takeLast(6)})",
        )
        service.reject(waiting.id)
        close()
        assertContains(
            assertFailsWith<PlanRejected> {
                CloseGaps.propose(vault, service.snapshot!!, "50-59 Zuhause", emptyList())
            }.reasons.single(),
            "only a category",
        )
    }

    @Test
    fun `renumbering keeps the category and the name, and takes only a free number`() {
        applied(CreateFolder("$category/52.04 Wasser"))

        fun refused(op: RenameFolder) =
            assertFailsWith<PlanRejected> { service.propose(listOf(op), "user") }.reasons.single()
        assertContains(
            refused(RenameFolder("$category/52.04 Wasser", "52.01 Wasser", renumber = true)),
            "52.01 is taken",
        )
        assertContains(
            refused(RenameFolder("$category/52.04 Wasser", "52.02 Abwasser", renumber = true)),
            "changes the name after the number",
        )
        assertContains(
            refused(RenameFolder("$category/52.04 Wasser", "53.02 Wasser", renumber = true)),
            "is not an ID of 52 Energie & Wasser",
        )
        assertContains(
            refused(RenameFolder(category, "53 Energie & Wasser", renumber = true)),
            "only an ID folder",
        )
        // Without renumber, a rename still keeps the number.
        assertContains(refused(RenameFolder("$category/52.04 Wasser", "52.02 Wasser")), "keeps its number")
        assertEquals("id", Location.of("$category/52.04 Wasser").level)
    }
}
