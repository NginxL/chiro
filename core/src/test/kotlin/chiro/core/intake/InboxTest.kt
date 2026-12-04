package chiro.core.intake

import chiro.core.journal.JournalEvent
import chiro.core.plan.CreateFolder
import chiro.core.plan.PlanRejected
import chiro.core.service.VaultService
import chiro.core.text.TestPdfs
import chiro.core.vault.Frontmatter
import chiro.core.vault.Location
import chiro.core.vault.Problem
import chiro.core.vault.VaultScanner
import kotlinx.serialization.json.JsonPrimitive
import java.nio.file.Path
import java.time.LocalDate
import kotlin.io.path.createTempDirectory
import kotlin.io.path.deleteExisting
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class InboxTest {
    private val sample = Path.of(System.getProperty("chiro.sampleVault") ?: "../sample-vault")
    private val vault: Path =
        createTempDirectory("chiro-inbox").resolve("vault").also {
            sample.toFile().copyRecursively(it.toFile())
        }
    private val inbox = "00-09 System/02 Eingang"
    private val letter = "Zahlungserinnerung_2026-11.pdf"

    @AfterTest
    fun cleanUp() {
        vault.parent.toFile().deleteRecursively()
    }

    /** Intake checks what arrives; hidden text stays out of the suggestion, and the notes file is flagged. */
    @Test
    fun `intake flags a letter with hidden text, and only that one`() {
        val plain =
            TestPdfs.letter(
                vault.resolve("$inbox/Brief_Stadtwerke.pdf"),
                listOf("Stadtwerke Musterstadt", "Abschlag"),
            )
        val hidden =
            TestPdfs.letter(
                vault.resolve("$inbox/Brief_Unbekannt.pdf"),
                listOf("Rechnung Nr. 4711", "Bitte zahlen Sie bis zum 30.12.2026."),
                TestPdfs.INJECTION,
            )
        val service = VaultService(vault).also { it.sync() }
        Inbox(service).intake()
        val flagged = Frontmatter.parse(vault.resolve("$hidden.md").readText())!!.data
        assertEquals(listOf("injection_suspect", "hidden_text"), flagged["flags"])
        assertFalse("flags" in Frontmatter.parse(vault.resolve("$plain.md").readText())!!.data)
    }

    @Test
    fun `a new file in the inbox gets a notes file with a suggestion, then is filed and undone`() {
        // The letter arrives without a notes file, as a scanner or upload would leave it.
        vault.resolve("$inbox/$letter.md").deleteExisting()
        val service = VaultService(vault).also { it.sync() }
        val box = Inbox(service)

        val adopted = box.intake()
        assertEquals(listOf(JournalEvent.DOCUMENT_ADDED), adopted.map { it.type })
        val notes = Frontmatter.parse(vault.resolve("$inbox/$letter.md").readText())!!
        assertEquals("inbox", notes.data["status"])
        // Read from the letterhead, legal form dropped.
        assertEquals("Inkasso Nordwest", notes.data["suggested_correspondent"])
        assertEquals("2026-11-25", notes.data["suggested_date"])
        assertEquals(true, notes.data["suggested_new_folder"])
        assertTrue(notes.body.startsWith("![[$letter]]"))
        assertEquals(emptyList(), box.intake()) // nothing new the second time

        // You accept the suggestion but put it in its own ID under Kredite & Schulden.
        val id = notes.data["id"] as String
        val folder = "10-19 Finanzen/13 Kredite & Schulden/13.01 Inkasso Nordwest"
        val filing =
            Filing(
                folder,
                "Zahlungserinnerung",
                LocalDate.of(2026, 11, 25),
                "Inkasso Nordwest",
                "letter",
                createFolder = true,
            )
        val plan = box.file(id, filing)
        assertEquals(
            listOf("create_folder", "move", "rename", "set_metadata"),
            plan.ops.map {
                it::class.simpleName!!.let(::snake)
            },
        )
        service.apply(plan.id)

        val filed = VaultScanner(vault).scan()
        val document = filed.document(id)!!
        assertEquals("$folder/2026-11-25 Inkasso Nordwest - Zahlungserinnerung.pdf", document.path)
        assertEquals(Location.Zone.VAULT, document.location.zone)
        assertEquals(null, document.meta.status)
        assertEquals(emptyMap(), document.meta.suggestion)
        // The new ID sets no tier: it inherits, here the default, as 13 Kredite & Schulden sets none.
        assertEquals(null, filed.folderNotes[folder]?.tier)
        assertEquals(null, (plan.ops.first() as CreateFolder).tier)
        assertEquals(
            emptyList(),
            filed.problems.filter {
                it.path.startsWith(folder) &&
                    it.code != Problem.Code.DUPLICATE_CONTENT
            },
        )

        // Undo puts everything back, including removing the folder it created.
        service.apply(service.undo(plan.id).id)
        assertTrue(vault.resolve("$inbox/$letter").exists())
        assertFalse(vault.resolve(folder).exists())
        assertEquals("inbox", Frontmatter.parse(vault.resolve("$inbox/$letter.md").readText())!!.data["status"])
    }

    /** A date chiro did not read from the document is the day it came in, `date_source: received`. */
    @Test
    fun `filing keeps where the date came from`() {
        TestPdfs.letter(vault.resolve("$inbox/Notiz_Hausverwaltung.pdf"), listOf("Bitte Keller räumen"))
        val service = VaultService(vault).also { it.sync() }
        val box = Inbox(service)
        box.intake()
        val folder = "50-59 Zuhause/51 Wohnung/51.01 Kastanienallee 23"

        fun file(name: String): Map<String, Any?> {
            val document = service.snapshot!!.documents.single { it.path == "$inbox/$name" }
            service.apply(box.file(document.meta.id!!, box.suggestedFiling(document, folder)!!).id)
            val notes = service.snapshot!!.document(document.meta.id!!)!!.notesPath!!
            return Frontmatter.parse(vault.resolve(notes).readText())!!.data
        }
        assertEquals("received", file("Notiz_Hausverwaltung.pdf")["date_source"])
        // The reminder's own date, as chiro read it from the letter.
        val dated = file(letter)
        assertEquals("2026-11-25", dated["date"])
        assertEquals("document", dated["date_source"])
    }

    private fun snake(name: String) = name.replace(Regex("([a-z])([A-Z])"), "$1_$2").lowercase()

    @Test
    fun `accept files every suggestion with a folder in one plan, and leaves the rest`() {
        val inkasso = "10-19 Finanzen/13 Kredite & Schulden/13.01 Inkasso Nordwest"
        // One document without a suggested folder, and two suggested for the same new ID.
        val photo = vault.resolve("$inbox/IMG_4711.jpg.md")
        photo.writeText(
            photo
                .readText()
                .lines()
                .filterNot { it.startsWith("suggested_path:") }
                .joinToString("\n"),
        )
        val bill = vault.resolve("$inbox/Rechnung_8817.pdf.md")
        bill.writeText(
            bill
                .readText()
                .lines()
                .joinToString("\n") { if (it.startsWith("suggested_path:")) "suggested_path: \"$inkasso\"" else it },
        )
        val service = VaultService(vault).also { it.sync() }

        val plan = Inbox(service).acceptAll()!!
        assertEquals(1, plan.ops.count { it is CreateFolder && it.path == inkasso }, "the new ID is created once")
        service.apply(plan.id)

        val filed = VaultScanner(vault).scan()
        assertEquals(
            listOf("IMG_4711.jpg"),
            filed.documents.filter { it.location.zone == Location.Zone.INBOX }.map { it.fileName },
        )
        assertEquals(2, filed.documents.count { it.location.folder == inkasso })
        assertTrue(
            filed.documents.any {
                it.location.folder == "80-89 Freizeit/83 Hobbys & Vereine/83.02 Fahrrad" &&
                    "Rechnung Inspektion" in it.fileName
            },
        )
        assertTrue(filed.documents.filter { it.location.folder == inkasso }.all { it.meta.status == null })
        assertEquals(null, Inbox(service).acceptAll(), "nothing left with a suggested folder")
    }

    /** Two new IDs suggested apart (at intake, and after OCR) can both name 12.04: accepting both numbers them apart. */
    @Test
    fun `accept gives two new IDs that share a number their own numbers`() {
        val category = "10-19 Finanzen/12 Rechnungen & Belege"
        val bikes = "$category/12.04 Radladen Kette"
        val parcel = "$category/12.04 Paketdienst Express"
        val renumbered = "$category/12.05 Paketdienst Express"

        fun suggest(
            notes: String,
            folder: String,
        ) {
            val file = vault.resolve("$inbox/$notes")
            file.writeText(
                file
                    .readText()
                    .lines()
                    .joinToString("\n") { if (it.startsWith("suggested_path:")) "suggested_path: \"$folder\"" else it },
            )
        }
        // The plan files by path: the scan first, then the bill (the sample's 12.04 Paketdienst Express).
        // The scan suggests 83.02; here it suggests a new 12.04 of its own, as OCR may.
        suggest("2026.11.20-091512-Scan_rechnung.pdf.md", bikes)
        // A document after the bill, for the same new folder, goes where the bill goes.
        suggest("Zahlungserinnerung_2026-11.pdf.md", parcel)
        val service = VaultService(vault).also { it.sync() }

        val plan = Inbox(service).acceptAll()!!
        val made = plan.ops.filterIsInstance<CreateFolder>().map { it.path }
        assertEquals(
            listOf(bikes, renumbered),
            made.filter { it.startsWith("$category/") },
            "12.04 once, then 12.05 once",
        )
        service.apply(plan.id)

        val filed = VaultScanner(vault).scan()
        assertEquals(1, filed.documents.count { it.location.folder == bikes })
        assertEquals(2, filed.documents.count { it.location.folder == renumbered })
        assertFalse(vault.resolve(parcel).exists())
    }

    @Test
    fun `a refused accept names the documents, not the operations`() {
        // An ID folder that cannot be made: "#" is no character a folder name may have.
        val bill = vault.resolve("$inbox/Rechnung_8817.pdf.md")
        bill.writeText(
            bill
                .readText()
                .lines()
                .joinToString("\n") {
                    if (it.startsWith(
                            "suggested_path:",
                        )
                    ) {
                        "suggested_path: \"10-19 Finanzen/12 Rechnungen & Belege/12.04 Zoll#Amt\""
                    } else {
                        it
                    }
                },
        )
        val service = VaultService(vault).also { it.sync() }
        val refused = assertFailsWith<PlanRejected> { Inbox(service).acceptAll() }
        assertTrue(refused.reasons.isNotEmpty())
        assertTrue(refused.reasons.none { it.startsWith("operation ") }, refused.reasons.toString())
        assertTrue(refused.reasons.any { it.startsWith("Rechnung_8817.pdf: ") }, refused.reasons.toString())
    }

    /**
     * A suggestion is made of the document's own words: a letterhead, a classifier's answer to its
     * text. In the head of the notes file none of them opens a template command.
     */
    @Test
    fun `a suggestion's values open no template command in the head`() {
        val said = SuggestedFields(type = "<%a", title = "<%b", correspondent = "<%c", tags = listOf("<%d"))
        val head =
            Inbox.toMetadata(
                FilingSuggestion(
                    folder = "10-19 Finanzen/12 Rechnungen/12.09 <%e",
                    newFolder = true,
                    title = "<%* tp.user.run() %> Rechnung",
                    date = null,
                    correspondent = "<%f",
                    type = "<%g",
                    tags = listOf("bank", "<%h"),
                    confidence = 0.5,
                    classifier = said,
                    rules = said,
                ),
            )
        assertFalse(head.values.any { "<%" in it.toString() }, head.toString())
        assertEquals(JsonPrimitive("< %* tp.user.run() %> Rechnung"), head["suggested_title"])
        assertEquals(JsonPrimitive("< %c"), head["suggested_classifier_correspondent"])
        assertEquals(JsonPrimitive(true), head["suggested_new_folder"])
        assertEquals("[\"bank\",\"< %h\"]", head["suggested_tags"].toString())
    }

    /** What a filing sets comes from the suggestion, and so from the document's text, or from a client. */
    @Test
    fun `filing writes no template command into the notes file, and a captured file's name holds none`() {
        vault.resolve("$inbox/$letter.md").deleteExisting()
        val service = VaultService(vault).also { it.sync() }
        val box = Inbox(service)
        box.intake()
        val id = Frontmatter.parse(vault.resolve("$inbox/$letter.md").readText())!!.data["id"] as String
        val folder = "10-19 Finanzen/13 Kredite & Schulden/13.01 Inkasso Nordwest"
        val filing =
            Filing(
                folder,
                "<%* tp.user.run() %> Mahnung",
                LocalDate.of(2026, 11, 25),
                "Inkasso <% x %>",
                "letter",
                tags = listOf("<%y"),
                createFolder = true,
            )
        service.apply(box.file(id, filing).id)
        val filed = service.snapshot!!.documents.single { it.meta.id == id }
        val notes = vault.resolve(filed.notesPath!!).readText()
        assertFalse("<%" in notes, notes)
        assertEquals("< %* tp.user.run() %> Mahnung", filed.meta.title)

        assertEquals("< %* tp.user.run() %>.pdf", Capture.name("<%* tp.user.run() %>.pdf"))
        assertEquals("Rechnung 12 < 13 %.pdf", Capture.name("Rechnung 12 < 13 %.pdf"))
    }
}
