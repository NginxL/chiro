package chiro.core.intake

import chiro.core.search.SearchIndex
import chiro.core.text.TextExtractor
import chiro.core.vault.Document
import chiro.core.vault.JohnnyDecimal
import chiro.core.vault.Location
import chiro.core.vault.VaultSnapshot
import java.nio.file.Path
import java.time.LocalDate
import java.util.BitSet
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.ln
import kotlin.math.sqrt

/** What chiro proposes for a new document; every field is a suggestion you accept or fix. */
data class FilingSuggestion(
    /** Vault-relative ID folder; with [newFolder], one that does not exist yet. */
    val folder: String?,
    val newFolder: Boolean,
    val title: String?,
    val date: LocalDate?,
    val correspondent: String?,
    val type: String?,
    val tags: List<String>,
    /** Cosine similarity of the nearest filed document, 0..1: how sure the folder guess is. */
    val confidence: Double,
    /** The next likely existing folders, best first: for a reviewer, or a judge. */
    val alternatives: List<String> = emptyList(),
    /** Who chose [folder] when not the rules: the cloud classifier's `client:<id>`. */
    val by: String? = null,
    /** What the cloud classifier answered beside the folder, taken or not; [SuggestedFields.tags]: those it added. */
    val classifier: SuggestedFields? = null,
    /** The rules' own values where the classifier's took their place. */
    val rules: SuggestedFields? = null,
)

/** A suggestion's type, title, correspondent and tags as one side gave them. */
data class SuggestedFields(
    val type: String? = null,
    val title: String? = null,
    val correspondent: String? = null,
    val tags: List<String> = emptyList(),
) {
    val isEmpty: Boolean get() = type == null && title == null && correspondent == null && tags.isEmpty()
}

/** A filed document the suggester learns from: the ID folder it went to and what is known about it. */
data class Example(
    val id: String,
    /** Vault-relative ID folder. */
    val folder: String,
    val text: String,
    val title: String? = null,
    val correspondent: String? = null,
    val type: String? = null,
    val tags: List<String> = emptyList(),
    val date: LocalDate? = null,
)

/**
 * The first two links of the classification chain, all local and deterministic:
 * rules (dates, document-type keywords, correspondents, the words of the vault's own folder
 * names) and a learned nearest-neighbour classifier over the filed documents' text (TF-IDF,
 * cosine). A known correspondent's mail goes where its nearest earlier letter went; a text that
 * names an ID ("Fotoclub", "Hausrat") goes to that ID; a new correspondent gets a new ID, named
 * after it, in the category of the most similar documents. An LLM that reviews these
 * suggestions comes later, if at all.
 *
 * [folders] are the vault's folders, filled or empty: after `chiro init --from` they are all
 * there is to go by. [unlabeled] are texts without a folder yet, such as the files an import
 * sends to the inbox: they teach nothing about folders, only which words are rare.
 */
class Suggester(
    folders: Collection<String>,
    examples: List<Example>,
    unlabeled: List<String> = emptyList(),
) {
    /** Learns from the filed documents of [snapshot], except [exclude] (to evaluate on the vault itself). */
    constructor(
        root: Path,
        snapshot: VaultSnapshot,
        exclude: Set<String> = emptySet(),
        /** Extracted text per document id; pass it in to avoid re-reading PDFs across many suggesters. */
        texts: Map<String, String>? = null,
    ) : this(folders(snapshot), examples(root, snapshot, exclude, texts))

    private val examples: List<Example> =
        examples.filter { Location.of(it.folder).let { l -> l.zone == Location.Zone.VAULT && l.id != null } }

    private val vectors: Map<String, Map<String, Double>>
    private val idf: Map<String, Double>

    /** Name word → 0..1: 1 for a word in few texts, near 0 for one in most ("Musterstadt" in every address). */
    private val rarity: Map<String, Double>

    /** Word → in how many texts, filed and unlabeled, it occurs. */
    private val frequency: Map<String, Int>
    private val corpusSize: Int

    /** Words in so many texts that they name no one in particular, longest first. */
    private val common: List<String>

    /** The vault's categories and IDs with the words of their names. */
    private val categories: List<Named>
    private val ids: List<Named>

    /** Every folder that exists, and new IDs handed out by this suggester, so two never share a number. */
    private val taken: MutableSet<String>
    private val handedOut = mutableMapOf<String, String>()

    init {
        val tokens = this.examples.associate { it.id to tokenize(textFor(it)) }
        val corpus = tokens.values.map { it.toSet() } + unlabeled.map { tokenize(it.take(TEXT)).toSet() }
        val postings = mutableMapOf<String, BitSet>()
        corpus.forEachIndexed { i, words -> words.forEach { postings.getOrPut(it) { BitSet() }.set(i) } }
        idf = postings.mapValues { (_, docs) -> ln((corpus.size + 1.0) / (docs.cardinality() + 1.0)) + 1.0 }
        frequency = postings.mapValues { it.value.cardinality() }
        corpusSize = corpus.size
        common =
            frequency
                .filter { (word, n) -> word.length >= 4 && word.all(Char::isLetter) && rare(n) < DISTINCTIVE }
                .keys
                .sortedByDescending { it.length }
        vectors = tokens.mapValues { (_, words) -> vector(words) }

        val locations =
            (folders + this.examples.map { it.folder })
                .map { Location.of(it) }
                .filter { it.zone == Location.Zone.VAULT }
        categories =
            locations
                .filter { it.category != null }
                .map { it.chain[1] }
                .distinct()
                .map { Named(it, nameWords(it)) }
        ids =
            locations
                .filter { it.id != null }
                .map { it.chain[2] }
                .distinct()
                .map { Named(it, nameWords(it)) }
        taken = locations.flatMap { it.chain }.toMutableSet()

        rarity =
            (categories + ids).flatMap { it.words }.distinct().associateWith { word ->
                val docs = BitSet()
                if (corpus.size >=
                    MIN_CORPUS
                ) {
                    postings.forEach { (token, set) -> if (stands(token, word)) docs.or(set) }
                }
                rare(docs.cardinality())
            }
    }

    private val senders: List<Pair<String, Regex>> =
        this.examples
            .mapNotNull { it.correspondent }
            .distinct()
            .filter { it.count(Char::isLetter) >= 3 && distinctive(it) }
            .sortedByDescending { it.length }
            .map { it to Regex("""(?<![\p{L}\p{N}])${Regex.escape(it)}(?![\p{L}\p{N}])""", RegexOption.IGNORE_CASE) }

    /**
     * [within]: a category or area path the document is known to belong in, such as the category
     * an imported file lay in; only folders there are suggested. [exclude]: an example id to leave
     * out, so a filed document can be suggested as if it were new.
     */
    fun suggest(
        text: String,
        fileName: String,
        within: String? = null,
        exclude: String? = null,
    ): FilingSuggestion {
        val head = text.take(HEAD)
        val pool = examples.filter { it.id != exclude && (within == null || it.folder.startsWith("$within/")) }
        val known =
            senders
                .filter { (sender, _) -> pool.any { it.correspondent == sender } }
                .mapNotNull { (sender, regex) -> regex.find(head)?.let { sender to it.range.first } }
                .minWithOrNull(compareBy<Pair<String, Int>> { it.second }.thenByDescending { it.first.length })
                ?.first
        val correspondent = known ?: letterhead(text)?.takeIf { distinctive(it) }
        val date = letterDate(text) ?: Dates.first(text)
        val ruleType = typeOf(text)

        // The words of its head, as the examples have them: a book's every page would only cost time.
        val words = wordsOf("$fileName\n${text.take(TEXT)}")
        val query = vector(tokenize("$fileName\n${text.take(TEXT)}"))
        val ranked = pool.map { it to cosine(query, vectors.getValue(it.id)) }.sortedByDescending { it.second }
        val sameSender = known?.let { c -> ranked.filter { it.first.correspondent == c } }.orEmpty()
        val nearest = sameSender.firstOrNull() ?: ranked.firstOrNull()

        val scope = { path: String -> within == null || path == within || path.startsWith("$within/") }
        val named = namedId(wordsOf("$fileName\n$head"), scope, pool, correspondent)
        val category = within?.takeIf { Location.of(it).category != null } ?: bestCategory(ranked, words, scope)
        val topical =
            ranked.firstOrNull()?.takeIf { (example, similarity) ->
                similarity >= TOPICAL && categoryOf(example.folder) == category
            }
        val fallback = ranked.firstOrNull { categoryOf(it.first.folder) == category } ?: ranked.firstOrNull()
        val (folder, isNew) =
            when {
                // A text naming an ID ("Hausrat", "Barista Pro") goes there, whoever wrote it.
                named != null -> named to false
                // Mail from someone already in the vault goes where their most similar letter went.
                sameSender.isNotEmpty() -> sameSender.first().first.folder to false
                // A close match in a topic folder (a trip, a flat) wins over the sender.
                topical != null -> topical.first.folder to false
                // Someone new writing: a new ID named after them, in the best category.
                category != null && correspondent != null && isMail(head) ->
                    newIdFolder(category, correspondent)?.let { it to true }
                else -> null
            } ?: (fallback?.first?.folder to false)
        val neighbour = nearest?.first
        return FilingSuggestion(
            folder = folder,
            newFolder = isNew,
            title = title(head, ruleType),
            date = date,
            correspondent = correspondent,
            type = ruleType ?: neighbour?.type,
            tags = neighbour?.let { tagsLike(it, date) }.orEmpty(),
            confidence = nearest?.second ?: 0.0,
            alternatives =
                (listOfNotNull(named, sameSender.firstOrNull()?.first?.folder) + ranked.map { it.first.folder })
                    .distinct()
                    .filter { it != folder }
                    .take(ALTERNATIVES),
        )
    }

    private class Named(
        val path: String,
        val words: List<String>,
    )

    private fun categoryOf(folder: String): String? = Location.of(folder).chain.getOrNull(1)

    /** 0..1 for a word in [texts] of the corpus: 1 when rare, near 0 when in most. */
    private fun rare(texts: Int): Double =
        if (corpusSize < MIN_CORPUS) {
            1.0
        } else {
            (ln((corpusSize + 1.0) / (texts + 1.0)) / ln(corpusSize + 1.0)).coerceIn(0.0, 1.0)
        }

    /**
     * A name that tells a sender apart: one of its words is rare in the corpus, and it is not
     * made of common words run together. The owner's own name heads many documents (letters they
     * wrote, address windows), is in nearly all of them, and text extraction often loses the space
     * in it ("MaxMustermann").
     */
    private fun distinctive(name: String): Boolean {
        if (corpusSize < MIN_CORPUS) return true
        val letters = name.lowercase().filter(Char::isLetter)
        val covered = BooleanArray(letters.length)
        for (word in common) {
            var at = letters.indexOf(word)
            while (at >= 0) {
                for (i in at until at + word.length) covered[i] = true
                at = letters.indexOf(word, at + 1)
            }
        }
        if (letters.isNotEmpty() && covered.count { it } * 10 >= letters.length * 7) return false
        return wordsOf(name).any { it.length >= 3 && rare(frequency[it] ?: 0) >= DISTINCTIVE }
    }

    /**
     * A new ID named after its sender is offered for mail only: a letter, invoice or statement
     * carries a full date near its top; a book, manual or note does not.
     */
    private fun isMail(head: String): Boolean = Dates.first(head) != null

    /** The next free ID in [categoryPath] named [name], or the one this suggester already handed out for it. */
    fun newId(
        categoryPath: String,
        name: String,
    ): String? = newIdFolder(categoryPath, name)

    /** The existing ID in [categoryPath] whose name is [name], ignoring case and punctuation. */
    fun idNamed(
        categoryPath: String,
        name: String,
    ): String? {
        val wanted = wordsOf(name)
        if (wanted.isEmpty()) return null
        return ids
            .firstOrNull {
                it.path.startsWith("$categoryPath/") &&
                    wordsOf(it.path.substringAfterLast('/').substringAfter(' ')) == wanted
            }?.path
    }

    /** The rarity-weighted name words of [named] that the text's [words] stand for. */
    private fun strength(
        named: Named,
        words: Set<String>,
    ): Pair<Double, Int> {
        val hits = named.words.filter { w -> words.any { stands(it, w) } }
        return hits.sumOf { rarity[it] ?: 1.0 } to hits.size
    }

    /**
     * The ID the head of the text names: most of its name's words are there, and they are rare
     * enough to mean something. "Steuerbescheide" in a Kfz-Steuerbescheid loses to "Auto MU-JH
     * 482". An ID named after someone else than the [sender] is only mentioned: a payslip names the
     * health insurer, a bank statement the payees, and neither belongs in their folders.
     */
    private fun namedId(
        words: Set<String>,
        scope: (String) -> Boolean,
        pool: List<Example>,
        sender: String?,
    ): String? =
        ids
            .filter { scope(it.path) && it.words.isNotEmpty() }
            .map { id -> id to strength(id, words) }
            .filter { (id, s) -> s.first >= NAMED && s.second * 2 >= id.words.size }
            .filterNot { (id, _) -> someoneElses(id, pool, sender) }
            .maxByOrNull { it.second.first }
            ?.first
            ?.path

    /** [id] holds the mail of a correspondent its name names, and none from [sender]. */
    private fun someoneElses(
        id: Named,
        pool: List<Example>,
        sender: String?,
    ): Boolean {
        if (sender == null) return false
        val held = pool.filter { it.folder == id.path }.mapNotNull { it.correspondent }
        if (held.isEmpty() || held.any { it.equals(sender, ignoreCase = true) }) return false
        val theirs = held.flatMapTo(mutableSetOf()) { wordsOf(it) }
        return id.words.any { w -> theirs.any { stands(it, w) } }
    }

    /**
     * Scores categories by the similarity of their nearest documents (top [K] votes) plus the
     * words of the vault's own category names found in the text, each by its rarity:
     * "Rundfunkbeitrag" in a letter points to "54 Rundfunkbeitrag", whatever the neighbours say,
     * while "Rechnungen" counts little where every other letter is one.
     */
    private fun bestCategory(
        ranked: List<Pair<Example, Double>>,
        words: Set<String>,
        scope: (String) -> Boolean,
    ): String? {
        val scores = mutableMapOf<String, Double>()
        ranked.take(K).forEach { (example, similarity) ->
            categoryOf(example.folder)?.let { scores.merge(it, similarity, Double::plus) }
        }
        for (category in categories.filter { scope(it.path) }) {
            val (weight, _) = strength(category, words)
            if (weight > 0) scores.merge(category.path, NAME_WEIGHT * weight, Double::plus)
        }
        return scores.filter { it.value >= MIN_CATEGORY }.maxByOrNull { it.value }?.key
    }

    /** The next free ID in [categoryPath], named after the correspondent: "12.04 Fotoclub Musterstadt". */
    private fun newIdFolder(
        categoryPath: String,
        correspondent: String,
    ): String? {
        val category = Location.of(categoryPath).category ?: return null
        val name = correspondent.replace('/', '-')
        handedOut["$categoryPath\u0000${name.lowercase()}"]?.let { return it }
        val numbers =
            taken
                .filter { it.startsWith("$categoryPath/") }
                .mapNotNull { path ->
                    JohnnyDecimal.id(path.removePrefix("$categoryPath/").substringBefore('/'), category)?.number
                }.toSet()
        val next = (1..99).firstOrNull { it !in numbers } ?: return null
        val folder = "$categoryPath/%02d.%02d %s".format(category.number, next, name)
        taken += folder
        handedOut["$categoryPath\u0000${name.lowercase()}"] = folder
        return folder
    }

    private fun textFor(example: Example): String =
        listOfNotNull(example.title, example.correspondent, example.text.take(TEXT)).joinToString("\n")

    /** Tags of the neighbour with any year moved by the same distance from the document's date. */
    private fun tagsLike(
        neighbour: Example,
        date: LocalDate?,
    ): List<String> {
        val neighbourYear = neighbour.date?.year ?: return neighbour.tags
        val year = date?.year ?: return neighbour.tags
        return neighbour.tags.map { tag ->
            YEAR.replace(tag) { m -> (year + (m.value.toInt() - neighbourYear)).toString() }
        }
    }

    /** The subject line: the first line naming the document type. */
    private fun title(
        head: String,
        type: String?,
    ): String? {
        if (type == null) return null
        val pattern = TYPE_RULES.first { it.second == type }.first
        return head.lineSequence().map { it.trim() }.firstOrNull { pattern.containsMatchIn(it) && it.length in 4..90 }
    }

    private fun vector(words: List<String>): Map<String, Double> {
        val tf = words.groupingBy { it }.eachCount()
        val v = tf.mapValues { (w, n) -> n * (idf[w] ?: 0.0) }.filterValues { it > 0 }
        val norm = sqrt(v.values.sumOf { it * it })
        return if (norm == 0.0) v else v.mapValues { it.value / norm }
    }

    private fun cosine(
        a: Map<String, Double>,
        b: Map<String, Double>,
    ): Double = a.entries.sumOf { (k, v) -> v * (b[k] ?: 0.0) }

    companion object {
        private const val HEAD = 800

        /**
         * How much of a text the suggester reads for its words, filed or new: about three pages of
         * a letter. A filing suggestion comes from the letterhead, the subject and the first pages;
         * the rest of a long document costs time and adds no sender.
         */
        const val TEXT = 8_000

        /** How many other likely folders a suggestion names. */
        private const val ALTERNATIVES = 4

        /** Neighbours that vote for a category. */
        private const val K = 5

        /** How much a fully rare category-name word in the text counts, against neighbour similarities of 0..1. */
        private const val NAME_WEIGHT = 0.35

        /** Below this, no category is better than a guess. */
        private const val MIN_CATEGORY = 0.1

        /** How much rarity-weighted name an ID needs in the text to be the one it names. */
        private const val NAMED = 0.5

        /** A neighbour this similar is the same topic (a trip, a flat): file beside it, whoever wrote. */
        private const val TOPICAL = 0.3

        /** How rare one word of a sender's name must be, at least: in about a fifth of the texts or fewer. */
        private const val DISTINCTIVE = 0.25

        /** With fewer texts than this, no word is common enough to discount. */
        private const val MIN_CORPUS = 20

        /** Name words shorter than this match only whole ("OKV", "Kfz"). */
        private const val MIN_STEM = 5
        private val YEAR = Regex("""\b(19|20)\d{2}\b""")
        private val WORD = Regex("""[\p{L}][\p{L}\p{N}-]{2,}""")
        private val NAME_WORD = Regex("""[\p{L}][\p{L}\p{N}-]+""")
        private val LEGAL_FORM = Regex("""[\s,]+(GmbH & Co\. KG|GmbH|AG|eG|e\.\s?V\.|Ltd\.?|SE|KG|mbH|Inc\.?|LLC)$""")

        /**
         * Ordered: the first rule matching the head of the document wins. German words match
         * anywhere, compounds included; English ones from the start of a word (`\b`), so "Lease"
         * stays out of "Release". "TOTAL" only in capitals, as a word of its own and before an amount,
         * so neither the German "total" nor a letterhead "TOTAL" is a receipt's; it comes last, so an
         * invoice that prints its total stays an invoice. A title is looked for with the first rule
         * of its type, never with this one.
         */
        val TYPE_RULES: List<Pair<Regex, String>> =
            listOf(
                "Lohnsteuerbescheinigung|Jahressteuerbescheinigung|\\bTax certificate" to "tax-certificate",
                "Gehaltsabrechnung|Entgeltabrechnung|\\bPay ?slip|\\bPay stub|\\bSalary statement" to "payslip",
                "Kontoauszug|Bank statement|\\bAccount statement" to "bank-statement",
                "Wertpapierabrechnung|\\bTrade confirmation|\\bContract note" to "trade-confirmation",
                "Steuerbescheid|Bescheid für \\d{4} über|Kraftfahrzeugsteuerbescheid|\\bTax assessment|" +
                    "\\bNotice of assessment" to "tax-assessment",
                "Übermittlungsprotokoll|\\bTax return" to "tax-return",
                "Versicherungsschein|\\bInsurance policy|\\bPolicy schedule|\\bCertificate of insurance" to "policy",
                "kostenabrechnung|Jahresabrechnung|Standmitteilung|Renteninformation|\\bAnnual statement|" +
                    "\\bUtility bill" to "statement",
                "Arbeitsvertrag|Nutzungsvertrag|Auftragsbestätigung|Dauernutzungsvertrag|\\bEmployment contract|" +
                    "\\bTenancy agreement|\\bLease\\b|\\bOrder confirmation" to "contract",
                "Zwischenzeugnis|Arbeitszeugnis|\\bReference letter" to "reference",
                "Impfbescheinigung|Impfung|\\bVaccination|\\bImmuni[sz]ation" to "vaccination",
                "Offer of employment|Job offer|Stellenangebot" to "offer",
                "E-Ticket|Eintrittskarte" to "ticket",
                "Anleitung|Bedienungsanleitung|User manual" to "manual",
                "Kassenbon|Kassenbeleg|SUMME EUR|EC-Karte|\\bReceipt" to "receipt",
                "Rechnung|Invoice" to "invoice",
                "Booking|Reservation" to "booking",
                "Garantie|Warranty" to "warranty",
                "Bescheinigung|Zeugnis|Urkunde|Meldebestätigung|\\bCertificate|\\bConfirmation of registration" to
                    "certificate",
                "(?-i:\\bTOTAL\\b)[\\s:]*(?:[A-Z]{3}|[£\$€])?\\s*\\d" to "receipt",
            ).map { (pattern, type) -> Regex(pattern, RegexOption.IGNORE_CASE) to type }

        /** [name] without the legal form it ends in, as a letterhead's sender is kept: "Musterbank AG" → "Musterbank". */
        fun withoutLegalForm(name: String): String = name.trim().replace(LEGAL_FORM, "").trim()

        /** The document type the head of [text] names, by [TYPE_RULES]. */
        fun typeOf(text: String): String? =
            text.take(HEAD).let { head ->
                TYPE_RULES.firstOrNull { (pattern, _) -> pattern.containsMatchIn(head) }?.second
            }

        fun tokenize(text: String): List<String> =
            WORD
                .findAll(text.lowercase())
                .map {
                    it.value
                }.filter { it !in STOP }
                .toList()

        /** The text's words for name matching; hyphenated words also by their parts ("Kfz-Versicherung"). */
        private fun wordsOf(text: String): Set<String> =
            tokenize(text).flatMapTo(mutableSetOf()) { w -> if ('-' in w) w.split('-') + w else listOf(w) }

        /** The words of a folder's name that can identify it: "52.01 Stadtwerke Strom" → stadtwerke, strom. */
        private fun nameWords(path: String): List<String> =
            NAME_WORD
                .findAll(path.substringAfterLast('/').substringAfter(' ').lowercase())
                .map { it.value.trim('-') }
                .filter { it.length >= 3 && it !in STOP }
                .distinct()
                .toList()

        /**
         * Whether a word of a text stands for a word of a folder name: the same word, or for longer
         * name words also a form of it without its ending, a longer word it starts ("Rente" in
         * "Renteninformation") or a compound it ends ("Versicherungen" in "Hausratversicherung").
         * Never a piece in the middle of a word, so "rente" does not hit "parenteral".
         */
        fun stands(
            token: String,
            word: String,
        ): Boolean {
            if (token == word) return true
            if (word.length < MIN_STEM) return false
            return forms(word).any { token == it || token.startsWith(it) || token.endsWith(it) }
        }

        private val formsCache = ConcurrentHashMap<String, List<String>>()

        /** "versicherungen" → versicherungen, versicherung; "zeugnisse" → zeugnisse, zeugniss, zeugnis. */
        private fun forms(word: String): List<String> =
            formsCache.getOrPut(word) {
                (listOf(word) + ENDINGS.filter { word.endsWith(it) }.map { word.dropLast(it.length) })
                    .filter { it.length >= MIN_STEM }
                    .distinct()
            }

        private val ENDINGS = listOf("en", "n", "e", "s", "se")

        private val STOP =
            setOf(
                "und",
                "der",
                "die",
                "das",
                "den",
                "dem",
                "des",
                "ein",
                "eine",
                "einer",
                "für",
                "mit",
                "von",
                "ihr",
                "ihre",
                "ihren",
                "sie",
                "wir",
                "ist",
                "auf",
                "bis",
                "bei",
                "zum",
                "zur",
                "the",
                "and",
                "for",
                "you",
                "your",
                "with",
                "notes",
                "extracted",
                "text",
            )

        /** The letter's own date: a "Place, date" line, or a "Datum:" / "Date:" line. */
        fun letterDate(text: String): LocalDate? =
            text.lineSequence().firstNotNullOfOrNull { line ->
                (PLACE_DATE.find(line) ?: LABELLED_DATE.find(line))?.let { Dates.first(line.substring(it.range.last)) }
            }

        /**
         * The sender as a letterhead writes it, without its legal form: the first of the top lines
         * that can be a name. Not a web or mail address, a street, a phone number, a page number, a
         * date, a label ("Kundennummer: …") or the document's type ("Rechnung"). Letter-spaced
         * text ("M u s t e r b a n k") is closed up, and a shouted name is written normally.
         */
        fun letterhead(text: String): String? {
            val top =
                text
                    .lineSequence()
                    .map { it.trim() }
                    // Skip Markdown headings: an image's notes file puts "## Notes" before the OCR text.
                    .filter { it.isNotEmpty() && !it.startsWith("#") }
                    .take(LETTERHEAD_LINES)
                    .map { closeUp(it) }
                    .toList()
            return top
                // "Herrn" alone on a line: the next one is the recipient in the address window.
                .filterIndexed { i, _ -> i == 0 || !ADDRESSEE.matches(top[i - 1]) }
                .firstOrNull { sender(it) }
                ?.replace(LEGAL_FORM, "")
                ?.trim()
                ?.let { unshout(it) }
                ?.takeIf { it.count(Char::isLetter) >= 3 }
        }

        private val ADDRESSEE = Regex("""(herrn?|frau|mr\.?|mrs\.?|ms\.?|an)""", RegexOption.IGNORE_CASE)

        /** How many of the first lines may hold the sender's name. */
        private const val LETTERHEAD_LINES = 3

        private fun sender(line: String): Boolean {
            val visible = line.filterNot(Char::isWhitespace)
            val words = line.split(' ').filter { w -> w.any(Char::isLetterOrDigit) }
            return line.length in 3..60 &&
                (line.first().isUpperCase() || line.first().isDigit()) &&
                visible.count(Char::isLetter) * 2 >= visible.length &&
                words.size in 1..MAX_NAME_WORDS &&
                words.count { w -> w.count(Char::isLetter) <= 2 } * 2 < words.size.coerceAtLeast(2) &&
                // names are capitalised, with the odd "am" or "für"; "Bitte vollständig ausfüllen" is not
                words.count { w -> w.first().isLowerCase() } * 3 <= words.size &&
                Dates.first(line) == null &&
                // a sentence ends with a full stop; a name only with its legal form ("e.V.")
                !line.replace(LEGAL_FORM, "").trimEnd().endsWith('.') &&
                NOT_A_SENDER.none { it.containsMatchIn(line) } &&
                TYPE_RULES.none { (pattern, _) -> pattern.containsMatchIn(line) }
        }

        /** A name has a few words; more is a sentence or a heading. */
        private const val MAX_NAME_WORDS = 5

        private val NOT_A_SENDER =
            listOf(
                // web and mail addresses
                Regex("""https?://|www\.|@|\.(de|com|net|org|eu|io|info|at|ch)\b""", RegexOption.IGNORE_CASE),
                // streets, postcodes, phone numbers, page numbers
                Regex("""\b\d{5}\b"""),
                Regex("""(straße|str\.|weg|allee|platz|gasse|ring|damm)\s*\d""", RegexOption.IGNORE_CASE),
                Regex("""^(tel|telefon|fon|fax|phone|e-mail|seite|page|blatt)\b""", RegexOption.IGNORE_CASE),
                // labels, sentences and table cells, not names
                Regex("""[:;,?!"„“”*`|()\[\]·•①-⑳]"""),
                // the address window and the greeting: the recipient, not the sender
                Regex("""^(herrn?|frau|an|mr\.?|mrs\.?|ms\.?|z\.\s?hd\.?)(\s|$)""", RegexOption.IGNORE_CASE),
                Regex("""^(sehr geehrte|dear|hallo|hello|hi|liebe|moin)\b""", RegexOption.IGNORE_CASE),
                // what a document is, not who sent it: "Bestätigung", "Beitrittserklärung", "Allgemeine Angaben"
                Regex(
                    """^(bestätigung|confirmation|table of contents|inhalt|inhaltsverzeichnis|contents)\b""",
                    RegexOption.IGNORE_CASE,
                ),
                Regex("""\p{L}*($DOCUMENT_NOUNS)\b""", RegexOption.IGNORE_CASE),
            )

        /** Endings of words that name a kind of document: a title, never a sender. */
        private const val DOCUMENT_NOUNS =
            "erklärung|protokoll|auftrag|antrag|angaben|daten|meldung|bestätigung|bescheinigung|vertrag|" +
                "vereinbarung|information|informationen|mitteilung|übersicht|bedingungen|anzeige|nachweis|" +
                "formular|abrechnung|quittung|unterlagen|dokumentation|schreiben|hinweise|diplom|diploma|" +
                "zertifikat|certificate|zeichen"

        /** "M u s t e r b a n k  A G" → "Musterbank AG": words were set apart by wider gaps. Runs of spaces close to one. */
        private fun closeUp(line: String): String {
            val parts = line.replace('\t', ' ').split(' ').filter { it.isNotEmpty() }
            val spaced = parts.size >= 4 && parts.count { it.length == 1 } * 10 >= parts.size * 7
            val words = if (spaced) line.split(Regex("""\s{2,}""")).map { it.replace(" ", "") } else parts
            return words.filter { it.isNotEmpty() }.joinToString(" ").replace(Regex("""\s+"""), " ")
        }

        /** "HAMMER & NAGEL BAUMARKT" → "Hammer & Nagel Baumarkt"; short words stay ("OKV", "AG"). */
        private fun unshout(name: String): String {
            if (name.any(Char::isLowerCase) || name.split(' ').none { w -> w.count(Char::isLetter) >= 5 }) return name
            return name.split(' ').joinToString(" ") { w ->
                if (w.count(Char::isLetter) >= 5) w.lowercase().replaceFirstChar(Char::titlecase) else w
            }
        }

        private val PLACE_DATE = Regex("""^\s*\p{Lu}[\p{L} .()-]{1,40},\s*""")
        private val LABELLED_DATE = Regex("""^\s*(Datum|Date)\s*:\s*""", RegexOption.IGNORE_CASE)

        fun extractAll(
            root: Path,
            documents: List<Document>,
        ): Map<String, String> {
            val extractor = TextExtractor(root)
            return documents.filter { it.meta.id != null }.associate { it.meta.id!! to extractor.extract(it) }
        }

        /** A filed document as an example: where it is, what its notes say, and the head of [text]. */
        fun example(
            document: Document,
            text: String,
        ) = Example(
            id = document.meta.id!!,
            folder = document.location.folder,
            text = text.take(TEXT),
            title = document.meta.title,
            correspondent = document.meta.correspondent,
            type = document.meta.type,
            tags = document.meta.tags,
            date = document.meta.date,
        )

        /** The documents of [snapshot] the suggester learns from: filed in an ID folder, with an id. */
        fun filed(snapshot: VaultSnapshot): List<Document> =
            snapshot.documents.filter {
                it.location.zone == Location.Zone.VAULT && it.location.id != null && it.meta.id != null
            }

        /** Below a folder note with `search: metadata` a document teaches by its metadata alone. */
        fun metadataOnly(
            document: Document,
            snapshot: VaultSnapshot,
        ): Boolean = SearchIndex.metadataOnlyBy(document.location.folder, snapshot.folderNotes) != null

        /** The vault's folders: those with a folder note and those holding documents. */
        fun folders(snapshot: VaultSnapshot): Set<String> =
            snapshot.folderNotes.keys + snapshot.documents.map { it.location.folder }

        /**
         * The filed documents of [snapshot] as examples, with their notes' metadata, every text read
         * afresh: for measuring on a vault. chiro itself takes them from [ExampleStore], which keeps
         * them and reads each text once.
         */
        fun examples(
            root: Path,
            snapshot: VaultSnapshot,
            exclude: Set<String> = emptySet(),
            texts: Map<String, String>? = null,
        ): List<Example> {
            val filed = filed(snapshot).filter { it.meta.id !in exclude }
            val textOf = texts ?: extractAll(root, filed.filterNot { metadataOnly(it, snapshot) })
            return filed.map { d -> example(d, if (metadataOnly(d, snapshot)) "" else textOf[d.meta.id].orEmpty()) }
        }
    }
}

/** Dates as German and English letters write them. */
object Dates {
    private val GERMAN_MONTHS =
        listOf(
            "januar",
            "februar",
            "märz",
            "april",
            "mai",
            "juni",
            "juli",
            "august",
            "september",
            "oktober",
            "november",
            "dezember",
        )
    private val ENGLISH_MONTHS =
        listOf(
            "january",
            "february",
            "march",
            "april",
            "may",
            "june",
            "july",
            "august",
            "september",
            "october",
            "november",
            "december",
        )

    private val patterns: List<Pair<Regex, (MatchResult) -> LocalDate?>> =
        listOf(
            Regex("""(\d{1,2})\.\s*(${GERMAN_MONTHS.joinToString("|")})\s+(\d{4})""", RegexOption.IGNORE_CASE) to { m ->
                of(m.groupValues[3], GERMAN_MONTHS.indexOf(m.groupValues[2].lowercase()) + 1, m.groupValues[1])
            },
            Regex("""(\d{1,2})\s+(${ENGLISH_MONTHS.joinToString("|")})\s+(\d{4})""", RegexOption.IGNORE_CASE) to { m ->
                of(m.groupValues[3], ENGLISH_MONTHS.indexOf(m.groupValues[2].lowercase()) + 1, m.groupValues[1])
            },
            Regex("""\b(\d{1,2})\.(\d{1,2})\.(\d{4})\b""") to
                { m -> of(m.groupValues[3], m.groupValues[2].toInt(), m.groupValues[1]) },
            Regex("""\b(\d{4})-(\d{2})-(\d{2})\b""") to
                { m -> of(m.groupValues[1], m.groupValues[2].toInt(), m.groupValues[3]) },
        )

    private fun of(
        year: String,
        month: Int,
        day: String,
    ): LocalDate? = runCatching { LocalDate.of(year.toInt(), month, day.toInt()) }.getOrNull()

    /** The earliest date in [text], whichever way it is written. */
    fun first(text: String): LocalDate? =
        patterns
            .flatMap { (regex, parse) -> regex.findAll(text).mapNotNull { m -> parse(m)?.let { m.range.first to it } } }
            .minByOrNull { it.first }
            ?.second
}
