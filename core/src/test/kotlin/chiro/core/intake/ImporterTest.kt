package chiro.core.intake

import chiro.core.init.StarterScheme
import chiro.core.init.VaultInitializer
import chiro.core.ocr.OcrCheck
import chiro.core.plan.ImportFile
import chiro.core.plan.PlanRejected
import chiro.core.service.VaultService
import chiro.core.text.TestPdfs
import chiro.core.vault.Document
import chiro.core.vault.FileNames
import chiro.core.vault.Location
import chiro.core.vault.VaultScanner
import kotlinx.serialization.json.JsonPrimitive
import org.junit.jupiter.api.Assumptions.assumeFalse
import java.nio.file.Path
import java.text.Normalizer
import java.time.LocalDate
import kotlin.io.path.copyTo
import kotlin.io.path.createDirectories
import kotlin.io.path.createTempDirectory
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ImporterTest {
    private val sample = Path.of(System.getProperty("chiro.sampleVault") ?: "../sample-vault")
    private val temp: Path = createTempDirectory("chiro-import")
    private val vault: Path = temp.resolve("vault").also { sample.toFile().copyRecursively(it.toFile()) }
    private val old: Path = temp.resolve("old")

    @AfterTest
    fun cleanUp() {
        temp.toFile().deleteRecursively()
    }

    private fun put(
        relative: String,
        from: String? = null,
        text: String = "x",
    ) {
        val target = old.resolve(relative).also { it.parent.createDirectories() }
        if (from != null) sample.resolve(from).copyTo(target) else target.writeText(text)
    }

    @Test
    fun `names from old file names`() {
        assertEquals(
            FromName(LocalDate.of(2023, 2, 14), "Wertpapierabrechnung-XX0123456789"),
            FromName.parse("2023-02-14-Wertpapierabrechnung-XX0123456789"),
        )
        assertEquals(
            FromName(LocalDate.of(2025, 9, 17), "rechnung drucker"),
            FromName.parse("2025.09.17-143205-Scan_rechnung drucker"),
        )
        assertEquals(
            FromName(LocalDate.of(2023, 11, 21), "rechnung-drucker"),
            FromName.parse("21.11.2023-10-42-18-Scan_rechnung-drucker"),
        )
        assertEquals(FromName(LocalDate.of(2023, 7, 4), "AB Mietvertrag"), FromName.parse("20230704 AB Mietvertrag"))
        assertEquals(FromName(null, "shop rechnung"), FromName.parse("shop_rechnung"))
    }

    @Test
    fun `a title that starts with its sender loses it, as the new name puts the sender in front`() {
        val canonical = FromName.parse("2026-03-12 Wolkenhain Optik - Rechnung Lesebrille")
        assertEquals("Rechnung Lesebrille", canonical.titleWithout("Wolkenhain Optik"))
        assertEquals("Rechnung Lesebrille", canonical.titleWithout("wolkenhain optik"))
        assertEquals("Wolkenhain Optik - Rechnung Lesebrille", canonical.titleWithout("Kranhaus Bau"))
        assertEquals("Wolkenhain Optik - Rechnung Lesebrille", canonical.titleWithout(null))
        // A name with a character file names cannot hold was written with a hyphen.
        assertEquals(
            "Buchung Juni",
            FromName.parse("2026-06-01 Nord-Süd Reisen - Buchung Juni").titleWithout("Nord/Süd Reisen"),
        )
        // Only the sender followed by " - ": a longer word or the sender alone stays.
        assertEquals(
            "Wolkenhain Optiker - Brille",
            FromName.parse("2026-03-12 Wolkenhain Optiker - Brille").titleWithout("Wolkenhain Optik"),
        )
        assertEquals(
            "Wolkenhain Optik",
            FromName.parse("2026-03-12 Wolkenhain Optik - ").titleWithout("Wolkenhain Optik"),
        )
    }

    /** Files named `YYYY-MM-DD Sender - Title` came out as `… Sender - Sender - Title`. */
    @Test
    fun `an import does not put the sender twice into a name that is canonical already`() {
        val lines = listOf("Wolkenhain Optik", "Am Brunnen 7", "Rechnung Lesebrille", "Betrag 189,00 EUR")
        TestPdfs.letter(old.resolve("Belege/2026-03-12 Wolkenhain Optik - Rechnung Lesebrille.pdf"), lines)
        TestPdfs.letter(old.resolve("Belege/2026-04-02 Rechnung Ersatzglas.pdf"), lines)
        val preview = Importer(VaultService(vault).also { it.sync() }, old).preview()
        val items = preview.items.associateBy { it.relative.substringAfterLast('/') }
        val canonical = items.getValue("2026-03-12 Wolkenhain Optik - Rechnung Lesebrille.pdf")
        assertEquals("2026-03-12 Wolkenhain Optik - Rechnung Lesebrille.pdf", canonical.name)
        assertEquals("\"Rechnung Lesebrille\"", canonical.set["title"].toString())
        assertEquals(
            "2026-04-02 Wolkenhain Optik - Rechnung Ersatzglas.pdf",
            items.getValue("2026-04-02 Rechnung Ersatzglas.pdf").name,
        )
    }

    @Test
    fun `imports a messy folder by number, mapping and inbox, and leaves it untouched`() {
        val bank = "10-19 Finanzen/11 Bank & Depot/11.01 Hanse Direktbank"
        val strom = "50-59 Zuhause/52 Energie & Wasser/52.01 Stadtwerke Musterstadt Strom"
        put(
            "10 Finanzen/11 Bank/11.01 Hanse/2026-04-30-Kontoauszug-April.pdf",
            "$bank/2026-01-31 Hanse Direktbank - Kontoauszug Januar 2026.pdf",
        )
        put(
            "50 Zuhause/Strom/stromrechnung_2025.pdf",
            "$strom/2026-02-14 Stadtwerke Musterstadt - Jahresabrechnung Strom 2025.pdf",
        )
        put(
            "Unsortiert/scan0042.pdf",
            "50-59 Zuhause/53 Internet & Telefon/53.01 Weitblick Telekom/2023-09-20 Weitblick Telekom - Auftragsbestätigung Glasfaser 500.pdf",
        )
        put("70 Bildung/75 Lesestoff/roman.epub")
        put("Bewerbung.md", text = "# notes")
        put(
            "10 Finanzen/11 Bank/11.01 Hanse/Kontonotizen.md",
            text =
                "---\ntags: [bank]\nsource: web\n---\n# Konto bei Hanse\n\n" +
                    "PIN-Brief kam getrennt, siehe [[Kontoauszug April]].\n",
        )
        put("Unbenannt.md", text = "\n")
        put("Board.canvas", text = "{}")
        put("80 Digital/83 Projekte/tool.exe")
        val before =
            old
                .toFile()
                .walk()
                .filter { it.isFile }
                .associate { it.path to it.readBytes().contentHashCode() }

        val service = VaultService(vault).also { it.sync() }
        val mapping =
            ImportMapping(
                map = mapOf("50 Zuhause/Strom" to "50-59 Zuhause/52 Energie & Wasser/52.02 Strom alt"),
                skip = listOf("70 Bildung/75 Lesestoff"),
            )
        val importer = Importer(service, old, mapping)
        val preview = importer.preview()
        assertEquals(
            mapOf(
                "70 Bildung/75 Lesestoff/roman.epub" to "left out by the mapping",
                "80 Digital/83 Projekte/tool.exe" to "code or an app file, not a document",
                "Board.canvas" to "an Obsidian canvas, not a document",
                "Unbenannt.md" to "an empty note",
            ),
            preview.skipped,
        )
        val byFile = preview.items.associateBy { it.relative.substringAfterLast('/') }
        assertEquals(bank, byFile.getValue("2026-04-30-Kontoauszug-April.pdf").folder) // same ID number
        assertEquals(
            "2026-04-30 Hanse Direktbank - Kontoauszug-April.pdf",
            byFile.getValue("2026-04-30-Kontoauszug-April.pdf").name,
        )
        assertTrue(byFile.getValue("stromrechnung_2025.pdf").newFolder) // mapped to an ID that does not exist yet
        assertTrue(byFile.getValue("scan0042.pdf").toInbox)
        assertTrue(byFile.getValue("Bewerbung.md").toInbox)

        // A note keeps its own keys, except those chiro keeps; its heading is its title.
        val note = byFile.getValue("Kontonotizen.md")
        assertEquals(bank, note.folder)
        assertTrue(note.name.endsWith("Konto bei Hanse.md"), note.name)
        assertEquals("[\"bank\"]", note.set["tags"].toString())
        assertTrue("source" !in note.set)
        assertEquals(2, note.warnings.size, note.warnings.toString()) // [[links]], and its own `source`

        val plans = importer.propose(preview)
        assertEquals(3, plans.size) // 11 Bank, 52 Energie, the inbox
        assertTrue(plans.flatMap { it.risks }.any { "[[links]]" in it })
        plans.forEach { service.apply(it.id) }

        val after = VaultScanner(vault).scan()
        val imported = after.documents.filter { "imported_from" in it.meta.raw } // the sample vault has older imports
        assertEquals(5, imported.size)
        assertEquals(2, imported.count { it.location.zone == Location.Zone.INBOX && it.meta.status == "inbox" })
        val markdown = imported.single { it.location.folder == bank && it.kind == Document.Kind.MARKDOWN }
        assertEquals(markdown.path, markdown.notesPath) // its frontmatter is in the note itself
        assertEquals("import", markdown.meta.raw["source"])
        assertEquals(listOf("bank"), markdown.meta.raw["tags"])
        assertContains(vault.resolve(markdown.path).readText(), "siehe [[Kontoauszug April]].")
        assertTrue(vault.toFile().walk().none { it.name.endsWith(".md.md") })
        assertEquals(
            emptyList(),
            after.problems.filter { p ->
                imported.any { p.path.startsWith(it.path) } &&
                    p.code.name != "DUPLICATE_CONTENT"
            },
        )
        assertEquals(
            before,
            old.toFile().walk().filter { it.isFile }.associate {
                it.path to
                    it.readBytes().contentHashCode()
            },
        ) // source untouched

        // Undo trashes the note like any imported document.
        val bankPlan = plans.single { plan -> plan.effects.any { it.to == bank } }
        service.apply(service.undo(bankPlan.id).id)
        val trashed = VaultScanner(vault).scan().documents.single { it.meta.id == markdown.meta.id }
        assertEquals(Location.Zone.TRASH, trashed.location.zone)
        assertContains(vault.resolve(trashed.path).readText(), "# Konto bei Hanse")
    }

    /**
     * The import case: a vault fresh from `init --from` holds no documents, only folders. Each
     * sample document whose folder the import knows by its ID number is held out in turn; the
     * suggester learns from the others as the import found them (their text and old file name,
     * no notes) and must put it back. Before the two-pass import learned from them, it got
     * 0 of 41 folders right and 14 categories.
     */
    @Test
    fun `import eval over the sample vault`() {
        sample.toFile().walk().filter { it.isFile }.forEach { f ->
            val relative = sample.relativize(f.toPath()).joinToString("/")
            if (relative.endsWith(".md") ||
                relative.startsWith("00-09 System") ||
                relative.startsWith(".")
            ) {
                return@forEach
            }
            put(relative, relative)
        }
        val fresh = temp.resolve("fresh")
        VaultInitializer(StarterScheme.bundled("de")).initFrom(fresh, old)
        val eval = Importer(VaultService(fresh).also { it.sync() }, old).evaluate()
        val n = eval.blind.files

        fun pct(a: Int) = "%2d/%-2d %3.0f%%".format(a, n, 100.0 * a / n)
        println("Import eval, ${eval.known} files with a known folder, $n with text, each held out:")
        for ((label, s) in listOf("category known" to eval.hinted, "text only" to eval.blind)) {
            println(
                "  $label: folder ${pct(s.folderRight)}, category ${pct(s.categoryRight)}, new ID ${pct(s.newFolder)}",
            )
        }
        eval.blind.misses.forEach { println("  miss: $it") }
        assertTrue(eval.blind.folderRight >= n * 0.75, "folder accuracy, text only, below 75 %")
        assertTrue(eval.hinted.folderRight >= n * 0.8, "folder accuracy, category known, below 80 %")
        assertTrue(eval.blind.categoryRight >= n * 0.85, "category accuracy, text only, below 85 %")
    }

    /** The sample's `92 Urkunden` says `ocr: off`; the inbox never does. */
    @Test
    fun `the import leaves scans below ocr off alone, but not those going to the inbox`() {
        val scan =
            "90-99 Persönlich/92 Urkunden/92.01 Geburtsurkunde/1990-08-20 Standesamt Musterstadt - Geburtsurkunde.pdf"
        put("90 Persönlich/92 Urkunden/92.01 Geburtsurkunde/urkunde.pdf", scan)
        put("Unsortiert/urkunde.pdf", scan)
        val read = mutableListOf<String>()
        val preview =
            Importer(VaultService(vault).also { it.sync() }, old, ocr = { file, _ ->
                read += old.relativize(file).joinToString("/")
                null
            }).preview()

        val filed = preview.items.single { !it.toInbox }
        assertEquals(OcrCheck.Need.PDF, filed.ocrNeed)
        assertEquals(1, filed.ocrPages)
        assertEquals("90-99 Persönlich/92 Urkunden", filed.ocrOff)
        assertNull(preview.items.single { it.toInbox }.ocrOff)
        assertEquals(listOf("Unsortiert/urkunde.pdf"), read)
    }

    @Test
    fun `files in a named folder without an ID go to one ID of that name`() {
        val strom = "50-59 Zuhause/52 Energie & Wasser/52.01 Stadtwerke Musterstadt Strom"
        val bill = "$strom/2026-02-14 Stadtwerke Musterstadt - Jahresabrechnung Strom 2025.pdf"
        put("50 Zuhause/52 Energie/Gaswerk Nord/rechnung.pdf", bill)
        put("50 Zuhause/52 Energie/Gaswerk Nord/2025/rechnung.pdf", bill)
        put("50 Zuhause/52 Energie/Gaswerk Nord/2026/rechnung.pdf", bill)
        val preview = Importer(VaultService(vault).also { it.sync() }, old).preview()
        val items = preview.items.filter { it.relative.contains("Gaswerk Nord") }
        assertEquals(3, items.size)
        assertTrue(items.all { it.toInbox })
        assertEquals(
            setOf("50-59 Zuhause/52 Energie & Wasser/52.02 Gaswerk Nord"),
            items.map { it.suggestion?.folder }.toSet(),
        )
        assertTrue(items.all { it.suggestion?.newFolder == true })
        // Three files with the same name in the inbox are numbered, not stuck.
        assertEquals(3, items.map { it.name }.toSet().size, items.map { it.name }.toString())
        assertEquals(1, preview.inbox.byCategory.size)
    }

    /**
     * A file's name is a stranger's words. The head chiro writes beside the file opens no template
     * command with them; a Markdown document's own head is its author's, and stays as it is.
     */
    @Test
    fun `a file's name opens no template command in the head of its notes file`() {
        assumeFalse(System.getProperty("os.name").startsWith("Windows"), "a file's name takes no < there")
        put(
            "2026-01-05 <% tp.user.run() %> Rechnung.pdf",
            "10-19 Finanzen/11 Bank & Depot/11.01 Hanse Direktbank/2026-01-31 Hanse Direktbank - Kontoauszug Januar 2026.pdf",
        )
        put("Vorlage.md", text = "---\ntitle: <% tp.file.title %>\n---\nMeine Vorlage.\n")
        val service = VaultService(vault).also { it.sync() }
        val importer = Importer(service, old)
        val (file, note) = importer.preview().items.partition { it.relative.endsWith(".pdf") }
        assertEquals(JsonPrimitive("< % tp.user.run() %> Rechnung"), file.single().set["title"])
        assertEquals(JsonPrimitive("2026-01-05 < % tp.user.run() %> Rechnung.pdf"), file.single().set["imported_from"])
        assertFalse(
            file
                .single()
                .set.values
                .any { "<%" in it.toString() },
            file.single().set.toString(),
        )
        assertEquals(JsonPrimitive("<% tp.file.title %>"), note.single().set["title"])

        importer.propose().forEach { service.apply(it.id) }
        val imported =
            service.snapshot!!.documents.single {
                it.meta.raw["imported_from"]
                    .toString()
                    .endsWith(".pdf")
            }
        assertFalse("<%" in vault.resolve(imported.notesPath!!).readText())
    }

    /**
     * A Markdown document an AI client sent is a stranger's words, head and all: no value opens a
     * template command, and a key that is not a plain word stays out. Its title is its first
     * heading as it reads, without Markdown's backslashes.
     */
    @Test
    fun `a client's Markdown document opens no template command in its head`() {
        put(
            "Notiz.md",
            text =
                "---\ntitle: <% tp.file.title %>\ntags: [haushalt]\n\"<% tp.x %>\": 1\n" +
                    "meta: {a: [{\"<% y %>\": 2}]}\n---\nText.\n",
        )
        put("Rechnung.md", text = "# Rechnung \\#12 \\[Entwurf] a\\\\b\n\nText.\n")
        val service = VaultService(vault).also { it.sync() }
        val items = Importer(service, old, origin = "client:01JDX4Q8M3K7R2B6YQ9T0C5W1E").preview().items
        val note = items.single { it.relative == "Notiz.md" }
        assertEquals(JsonPrimitive("< % tp.file.title %>"), note.set["title"])
        assertFalse(
            note.set.keys.any { "<%" in it } || note.set.values.any { "<%" in it.toString() },
            note.set.toString(),
        )
        assertContains(note.set["tags"].toString(), "haushalt")
        // A key that is no plain word stays out, also one inside another key's value.
        assertTrue(note.warnings.any { "2 of its keys are not plain words" in it }, note.warnings.toString())
        assertNull(note.set["meta"])
        assertEquals(
            JsonPrimitive("Rechnung #12 [Entwurf] a\\b"),
            items.single { it.relative == "Rechnung.md" }.set["title"],
        )
    }

    /** An imported PDF is checked like any arrival; the plan says why it is flagged. */
    @Test
    fun `an imported PDF with hidden text is flagged in its plan`() {
        TestPdfs.letter(
            old.resolve("10 Finanzen/11 Bank/11.01 Hanse/2026-05-31 Kontoauszug Mai.pdf"),
            listOf("Hanse Direktbank", "Kontoauszug Mai 2026"),
            TestPdfs.INJECTION,
        )
        val service = VaultService(vault).also { it.sync() }
        val importer = Importer(service, old)
        val item = importer.preview().items.single()
        assertEquals("[\"injection_suspect\",\"hidden_text\"]", item.set["flags"].toString())
        assertTrue(item.warnings.any { "hidden text" in it && "injection_suspect" in it }, item.warnings.toString())
        val plans = importer.propose()
        assertTrue(plans.single().risks.any { "hidden text" in it })
        service.apply(plans.single().id)
        val imported =
            service.snapshot!!.documents.single {
                it.meta.raw["imported_from"] != null &&
                    it.fileName.contains("Mai")
            }
        assertEquals(listOf("injection_suspect", "hidden_text"), imported.meta.flags)
    }

    /** A mail as it came is a file chiro does not read: its intake read it, and hands over the text, the subject and the day. */
    @Test
    fun `a file chiro cannot read comes in with the text, the title and the day its intake hands over`() {
        put(
            "Mail.eml",
            text = "From: rechnung@stadtwerke-musterstadt.example\r\nSubject: Ihr Abschlag\r\n\r\nGuten Tag\r\n",
        )
        put("Notiz.md", text = "# Eigene Notiz\n\nDer Text der Notiz.\n")
        val service = VaultService(vault).also { it.sync() }
        val text =
            "- **From:** rechnung@stadtwerke-musterstadt.example\n\n" +
                "Ihr Abschlag ändert sich zum 1. Januar.\n# Kein Abschnitt"
        val importer =
            Importer(
                service,
                old,
                by = "chiro",
                origin = "mail:post",
                given =
                    mapOf(
                        "Mail.eml" to
                            Importer.Given(
                                text = text,
                                title = "Ihr Abschlag ab Januar",
                                date = LocalDate.of(2026, 11, 30),
                            ),
                        // A Markdown document is its own text and has its own title.
                        "Notiz.md" to Importer.Given(text = "Nicht für eine Notiz.", title = "Ein anderer Titel"),
                    ),
            )
        val items = importer.preview().items.associateBy { it.relative }
        val mail = items.getValue("Mail.eml")
        assertEquals(text, mail.text)
        assertEquals("\"Ihr Abschlag ab Januar\"", mail.set["title"].toString())
        assertEquals("\"2026-11-30\"", mail.set["date"].toString())
        assertEquals("\"document\"", mail.set["date_source"].toString())
        assertNull(items.getValue("Notiz.md").text)
        assertEquals("\"Eigene Notiz\"", items.getValue("Notiz.md").set["title"].toString())

        importer.propose().forEach { service.apply(it.id) }
        val imported = service.snapshot!!.documents.single { it.meta.raw["imported_from"] == "Mail.eml" }
        val notes = vault.resolve(imported.notesPath!!).readText()
        assertTrue("![[${imported.fileName}]]\n\n## Notes\n\n## Extracted text\n- **From:** rechnung@" in notes, notes)
        // The text cannot start a section of its own.
        assertTrue(notes.endsWith("Ihr Abschlag ändert sich zum 1. Januar.\n\\# Kein Abschnitt\n"), notes)
        val note = service.snapshot!!.documents.single { it.meta.raw["imported_from"] == "Notiz.md" }
        assertTrue("Nicht für eine Notiz." !in vault.resolve(note.path).readText())
    }

    @Test
    fun `a plan refuses text beside a Markdown document, and more text than a notes file takes`() {
        put("Mail.eml", text = "Subject: Ihr Abschlag\r\n\r\nGuten Tag\r\n")
        put("Notiz.md", text = "# Eigene Notiz\n")
        val service = VaultService(vault).also { it.sync() }
        val inbox =
            service.snapshot!!
                .documents
                .first { it.location.zone == Location.Zone.INBOX }
                .path
                .substringBeforeLast('/')

        fun refused(op: ImportFile) =
            assertFailsWith<PlanRejected> { service.propose(listOf(op), "user") }.message.orEmpty()
        assertContains(
            refused(ImportFile(old.resolve("Notiz.md").toString(), inbox, "Notiz.md", text = "Text")),
            "a Markdown document is its own text",
        )
        assertContains(
            refused(
                ImportFile(
                    old.resolve("Mail.eml").toString(),
                    inbox,
                    "Mail.eml",
                    text =
                        "x".repeat(
                            ImportFile.MAX_TEXT + 1,
                        ),
                ),
            ),
            "at most ${ImportFile.MAX_TEXT} characters",
        )
        val plan =
            service.propose(
                listOf(ImportFile(old.resolve("Mail.eml").toString(), inbox, "Mail.eml", text = "Guten Tag")),
                "user",
            )
        service.apply(plan.id)
        val imported = service.snapshot!!.documents.single { it.path == "$inbox/Mail.eml" }
        assertEquals(
            "Guten Tag",
            chiro.core.ocr.OcrText
                .of(vault.resolve(imported.notesPath!!).readText()),
        )
    }

    /** A mail's sender and subject come in with its file; nothing an intake hands over takes the place of what chiro decides. */
    @Test
    fun `what an intake knows of a file is written beside what the import decides, never over it`() {
        TestPdfs.letter(old.resolve("Rechnung 4711.pdf"), listOf("Stadtwerke Musterstadt", "Rechnung Nr. 4711"))
        val service = VaultService(vault).also { it.sync() }
        val importer =
            Importer(
                service,
                old,
                by = "chiro",
                origin = "mail:post",
                given =
                    mapOf(
                        "Rechnung 4711.pdf" to
                            Importer.Given(
                                set =
                                    mapOf(
                                        "mail_from" to JsonPrimitive("rechnung@stadtwerke-musterstadt.example"),
                                        "id" to JsonPrimitive("01JDX4Q8M3K7R2B6YQ9T0C5W1E"),
                                        "title" to JsonPrimitive("Ein anderer Titel"),
                                        "status" to JsonPrimitive("filed"),
                                        "source" to JsonPrimitive("user"),
                                        "suggested_path" to JsonPrimitive("90-99 Persönlich"),
                                        "trashed_at" to JsonPrimitive("2026-01-01T00:00:00Z"),
                                    ),
                                flags = listOf("injection_suspect"),
                                why = "the mail's subject reads like instructions to a model",
                            ),
                        // What is known of a file that is not there changes nothing.
                        "Andere.pdf" to Importer.Given(flags = listOf("hidden_text")),
                    ),
            )
        val item = importer.preview().items.single()
        assertEquals("\"rechnung@stadtwerke-musterstadt.example\"", item.set["mail_from"].toString())
        assertEquals("\"mail:post\"", item.set["source"].toString())
        assertEquals("\"inbox\"", item.set["status"].toString())
        assertEquals("[\"injection_suspect\"]", item.set["flags"].toString())
        assertTrue("id" !in item.set && "trashed_at" !in item.set, item.set.keys.toString())
        assertTrue(item.set["title"].toString() != "\"Ein anderer Titel\"", item.set["title"].toString())
        assertTrue(item.set["suggested_path"]?.toString() != "\"90-99 Persönlich\"")
        assertTrue(
            item.warnings.any {
                "subject reads like instructions" in it && "injection_suspect" in it
            },
            item.warnings.toString(),
        )
        val plan = importer.propose().single()
        service.apply(plan.id)
        val imported = service.snapshot!!.documents.single { it.meta.raw["imported_from"] == "Rechnung 4711.pdf" }
        assertEquals(Location.Zone.INBOX, imported.location.zone)
        assertEquals("mail:post", imported.meta.source)
        assertEquals("rechnung@stadtwerke-musterstadt.example", imported.meta.raw["mail_from"])
        assertEquals(listOf("injection_suspect"), imported.meta.flags)
    }

    /**
     * A source folder copied from a Mac keeps its decomposed name (`ü` as `u` and a combining
     * diaeresis). On Linux the mapping, typed composed, missed it in the real import: its files
     * went to the inbox and the skipped folder came in. Now both meet in NFC, and the file is
     * still read and copied from where it lies.
     */
    @Test
    fun `a decomposed source folder name meets the mapping`() {
        fun nfd(text: String) = Normalizer.normalize(text, Normalizer.Form.NFD)
        val konto = "50-59 Zuhause/54 Rundfunkbeitrag/54.01 Beitragskonto"
        put(
            nfd("50 Zuhause/Gebühren/2026-01-02 Rundfunk.pdf"),
            "$konto/2026-01-02 Beitragsservice Rundfunk - Zahlungsaufforderung Rundfunkbeitrag 2026.pdf",
        )
        put(nfd("50 Zuhause/Gebühren alt/brief.pdf"))
        val service = VaultService(vault).also { it.sync() }
        val mapping =
            ImportMapping(map = mapOf("50 Zuhause/Gebühren" to konto), skip = listOf("50 Zuhause/Gebühren alt"))
        val importer = Importer(service, old, mapping)
        val preview = importer.preview()
        assertEquals(mapOf("50 Zuhause/Gebühren alt/brief.pdf" to "left out by the mapping"), preview.skipped)
        val item = preview.items.single()
        assertEquals("50 Zuhause/Gebühren/2026-01-02 Rundfunk.pdf", item.relative)
        assertEquals(konto, item.folder)
        assertContains(item.set["imported_from"].toString(), "Gebühren/")

        importer.propose(preview).forEach { service.apply(it.id) }
        val imported =
            service.snapshot!!.documents.single {
                "imported_from" in it.meta.raw &&
                    it.location.folder == konto
            }
        assertEquals("50 Zuhause/Gebühren/2026-01-02 Rundfunk.pdf", imported.meta.raw["imported_from"])
    }

    /**
     * Three files whose long names shorten to the same title: numbered within the 100
     * characters, so their plan is not refused (it was, in the real import).
     */
    @Test
    fun `long names that collide are numbered within the limit`() {
        val bank = "10-19 Finanzen/11 Bank & Depot/11.01 Hanse Direktbank"
        val long = "Antrag-auf-Zulassung-zur-Abschlussarbeit-im-Studiengang-Informatik-mit-Anlagen-und-Unterschriften"
        for (tail in listOf("", "-Signiert", "-Signiert2")) {
            put(
                "10 Finanzen/11 Bank/11.01 Hanse/2020-03-17 $long$tail.pdf",
                "$bank/2026-01-31 Hanse Direktbank - Kontoauszug Januar 2026.pdf",
            )
        }
        val service = VaultService(vault).also { it.sync() }
        val importer = Importer(service, old)
        val items = importer.preview().items.filter { "Antrag" in it.relative }
        assertEquals(3, items.map { it.name.lowercase() }.toSet().size, items.map { it.name }.toString())
        assertTrue(
            items.all { it.name.substringBeforeLast('.').length <= FileNames.MAX },
            items.map { it.name }.toString(),
        )
        assertTrue(items.any { it.name.endsWith("… (2).pdf") }, items.map { it.name }.toString())
        importer.propose().forEach { service.apply(it.id) }
        assertEquals(3, service.snapshot!!.documents.count { it.location.folder == bank && "Antrag" in it.fileName })
    }

    @Test
    fun `a refused plan takes the import's other plans with it`() {
        put(
            "10 Finanzen/11 Bank/11.01 Hanse/2026-04-30-Kontoauszug-April.pdf",
            "10-19 Finanzen/11 Bank & Depot/11.01 Hanse Direktbank/2026-01-31 Hanse Direktbank - Kontoauszug Januar 2026.pdf",
        )
        put("50 Zuhause/Strom/stromrechnung_2025.pdf", text = "x")
        val service = VaultService(vault).also { it.sync() }
        val importer = Importer(service, old)
        val preview = importer.preview()
        // A file that vanishes after the preview makes its category's plan fail.
        old.resolve("50 Zuhause/Strom/stromrechnung_2025.pdf").toFile().delete()
        val refused = assertFails { importer.propose(preview) }
        assertContains(refused.toString(), "stromrechnung_2025.pdf")
        assertEquals(
            2,
            preview.items
                .map { it.folder.split('/').take(2) }
                .toSet()
                .size,
        ) // two plans, one refused
        assertEquals(emptyList(), service.pendingPlans())
    }
}
