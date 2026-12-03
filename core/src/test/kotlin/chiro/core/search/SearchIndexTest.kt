package chiro.core.search

import chiro.core.ocr.OcrTools
import chiro.core.ocr.VaultOcr
import chiro.core.service.VaultService
import chiro.core.vault.FolderNote
import chiro.core.vault.Location
import chiro.core.vault.VaultScanner
import org.junit.jupiter.api.Assumptions.assumeTrue
import java.nio.file.Path
import kotlin.io.path.createTempDirectory
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SearchIndexTest {
    private val sample = Path.of(System.getProperty("chiro.sampleVault") ?: "../sample-vault")
    private val questions = Path.of(System.getProperty("chiro.searchQuestions") ?: "../evals/search-questions.yaml")

    /** A copy, so the index (a cache in .chiro/) never lands in the repository's sample vault. */
    private val vault: Path =
        createTempDirectory("chiro-search").resolve("vault").also {
            sample.toFile().copyRecursively(it.toFile())
        }

    @AfterTest
    fun cleanUp() {
        vault.parent.toFile().deleteRecursively()
    }

    private fun titles(query: String) = SearchIndex(vault).search(query, 5).map { it.title }

    @Test
    fun `indexes filed documents only`() {
        val snapshot = VaultScanner(vault).scan()
        assertEquals(59, SearchIndex(vault).rebuild(snapshot))
        assertTrue(titles("Zahlungserinnerung Inkasso").none { it.contains("Zahlungserinnerung") }) // inbox
        assertTrue(titles("Abschlagsplan 2025").none { it == "Abschlagsplan 2025" }) // trash
    }

    @Test
    fun `with only, nothing else takes part`() {
        val index = SearchIndex(vault)
        index.rebuild(VaultScanner(vault).scan())
        val all = index.search("Nachzahlung Nebenkosten 2025", 5)
        assertTrue(all.size > 1)
        val second = all[1].key
        assertEquals(
            listOf(second),
            index.search("Nachzahlung Nebenkosten 2025", 5, only = setOf(second)).map { it.key },
        )
        assertEquals(emptyList(), index.search("Nachzahlung Nebenkosten 2025", 5, only = emptySet()))
    }

    @Test
    fun `finds by title, text layer, notes and parts of compound words`() {
        SearchIndex(vault).rebuild(VaultScanner(vault).scan())
        assertEquals("Betriebskostenabrechnung 2025", titles("Nachzahlung Nebenkosten 2025").first())
        assertEquals("Kontoauszug März 2026", titles("Nutzungsgebühr doppelt abgebucht").first()) // the user's note
        assertEquals("Kassenbon Regalmontage", titles("Dübel").first()) // OCR text in the notes file
        assertTrue("Abschlagsplan 2026" in titles("Abschlag")) // part of "Abschlagsplan"
        assertEquals("Booking confirmation BER–LIS", titles("flights to Lisbon").first()) // English stemming
    }

    /** While the owner types, the last word may be unfinished; it matches a word's start. */
    @Test
    fun `with prefix, the last word matches the start of a word`() {
        val index = SearchIndex(vault)
        index.rebuild(VaultScanner(vault).scan())

        fun found(
            query: String,
            prefix: Boolean,
        ) = index.search(query, 5, prefix = prefix).map { it.title }
        val vaccination = "Impfbescheinigung Influenza 2025"
        assertTrue(vaccination !in found("impf", prefix = false)) // a whole word only, as before
        assertEquals(vaccination, found("impf", prefix = true).first())
        assertEquals("Kontoauszug März 2026", found("Nutzungsgebühr doppelt abgeb", prefix = true).first())
        assertTrue(found("kontoausz", prefix = true).all { it.startsWith("Kontoauszug") }) // umlauts folded too
        assertTrue(found("Kassenbon Dübel", prefix = true).first() == "Kassenbon Regalmontage")
        // Too short to mean much, or a stop word: no start matches.
        assertEquals(found("im", prefix = false), found("im", prefix = true))
        assertEquals(found("Rechnung für", prefix = false), found("Rechnung für", prefix = true))
    }

    /**
     * A long document holds every 4-gram of almost any long word somewhere, in words of its own:
     * "Hundesteuer" was found in a letter about a dog, a customer, a federal office and a tax.
     * Only a word that holds all of a query word's grams counts now.
     */
    @Test
    fun `parts of a compound word count only within one word`() {
        val bank = vault.resolve("10-19 Finanzen/11 Bank & Depot/11.01 Hanse Direktbank")
        bank
            .resolve("Notizen Kundendienst.md")
            .writeText(
                "Der Hund des Kunden wartete mindestens eine Stunde. Beim Bundesamt bestellt; die Steuer ist teuer.\n",
            )
        bank.resolve("Bescheid Stadtkasse.md").writeText("Hundesteuerbescheid für 2026.\n")
        SearchIndex(vault).rebuild(VaultScanner(vault).scan())
        val found = titles("Hundesteuer")
        assertTrue("Bescheid Stadtkasse" in found, found.toString()) // part of "Hundesteuerbescheid"
        assertTrue("Notizen Kundendienst" !in found, found.toString()) // every gram, but in five words
    }

    /** Below `search: metadata`, title, correspondent, type, folders and tags only. */
    @Test
    fun `below search metadata a document is found by its metadata, not its text`() {
        val index = SearchIndex(vault)
        index.rebuild(VaultScanner(vault).scan())
        val enrolment = "Immatrikulationsbescheinigung Sommersemester 2017"
        assertEquals(enrolment, titles("Matrikelnummer").first()) // in its text layer
        assertEquals(0, index.metadataOnly)

        // Set on the area, it holds for the category and ID folders below; the next rebuild drops the text.
        val note = vault.resolve("70-79 Bildung/70-79 Bildung.md")
        note.writeText(note.readText().replaceFirst("chiro: 0\n", "chiro: 0\nsearch: metadata\n"))
        index.rebuild(VaultScanner(vault).scan())
        assertEquals(2, index.metadataOnly) // the enrolment and the degree certificate
        assertTrue(index.search("Matrikelnummer").none { it.path.startsWith("70-79 Bildung/") })
        assertTrue(index.search("Abschlussnote").none { it.path.startsWith("70-79 Bildung/") })
        assertEquals(enrolment, titles("Immatrikulationsbescheinigung").first()) // title
        assertEquals(enrolment, titles("Universität Musterstadt Sommersemester").first()) // correspondent
        assertTrue(enrolment in titles("Zeugnisse Abschlüsse")) // folders
        // Elsewhere the text is searched as before.
        assertEquals("Betriebskostenabrechnung 2025", titles("Nachzahlung Nebenkosten 2025").first())
    }

    @Test
    fun `search metadata holds below its folder note, never in the inbox`() {
        fun note(
            folder: String,
            value: Any?,
        ) = folder to FolderNote(folder, mapOf("chiro" to 0, "search" to value))
        val notes =
            mapOf(
                note("70-79 Bildung", "metadata"),
                note("70-79 Bildung/73 Lesestoff", " Metadata "),
                note("10-19 Finanzen", "full"),
                note("00-09 System/02 Eingang", "metadata"),
            )
        // The highest folder that says so, as for ocr: off.
        assertEquals("70-79 Bildung", SearchIndex.metadataOnlyBy("70-79 Bildung/73 Lesestoff/73.01 Romane", notes))
        assertEquals("70-79 Bildung", SearchIndex.metadataOnlyBy("70-79 Bildung", notes))
        assertTrue(notes.getValue("70-79 Bildung/73 Lesestoff").searchMetadata)
        assertNull(SearchIndex.metadataOnlyBy("10-19 Finanzen/11 Bank/11.01 Hanse", notes))
        assertNull(SearchIndex.metadataOnlyBy("20-29 Arbeit/21 Arbeitgeber", notes))
        assertNull(SearchIndex.metadataOnlyBy("00-09 System/02 Eingang", notes))
    }

    @Test
    fun `a rebuild from the folder gives identical results`() {
        val snapshot = VaultScanner(vault).scan()
        val index = SearchIndex(vault)
        index.rebuild(snapshot)
        val first = SearchEval.run(questions, index, snapshot).results.map { it.found }
        vault.resolve(".chiro").toFile().deleteRecursively()
        index.rebuild(VaultScanner(vault).scan())
        val second = SearchEval.run(questions, index, snapshot).results.map { it.found }
        assertEquals(first, second)
    }

    @Test
    fun `search eval over the sample questions`() {
        val snapshot = VaultScanner(vault).scan()
        val index = SearchIndex(vault).also { it.rebuild(snapshot) }
        val report = SearchEval.run(questions, index, snapshot)
        println("Search eval: ${report.passed}/${report.results.size} passed, MRR %.2f".format(report.mrr))
        report.byKind().forEach { (kind, score) -> println("  %-14s %d/%d".format(kind, score.first, score.second)) }
        report.results.filterNot { it.passed }.forEach {
            println(
                "  FAIL [${it.kind}] ${it.question} -> ${it.found.take(3)}",
            )
        }
        // The level reached with full text alone and the sample's scans as they come, without a
        // text layer: the two misses need OCR (see the next test). Raise this as search improves,
        // so a regression fails the build.
        assertTrue(report.passed >= 35, "only ${report.passed} of ${report.results.size} passed")
    }

    /**
     * The same questions as the web app asks them: the last word also matches the start
     * of a word. It must not cost a question the plain search answers.
     */
    @Test
    fun `search eval with prefixes`() {
        val snapshot = VaultScanner(vault).scan()
        val index = SearchIndex(vault).also { it.rebuild(snapshot) }
        val plain = SearchEval.run(questions, index, snapshot)
        val report = SearchEval.run(questions, index, snapshot, prefix = true)
        println(
            "Search eval with prefixes: ${report.passed}/${report.results.size} passed, MRR %.2f".format(report.mrr),
        )
        report.results.filterNot { it.passed }.forEach {
            println("  FAIL [${it.kind}] ${it.question} -> ${it.found.take(3)}")
        }
        val lost =
            plain.results
                .zip(report.results)
                .filter { (a, b) ->
                    a.passed && !b.passed
                }.map { it.first.question }
        assertEquals(emptyList(), lost)
    }

    /**
     * The same questions after `chiro ocr` has run over the filed scans, as the real vault will
     * have it: every question passes, the two `[ocr]` ones that need a scan's text too. Needs
     * OCRmyPDF and Tesseract with German (CI installs them); skipped without.
     */
    @Test
    fun `search eval after OCR`() {
        val tools = OcrTools()
        assumeTrue(tools.available, "OCR tools: ${tools.problem}")
        val service = VaultService(vault, embedder = null).also { it.sync() }
        val ocr = VaultOcr(service, tools)
        val started = System.nanoTime()
        var pages = 0
        for ((document, need) in ocr.candidates(setOf(Location.Zone.VAULT))) {
            val (plan, _) = ocr.propose(document, need)!!
            service.apply(plan.id)
            pages += (
                service.snapshot!!
                    .document(document.meta.id!!)!!
                    .meta.raw["pages"] as? Number
            )?.toInt() ?: 1
        }
        val seconds = (System.nanoTime() - started) / 1e9
        println("OCR: $pages page(s) in %.1f s, %.1f s a page (${tools.version})".format(seconds, seconds / pages))

        val snapshot = VaultScanner(vault).scan()
        val index = SearchIndex(vault).also { it.rebuild(snapshot) }
        val report = SearchEval.run(questions, index, snapshot)
        println("Search eval after OCR: ${report.passed}/${report.results.size} passed, MRR %.2f".format(report.mrr))
        report.results.filterNot { it.passed }.forEach {
            println(
                "  FAIL [${it.kind}] ${it.question} -> ${it.found.take(3)}",
            )
        }
        assertEquals(report.results.size, report.passed)
    }
}
