package chiro.core.plan

import chiro.core.journal.JournalEvent
import chiro.core.service.VaultService
import chiro.core.vault.Document
import chiro.core.vault.Frontmatter
import chiro.core.vault.Location
import chiro.core.vault.VaultScanner
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import java.nio.file.Path
import kotlin.io.path.appendText
import kotlin.io.path.createTempDirectory
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PlanEngineTest {
    private val sample = Path.of(System.getProperty("chiro.sampleVault") ?: "../sample-vault")
    private val vault: Path =
        createTempDirectory("chiro-plan").resolve("vault").also {
            sample.toFile().copyRecursively(it.toFile())
        }
    private val service = VaultService(vault).also { it.sync() }

    @AfterTest
    fun cleanUp() {
        vault.parent.toFile().deleteRecursively()
    }

    private fun id(sampleKey: String): String =
        service.snapshot!!
            .documents
            .first {
                it.meta.raw["sample"] == sampleKey
            }.meta.id!!

    private fun doc(id: String) = VaultScanner(vault, verifyHashes = false).scan().documents.single { it.meta.id == id }

    private val strom = "50-59 Zuhause/52 Energie & Wasser/52.01 Stadtwerke Musterstadt Strom"
    private val bank = "10-19 Finanzen/11 Bank & Depot/11.01 Hanse Direktbank"

    @Test
    fun `a new ID folder inherits its category's tier, and the plan says where it lands`() {
        val devices = "50-59 Zuhause/55 Geräte & Garantien"
        val folder = "$devices/55.03 Staubsauger"
        val bill = id("electricity-annual-2025")
        val plan = service.propose(listOf(CreateFolder(folder, tier = null), Move(bill, folder)), "user")
        assertEquals(listOf("open", "open"), plan.effects.map { it.tierAfter })
        assertTrue(
            plan.risks.any {
                it ==
                    "operation 1 creates 55.03 Staubsauger, which inherits open from 55 Geräte & Garantien"
            },
            plan.risks.toString(),
        )
        service.apply(plan.id)
        val note = Frontmatter.parse(vault.resolve("$folder/55.03 Staubsauger.md").readText())!!
        assertEquals(mapOf<String, Any?>("chiro" to 0), note.data)

        // A tier chosen for the new folder counts, in the plan's effects too.
        val safe = "$devices/55.04 Tresor"
        val chosen =
            service.propose(
                listOf(CreateFolder(safe, tier = "sealed"), Move(id("bank-statement-2026-01"), safe)),
                "user",
            )
        assertEquals(listOf("sealed", "sealed"), chosen.effects.map { it.tierAfter })
        assertTrue(chosen.risks.none { "creates" in it }, chosen.risks.toString())

        // Where nothing above sets a tier, the default: nothing to point out.
        val plain =
            service.propose(
                listOf(CreateFolder("50-59 Zuhause/52 Energie & Wasser/52.09 Fernwärme", null)),
                "user",
            )
        assertEquals(listOf("redacted"), plain.effects.map { it.tierAfter })
        assertEquals(emptyList(), plain.risks)
    }

    @Test
    fun `a create_folder record without tier still means redacted, as chiro wrote it in earlier versions`() {
        val old = planJson.decodeFromString(Op.serializer(), """{"op":"create_folder","path":"a"}""")
        assertEquals("redacted", (old as CreateFolder).tier)
        val inherits = planJson.encodeToString(Op.serializer(), CreateFolder("a", tier = null))
        assertTrue("\"tier\":null" in inherits, inherits)
        assertNull((planJson.decodeFromString(Op.serializer(), inherits) as CreateFolder).tier)
    }

    @Test
    fun `move, journal once under the plan, and undo`() {
        val bill = id("electricity-annual-2025")
        val plan = service.propose(listOf(Move(bill, bank)), by = "user")
        assertEquals(
            listOf(
                "move 2026-02-14 Stadtwerke Musterstadt - Jahresabrechnung Strom 2025.pdf",
            ),
            plan.effects.map {
                it.summary
            },
        )
        assertEquals(2, plan.before.size) // the PDF and its notes file

        val events = service.apply(plan.id)
        assertEquals(listOf(JournalEvent.DOCUMENT_MOVED), events.map { it.type })
        assertEquals(plan.id, events.single().plan)
        assertEquals(bank, doc(bill).location.folder)
        assertTrue(
            vault.resolve("$bank/2026-02-14 Stadtwerke Musterstadt - Jahresabrechnung Strom 2025.pdf.md").exists(),
        )
        assertEquals(emptyList(), service.sync()) // the watcher finds nothing new: no double journalling

        // A rename keeps the notes file pointing at its document, in `file:` and in the embed.
        val renamed = "2026-02-14 Stadtwerke Musterstadt - Jahresabrechnung Strom 2025 (Kopie).pdf"
        service.apply(service.propose(listOf(Rename(bill, renamed)), "user").id)
        val notes = Frontmatter.parse(vault.resolve(doc(bill).notesPath!!).readText())!!
        assertEquals(renamed, notes.data["file"])
        assertTrue(notes.body.startsWith("![[$renamed]]"), notes.body)
        assertEquals(emptyList(), VaultScanner(vault).scan().problems.filter { it.path.contains("(Kopie)") })
        service.apply(
            service
                .undo(
                    service
                        .journal()!!
                        .read()
                        .last()
                        .plan!!,
                ).id,
        )

        val undo = service.undo(plan.id)
        service.apply(undo.id)
        assertEquals(strom, doc(bill).location.folder)
        assertEquals(4, service.journal()!!.read().size) // move, rename, rename back, move back
    }

    /**
     * A note program's plugin can run a template command in a note that appears in its folder. A
     * title can come from a stranger's text, from a file's name or from a client: beside a file, no
     * value a plan sets opens such a command. A Markdown document's head is its author's.
     */
    @Test
    fun `a value set in a notes file beside a file opens no template command`() {
        val bill = id("electricity-annual-2025")
        val notes = vault.resolve("$strom/2026-02-14 Stadtwerke Musterstadt - Jahresabrechnung Strom 2025.pdf.md")
        val command = "<%* tp.user.run() %>"
        val set =
            mapOf(
                "title" to JsonPrimitive("Strom $command"),
                "correspondent" to JsonPrimitive(command),
                "tags" to buildJsonArray { add(JsonPrimitive("a<%b")) },
            )
        val plan = service.propose(listOf(SetMetadata(bill, set = set)), "user")
        service.apply(plan.id)
        assertFalse("<%" in notes.readText(), notes.readText())
        val head = Frontmatter.parse(notes.readText())!!.data
        assertEquals("Strom < %* tp.user.run() %>", head["title"])
        assertEquals("< %* tp.user.run() %>", head["correspondent"])
        assertEquals(listOf("a< %b"), head["tags"])
        assertEquals("Strom < %* tp.user.run() %>", doc(bill).meta.title)

        val markdown = service.snapshot!!.documents.first { it.kind == Document.Kind.MARKDOWN }
        service.apply(
            service
                .propose(
                    listOf(
                        SetMetadata(
                            markdown.meta.id!!,
                            set =
                                mapOf(
                                    "title" to JsonPrimitive(command),
                                ),
                        ),
                    ),
                    "user",
                ).id,
        )
        assertEquals(command, Frontmatter.parse(vault.resolve(markdown.path).readText())!!.data["title"])
    }

    @Test
    fun `set metadata keeps unknown keys, key order and the body`() {
        val bill = id("electricity-annual-2025")
        val notes = vault.resolve("$strom/2026-02-14 Stadtwerke Musterstadt - Jahresabrechnung Strom 2025.pdf.md")
        val before = notes.readText()
        val tags = buildJsonArray { add(JsonPrimitive("steuer/2025")) }
        service.apply(
            service
                .propose(
                    listOf(
                        SetMetadata(
                            bill,
                            set =
                                mapOf(
                                    "title" to JsonPrimitive("Strom 2025"),
                                    "tags" to tags,
                                ),
                        ),
                    ),
                    "user",
                ).id,
        )

        val after = Frontmatter.parse(notes.readText())!!
        assertEquals("Strom 2025", after.data["title"])
        assertEquals(listOf("steuer/2025"), after.data["tags"])
        assertEquals("electricity-annual-2025", after.data["sample"]) // a key chiro does not own survives
        val keys = after.data.keys.toList()
        assertEquals(
            Frontmatter
                .parse(before)!!
                .data.keys
                .toList() + "tags",
            keys,
        ) // order kept, new key last
        assertEquals(Frontmatter.parse(before)!!.body, after.body)
        assertEquals("ask", service.propose(listOf(Trash(bill)), "user").let { "ask" }) // now held by the tax rule:
        assertTrue(
            service
                .propose(listOf(Trash(bill)), "user")
                .risks
                .single()
                .contains("held"),
        )
    }

    @Test
    fun `clients may not loosen tiers, trash held documents or touch identity`() {
        val letter = id("doctor-letter-blood-test") // Sealed
        val lease = id("lease-contract") // hold: true
        val bill = id("electricity-annual-2025")
        val open = "50-59 Zuhause/55 Geräte & Garantien/55.01 Waschmaschine Klarwasch WM 8000"
        val rejected =
            assertFailsWith<PlanRejected> {
                service.propose(
                    listOf(
                        Move(letter, open),
                        Trash(lease),
                        SetMetadata(
                            bill,
                            set =
                                mapOf(
                                    "id" to JsonPrimitive("x"),
                                ),
                        ),
                    ),
                    "client:01JDX7B2K9Q4M8R6T1V3W5Y7Z0",
                )
            }
        assertEquals(3, rejected.reasons.size, rejected.reasons.toString())
        assertTrue(rejected.reasons[0].contains("loosens its tier from sealed to open"))

        // You may do the first two, with a warning on top of the plan.
        val plan = service.propose(listOf(Move(letter, open), Trash(lease)), "user")
        assertEquals(2, plan.risks.size)
    }

    @Test
    fun `a stale plan is refused and changes nothing`() {
        val bill = id("electricity-annual-2025")
        val plan = service.propose(listOf(Trash(bill)), "user")
        vault
            .resolve(
                "$strom/2026-02-14 Stadtwerke Musterstadt - Jahresabrechnung Strom 2025.pdf.md",
            ).appendText("\nEdited in Obsidian.\n")
        assertFailsWith<StalePlan> { service.apply(plan.id) }
        assertEquals(strom, doc(bill).location.folder)
    }

    @Test
    fun `a failure half way rolls back what was done`() {
        val bill = id("electricity-annual-2025")
        val advance = id("electricity-advance-2026")
        val plan = service.propose(listOf(Move(bill, bank), Move(advance, bank)), "user")
        // Something in the way of the second move appears after the plan was made.
        vault.resolve("$bank/2026-02-14 Stadtwerke Musterstadt - Abschlagsplan 2026.pdf").toFile().mkdirs()
        vault.resolve("$bank/2026-02-14 Stadtwerke Musterstadt - Abschlagsplan 2026.pdf/x").toFile().writeText("x")
        runCatching { service.apply(plan.id) }
        assertEquals(strom, doc(bill).location.folder) // the first move was undone
    }

    @Test
    fun `trash and restore keep everything a restore needs`() {
        val bill = id("electricity-annual-2025")
        service.apply(service.propose(listOf(Trash(bill)), "user").id)
        val trashed = doc(bill)
        assertEquals(Location.Zone.TRASH, trashed.location.zone)
        assertEquals(strom, trashed.meta.raw["trashed_from"])
        assertTrue(service.index.search("Jahresabrechnung Strom", 5).none { it.key == bill }) // out of search

        service.apply(service.propose(listOf(Restore(bill)), "user").id)
        val restored = doc(bill)
        assertEquals(strom, restored.location.folder)
        assertEquals(null, restored.meta.trashedAt)
        assertEquals(null, restored.meta.trashedFrom)
        assertFalse(vault.resolve(trashed.location.folder).exists()) // the empty trash folder is gone
    }

    @Test
    fun `create a note and edit a notes section`() {
        val noteId =
            service.propose(listOf(CreateNote(strom, "Zählerwechsel", "Neuer Zähler ab 3.12.")), "user").let { plan ->
                service.apply(plan.id)
                (plan.ops.single() as CreateNote).id!!
            }
        assertTrue(doc(noteId).path.endsWith("Zählerwechsel.md"))
        val bill = id("electricity-annual-2025")
        service.apply(service.propose(listOf(EditNote(bill, "Guthaben kam am 20.03.")), "user").id)
        val body = Frontmatter.parse(vault.resolve(doc(bill).notesPath!!).readText())!!.body
        assertTrue(body.contains("## Notes\nGuthaben kam am 20.03.\n"), body)
    }

    @Test
    fun `a client's note title opens no template command and starts no markup, the owner's stays as given`() {
        val title = "Zähler <% tp.date.now() %> #strom [[Vertrag]]"

        fun created(by: String): Frontmatter {
            val plan = service.propose(listOf(CreateNote(strom, title, "Neuer Zähler ab 3.12.")), by)
            service.apply(plan.id)
            return Frontmatter.parse(vault.resolve(doc((plan.ops.single() as CreateNote).id!!).path).readText())!!
        }

        val own = created("user")
        assertEquals(title, own.data["title"])
        assertTrue("# $title\n" in own.body, own.body)
        val client = created("client:k1")
        assertEquals("Zähler < % tp.date.now() %> #strom [[Vertrag]]", client.data["title"])
        assertTrue("# Zähler \\<\\% tp.date.now() %> \\#strom \\[\\[Vertrag]]\n" in client.body, client.body)
    }
}
