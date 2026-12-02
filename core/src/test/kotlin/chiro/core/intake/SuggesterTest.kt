package chiro.core.intake

import chiro.core.vault.Document
import chiro.core.vault.Location
import chiro.core.vault.VaultScanner
import java.nio.file.Path
import java.time.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class SuggesterTest {
    private val sample = Path.of(System.getProperty("chiro.sampleVault") ?: "../sample-vault")

    @Test
    fun `reads dates and senders the way letters write them`() {
        assertEquals(LocalDate.of(2026, 3, 31), Dates.first("Musterstadt, 31. März 2026"))
        assertEquals(LocalDate.of(2026, 5, 14), Dates.first("Dublin, 14 May 2026"))
        assertEquals(LocalDate.of(2026, 2, 5), Dates.first("Ausführung 05.02.2026, 09:14 Uhr"))
        assertEquals(
            LocalDate.of(2026, 1, 31),
            Suggester.letterDate("Kundennummer: 7712093\nHamburg, 31. Januar 2026\nVom 01.01.2026"),
        )
        assertEquals(LocalDate.of(2025, 10, 20), Suggester.letterDate("Name: X, geb. 15.08.1990\nDatum: 20.10.2025"))
        assertEquals("Fotoclub Musterstadt", Suggester.letterhead("Fotoclub Musterstadt e.V.\nLindenplatz 1"))
        assertEquals("Lindwurm Versicherung", Suggester.letterhead("\nLindwurm Versicherung AG\nDrachenweg 1"))
    }

    @Test
    fun `a letterhead is a name, not a web address, a greeting, a title or a sentence`() {
        assertEquals("Hanse Direktbank", Suggester.letterhead("www.hanse-direktbank.example\nHanse Direktbank AG"))
        assertEquals("Musterbank", Suggester.letterhead("M u s t e r b a n k\nPostfach 1"))
        assertEquals("Hammer & Nagel Baumarkt", Suggester.letterhead("HAMMER & NAGEL BAUMARKT\nFiliale 12"))
        assertEquals("OKV", Suggester.letterhead("OKV\nKundenservice"))
        assertEquals("Stadtwerke Musterstadt", Suggester.letterhead("Herrn\nMax Mustermann\nStadtwerke Musterstadt"))
        assertEquals(null, Suggester.letterhead("Sehr geehrte Damen und Herren,\nvielen Dank"))
        assertEquals(null, Suggester.letterhead("Beitrittserklärung\nBitte vollständig ausfüllen"))
        assertEquals(null, Suggester.letterhead("Bei Rückfragen stets angeben:\n4711"))
        assertEquals(null, Suggester.letterhead("We compliment you on the purchase of this ticket."))
        assertEquals(null, Suggester.letterhead("Tarif\tErmäßigt\t90\tMin.\tTarif\tPreis"))
        assertEquals(null, Suggester.letterhead("zwischen\nden Parteien"))
        assertEquals(null, Suggester.letterhead("- Angular frontend"))
    }

    @Test
    fun `knows document types by their English words as well as their German ones`() {
        val english =
            mapOf(
                "Pay slip for March 2026" to "payslip",
                "Account statement no. 4" to "bank-statement",
                "Contract note: 12 shares bought" to "trade-confirmation",
                "Notice of assessment 2025" to "tax-assessment",
                "Your tax return for 2025" to "tax-return",
                "Tax certificate 2025" to "tax-certificate",
                "Policy schedule, home contents" to "policy",
                "Annual statement 2025" to "statement",
                "Tenancy agreement for Flat 3" to "contract",
                "LEASE of a garden plot" to "contract",
                "Reference letter for Alex Doe" to "reference",
                "Immunization record" to "vaccination",
                "Receipt #0042" to "receipt",
                "Corner Shop\n2 x Tea 3.00\nTOTAL 3.00" to "receipt",
                "Certificate of completion" to "certificate",
            )
        english.forEach { (text, type) -> assertEquals(type, Suggester.typeOf(text), text) }
        // An invoice that prints its total stays an invoice; German words stay out of the English rules.
        assertEquals("invoice", Suggester.typeOf("Invoice 2026-17\nTOTAL 120.00"))
        assertEquals(null, Suggester.typeOf("Bitte geben Sie das Release bis Freitag frei."))
        assertEquals(null, Suggester.typeOf("Das Gerät war ein Totalschaden, total hinüber. Total: 12"))
        assertEquals("statement", Suggester.typeOf("Jahresabrechnung 2025\nTotal 120,00 EUR"))
        assertEquals("receipt", Suggester.typeOf("Market Hall\nTOTAL: GBP 4.20"))
        // A letterhead that is the word alone stays a sender.
        assertEquals(null, Suggester.typeOf("TOTAL Getränke Musterstadt\nBeleg 17"))
        assertEquals("TOTAL Getränke Musterstadt", Suggester.letterhead("TOTAL Getränke Musterstadt\nBeleg 17"))
    }

    @Test
    fun `folder-name words match whole words, their forms and compounds, never a piece inside`() {
        assertTrue(Suggester.stands("hausratversicherung", "versicherungen"))
        assertTrue(Suggester.stands("versicherungsschein", "versicherungen"))
        assertTrue(Suggester.stands("renteninformation", "rente"))
        assertTrue(Suggester.stands("arbeitszeugnis", "zeugnisse"))
        assertTrue(!Suggester.stands("parenteral", "rente"))
        assertTrue(!Suggester.stands("okvista", "okv")) // short words only whole
        assertTrue(Suggester.stands("okv", "okv"))
    }

    @Test
    fun `learns from examples, and a text naming an ID goes there`() {
        val folders =
            listOf(
                "60-69 Verwaltung/61 Versicherungen/61.01 Privathaftpflicht",
                "60-69 Verwaltung/61 Versicherungen/61.02 Hausrat",
                "10-19 Finanzen/11 Bank & Depot/11.01 Hanse Direktbank",
            )
        val examples =
            listOf(
                Example(
                    "a",
                    folders[0],
                    "Lindwurm Versicherung\nVersicherungsschein Privathaftpflicht 2025",
                    correspondent = "Lindwurm Versicherung",
                ),
                Example(
                    "b",
                    folders[2],
                    "Hanse Direktbank\nKontoauszug Januar 2026 Saldo",
                    correspondent = "Hanse Direktbank",
                ),
            )
        val suggester = Suggester(folders, examples)
        val hausrat =
            suggester.suggest(
                "Lindwurm Versicherung\nBeitragsanpassung Ihrer Hausratversicherung\n01.03.2026",
                "brief.pdf",
            )
        assertEquals(folders[1], hausrat.folder) // the ID it names, not the sender's other folder
        val bank = suggester.suggest("Hanse Direktbank\nKontoauszug Februar 2026 Saldo\n28.02.2026", "auszug.pdf")
        assertEquals(folders[2], bank.folder)
        assertEquals("Hanse Direktbank", bank.correspondent)
        // A new sender of mail gets one new ID, the same each time it is asked.
        val first =
            suggester.suggest(
                "Fotoclub Musterstadt\nBeitragsrechnung 2026\n15.01.2026",
                "a.pdf",
                within = "10-19 Finanzen/11 Bank & Depot",
            )
        val again =
            suggester.suggest(
                "Fotoclub Musterstadt\nBeitragsrechnung 2027\n15.01.2027",
                "b.pdf",
                within = "10-19 Finanzen/11 Bank & Depot",
            )
        assertEquals("10-19 Finanzen/11 Bank & Depot/11.02 Fotoclub Musterstadt", first.folder)
        assertTrue(first.newFolder)
        assertEquals(first.folder, again.folder)
    }

    /**
     * Each filed document with a text layer is suggested as if chiro had never seen it, learning
     * from the other documents only. Two cases, because they need different answers:
     * - recurring mail (its folder holds other documents): the suggestion must be that folder;
     * - a first letter from someone (alone in its folder): no one can know the folder, so the
     *   suggestion must be a new ID in the right category.
     * The target is that 70 % of suggested locations are accepted unchanged.
     */
    @Test
    fun `leave-one-out over the sample vault`() {
        val snapshot = VaultScanner(sample, verifyHashes = true).scan()
        val filed =
            snapshot.documents.filter {
                it.location.zone == Location.Zone.VAULT &&
                    it.meta.id != null &&
                    it.kind == Document.Kind.FILE
            }
        val texts = Suggester.extractAll(sample, filed)
        // The planted duplicate (one invoice filed twice) is a doctor case, not a filing case.
        val duplicated =
            filed
                .groupBy { snapshot.hashes[it.path] }
                .values
                .filter { it.size > 1 }
                .flatten()
                .toSet()
        val readable = filed.filter { (texts[it.meta.id] ?: "").length > 200 && it !in duplicated }

        var recurring = 0
        var recurringRight = 0
        var categoryRight = 0
        val fields = mutableMapOf("correspondent" to 0, "type" to 0, "date" to 0)
        val misses = mutableListOf<String>()
        for (document in readable) {
            val id = document.meta.id!!
            val hash = snapshot.hashes[document.path]
            val others =
                filed.filter {
                    it.location.folder == document.location.folder &&
                        it.meta.id != id &&
                        snapshot.hashes[it.path] != hash
                }
            val s =
                Suggester(
                    sample,
                    snapshot,
                    exclude = setOf(id),
                    texts = texts,
                ).suggest(texts.getValue(id), document.fileName)

            val category = { folder: String? -> folder?.split('/')?.take(2)?.joinToString("/") }
            if (category(s.folder) ==
                category(document.location.folder)
            ) {
                categoryRight++
            } else {
                misses +=
                    "category ${document.fileName} -> ${s.folder}"
            }
            if (others.isNotEmpty()) {
                recurring++
                if (s.folder == document.location.folder &&
                    !s.newFolder
                ) {
                    recurringRight++
                } else {
                    misses += "folder ${document.fileName} -> ${s.folder}"
                }
            }
            if (s.correspondent ==
                document.meta.correspondent
            ) {
                fields.merge("correspondent", 1, Int::plus)
            } else {
                misses +=
                    "sender ${document.fileName}: ${s.correspondent}"
            }
            if (s.type ==
                document.meta.type
            ) {
                fields.merge("type", 1, Int::plus)
            } else {
                misses +=
                    "type ${document.fileName}: ${s.type} != ${document.meta.type}"
            }
            if (s.date ==
                document.meta.date
            ) {
                fields.merge("date", 1, Int::plus)
            } else {
                misses +=
                    "date ${document.fileName}: ${s.date}"
            }
        }
        val n = readable.size

        fun pct(
            a: Int,
            b: Int,
        ) = "%2d/%-2d %3.0f%%".format(a, b, 100.0 * a / b)
        println("Suggestion eval, leave-one-out over $n documents with a text layer:")
        println("  folder, recurring mail     ${pct(recurringRight, recurring)}")
        println("  category, all              ${pct(categoryRight, n)}")
        fields.forEach { (field, right) -> println("  %-26s %s".format(field, pct(right, n))) }
        misses.forEach { println("  miss: $it") }
        assertTrue(recurringRight >= recurring * 0.7, "recurring-mail folder accuracy below 70 %")
        assertTrue(categoryRight >= n * 0.7, "category accuracy below 70 %")
        assertTrue(fields.getValue("date") >= n * 0.9, "date accuracy below 90 %")
    }
}
