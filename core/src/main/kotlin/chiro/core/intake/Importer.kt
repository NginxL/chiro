package chiro.core.intake

import chiro.core.classify.ClassifierStep
import chiro.core.classify.CloudClassifier
import chiro.core.clients.ApiClient
import chiro.core.ocr.OcrCheck
import chiro.core.ocr.OcrResult
import chiro.core.plan.CreateFolder
import chiro.core.plan.ImportFile
import chiro.core.plan.Op
import chiro.core.plan.Plan
import chiro.core.plan.PlanEngine
import chiro.core.plan.toJsonElement
import chiro.core.policy.Policies
import chiro.core.policy.TierResolver
import chiro.core.service.VaultService
import chiro.core.text.NoteText
import chiro.core.text.PdfInspection
import chiro.core.text.TextExtractor
import chiro.core.util.Ulid
import chiro.core.vault.Document
import chiro.core.vault.FileNames
import chiro.core.vault.Flags
import chiro.core.vault.Frontmatter
import chiro.core.vault.FrontmatterException
import chiro.core.vault.Location
import chiro.core.vault.NotesMeta
import chiro.core.vault.VaultScanner
import chiro.core.vault.VaultSnapshot
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.time.LocalDate
import java.time.ZoneId

data class ImportItem(
    /** Relative to the source root, in Unicode NFC. */
    val relative: String,
    /** Vault-relative ID folder, or the inbox. */
    val folder: String,
    val name: String,
    val set: Map<String, JsonElement>,
    /** The ID folder does not exist yet. */
    val newFolder: Boolean,
    /** What a reviewer should check; they become the plan's risks. */
    val warnings: List<String> = emptyList(),
    /** What chiro suggests for it; for a file going to the inbox, where it should be filed. */
    val suggestion: FilingSuggestion? = null,
    /** A scan without text or an image: what OCR it needs. */
    val ocrNeed: OcrCheck.Need? = null,
    /** Its OCR, done while planning; the plan puts it in place right after the import. */
    val ocr: OcrResult? = null,
    /** For a file that needs OCR: how many pages OCR reads in it (an image is one). */
    val ocrPages: Int = 0,
    /** For a file that needs OCR: the vault folder whose note says `ocr: off` above its folder; it gets none. */
    val ocrOff: String? = null,
    /** The source file as it is on disk, where its name may be decomposed; null: [relative] in the source. */
    val file: Path? = null,
    /** Its id, given while planning when the cloud classifier's audit record names it. */
    val id: String? = null,
    /** The text its notes file starts with, for a file chiro cannot read in place: what its intake read from it. */
    val text: String? = null,
) {
    val toInbox get() = Location.of(folder).zone == Location.Zone.INBOX
}

data class ImportPreview(
    val items: List<ImportItem>,
    /** Relative path to why it is not imported. */
    val skipped: Map<String, String>,
) {
    /** The files going to the inbox and what chiro suggests for them. */
    val inbox: InboxSummary
        get() {
            val waiting = items.filter { it.toInbox }
            val folders = waiting.mapNotNull { it.suggestion?.folder }
            return InboxSummary(
                files = waiting.size,
                withFolder = folders.size,
                newFolders = waiting.count { it.suggestion?.newFolder == true },
                byCategory =
                    folders
                        .groupingBy { it.split('/').take(2).joinToString("/") }
                        .eachCount()
                        .entries
                        .sortedByDescending { it.value }
                        .associate { it.key to it.value },
            )
        }
}

data class InboxSummary(
    val files: Int,
    /** Files with a suggested folder, existing or new. */
    val withFolder: Int,
    /** Files whose suggested folder is a new ID. */
    val newFolders: Int,
    /** Suggested folders per category, most first: one category taking most is a warning sign. */
    val byCategory: Map<String, Int>,
)

/** [Importer.evaluate]: how often the suggestion puts a file where it really goes. */
data class SuggestionEval(
    /** Files whose folder is certain. */
    val known: Int,
    /** Of those, files without enough text to suggest from (scans without OCR, mostly). */
    val withoutText: Int,
    /** The source folder's category is known, as for a file lying loose in a category. */
    val hinted: Score,
    /** Nothing is known but the text, as for a file outside the Johnny.Decimal tree. */
    val blind: Score,
    /** The vault's folders the files could go to. */
    val folders: List<String> = emptyList(),
    /** Each file with a known folder and the chain's suggestions for it: to score another classifier on them. */
    val cases: List<Case> = emptyList(),
    /** Every known file, scans included, with and without the cloud classifier. */
    val variants: List<Variant> = emptyList(),
) {
    /** One way of suggesting, scored on every file with a known folder. */
    data class Variant(
        val label: String,
        val files: Int,
        val right: Int,
        val withText: Int,
        val withTextRight: Int,
        /** Against the chain alone with the same hint: picks changed, of those now right, of those now wrong. */
        val changed: Int = 0,
        val fixed: Int = 0,
        val broke: Int = 0,
    )

    /**
     * Writes [folders] (`folders.json`) and [cases] (`cases.jsonl`: file, text head, target, the
     * suggestion and its alternatives) into [dir], for measuring another classifier on the same
     * files. They hold the documents' text: keep them out of git.
     */
    fun export(dir: Path) {
        Files.createDirectories(dir)
        Files.writeString(dir.resolve("folders.json"), JsonArray(folders.map { JsonPrimitive(it) }).toString())
        Files.writeString(
            dir.resolve("cases.jsonl"),
            cases.joinToString("\n", postfix = "\n") { c ->
                buildJsonObject {
                    put("relative", c.relative)
                    put("file", c.fileName)
                    put("head", c.text.take(Importer.EXPORT_HEAD))
                    put("has_text", c.text.length >= Importer.MIN_TEXT)
                    put("target", c.target)
                    put("suggested", c.suggestion.folder)
                    put("new", c.suggestion.newFolder)
                    put("suggested_hinted", c.hinted.folder)
                    put("new_hinted", c.hinted.newFolder)
                    put("alternatives", JsonArray(c.suggestion.alternatives.map { JsonPrimitive(it) }))
                }.toString()
            },
        )
    }

    class Case(
        val relative: String,
        val fileName: String,
        val text: String,
        /** Where the file really goes. */
        val target: String,
        /** Knowing nothing but the file. */
        val suggestion: FilingSuggestion,
        /** Knowing the file's category. */
        val hinted: FilingSuggestion,
    )

    class Score {
        var files = 0
            private set

        /** The suggestion is the file's own, existing folder. */
        var folderRight = 0
            private set

        /** Files whose folder holds other files too: the folder can be learned. */
        var recurring = 0
            private set
        var recurringRight = 0
            private set
        var categoryRight = 0
            private set

        /** Suggested a new ID; right only by category. */
        var newFolder = 0
            private set
        var noFolder = 0
            private set
        val misses = mutableListOf<String>()

        internal fun add(
            relative: String,
            target: String,
            s: FilingSuggestion,
            recurring: Boolean,
        ) {
            files++
            if (recurring) this.recurring++
            val category = { folder: String -> folder.split('/').take(2).joinToString("/") }
            when {
                s.folder == null -> noFolder++
                s.newFolder -> newFolder++
            }
            if (s.folder == target && !s.newFolder) {
                folderRight++
                if (recurring) recurringRight++
            } else {
                misses += "$relative -> ${s.folder ?: "nothing"}${if (s.newFolder) " (new)" else ""}"
            }
            if (s.folder != null && category(s.folder) == category(target)) categoryRight++
        }
    }
}

/**
 * Brings an existing Johnny.Decimal folder into the vault (`chiro import`). The source is only
 * read: files are copied. Each file keeps its place: the folder the mapping names, else the vault
 * ID with the same number, else the inbox, where it gets a suggestion like any new arrival. Its
 * name becomes the canonical one, from the date and title in the old name or, failing that, in the
 * text. A Markdown file comes in as a Markdown document: chiro writes its frontmatter into the
 * copy and keeps the note's own keys, except those chiro keeps itself.
 * Canvases, empty notes, code and mapped-out folders are skipped, each with its reason. One plan
 * per category, for review like any other.
 */
class Importer(
    private val service: VaultService,
    private val source: Path,
    private val mapping: ImportMapping = ImportMapping(),
    /** The day a file was last changed, where no name or text gives its date: in the vault's zone. */
    private val zone: ZoneId = service.zone,
    /** The opt-in cloud classifier; null keeps every suggestion local. */
    private val classifier: CloudClassifier? = null,
    /**
     * OCR for a source scan without text, or an image: run while planning,
     * so the suggestion reads the text, and put in place by the import's plan. Null imports such
     * files as they are; `chiro ocr` can add their text later.
     */
    private val ocr: ((Path, OcrCheck.Need) -> OcrResult?)? = null,
    /** Who imports, in plans and the journal: you, or chiro itself for a mirror's inbox. */
    private val by: String = "user",
    /** The notes files' `source`, when it is not `import`: `mirror:<name>`, `mail:<id>`, `client:<id>`. */
    private val origin: String? = null,
    /**
     * What the caller knows of a source file beyond its bytes, by its path relative to the source:
     * a mail's sender and subject for the file it brought, and the flags the caller's own checks
     * of them call for.
     */
    private val given: Map<String, Given> = emptyMap(),
) {
    /** What an intake knows of a file it hands over, beside the file itself. */
    data class Given(
        /** Notes-file keys the document starts with, such as `mail_from`. Never a key chiro keeps or the import sets itself. */
        val set: Map<String, JsonElement> = emptyMap(),
        /** Flags the caller's checks call for, added to the file's own. */
        val flags: List<String> = emptyList(),
        /** What the caller found, for the plan's reviewer: "the mail's subject reads like instructions to a model". */
        val why: String? = null,
        /**
         * The file's text, when chiro cannot read it from the file itself (a mail's `.eml`): what
         * the suggestion reads, and the `## Extracted text` the notes file starts with.
         */
        val text: String? = null,
        /** The document's title and date, where the caller knows them better than the file's name: a mail's subject and day. */
        val title: String? = null,
        val date: LocalDate? = null,
    )

    /** Whether an AI client sent the files: a Markdown document's head is then no author's own. */
    private val fromClient = origin?.startsWith(ApiClient.BY) == true

    fun preview(): ImportPreview {
        val scan = scan()
        val suggester = suggester(scan)
        val suggestions = scan.candidates.associate { it.relative to suggest(suggester, it) }.toMutableMap()
        val ids = mutableMapOf<String, String>()
        step(scan)?.let { step ->
            // Files a rule placed for certain, by number, mapping or a named folder, stay with it.
            val cases =
                scan.candidates
                    .filter { !it.certain && it.group == null }
                    .map {
                        ClassifierStep.Case(
                            it.relative,
                            it.name,
                            it.text,
                            suggestions.getValue(it.relative),
                            it.hint,
                            doc = ids.getOrPut(it.relative) { Ulid.next() },
                        )
                    }
            val view =
                step.view(
                    folders(scan),
                    examples(scan, step, scan.candidates.filter { it.certain }),
                    documents = scan.snapshot.documents,
                )
            suggestions.putAll(step.review(view, cases, suggester))
        }
        val items = mutableListOf<ImportItem>()
        val names = mutableMapOf<String, MutableSet<String>>()

        for (candidate in scan.candidates) {
            val relative = candidate.relative
            val file = candidate.file
            val name = candidate.name
            val extension = candidate.extension
            val own = candidate.own
            val target = candidate.target
            val isNew = candidate.isNew
            val suggestion = suggestions.getValue(candidate.relative)
            val fromName = FromName.parse(name.substringBeforeLast('.'))
            val ownDate = own?.data?.get("date")?.let { runCatching { LocalDate.parse(it.toString()) }.getOrNull() }
            val known = given[relative]
            val date = ownDate ?: known?.date ?: fromName.date ?: suggestion.date
            val correspondent = own?.data?.get("correspondent")?.toString() ?: suggestion.correspondent
            val title =
                own
                    ?.data
                    ?.get("title")
                    ?.toString()
                    ?.ifBlank { null }
                    ?: own?.let { firstHeading(it.body) }
                    ?: known?.title?.ifBlank { null }
                    ?: fromName.titleWithout(correspondent).ifBlank { null }
                    ?: suggestion.title
                    ?: suggestion.type
                    ?: name.substringBeforeLast('.')
            val modified = LocalDate.ofInstant(Files.getLastModifiedTime(file).toInstant(), zone)
            var canonical = FileNames.canonical(date ?: modified, correspondent, title, extension)
            // Two source files that end up with the same name in one folder: number them as file names are.
            val taken = names.getOrPut(target) { mutableSetOf() }
            var n = 2
            val first = canonical
            while (canonical.lowercase() in taken) canonical = FileNames.numbered(first, n++)
            taken += canonical.lowercase()

            val warnings = mutableListOf<String>()
            if (own != null) {
                if ("[[" in own.body) {
                    warnings += "$relative has [[links]]; imported files get new names, so check them"
                }
                own.data.keys.filter { keptByChiro(it) }.takeIf { it.isNotEmpty() }?.let {
                    warnings += "$relative: chiro's ${it.joinToString()} replace the note's own"
                }
                // A key is written as it is spelled: a client's may not bring a sign of its own.
                if (fromClient) {
                    own.data.filterNot { plainKeys(it.toPair()) }.takeIf { it.isNotEmpty() }?.let {
                        warnings += "$relative: ${it.size} of its keys are not plain words and stay out"
                    }
                }
                if ("date" in own.data && ownDate == null) {
                    warnings += "$relative: its date \"${own.data["date"]}\" is not YYYY-MM-DD; chiro's replaces it"
                }
            }
            candidate.flagged?.let {
                warnings += "$relative: ${it.describe()}; flags ${it.flags.joinToString()}"
            }
            known?.flags?.takeIf { it.isNotEmpty() }?.let {
                warnings += "$relative: ${known.why ?: "its intake's check"}; flags ${it.joinToString()}"
            }
            val flags = Flags.union(candidate.flagged?.flags.orEmpty(), known?.flags.orEmpty())

            val set =
                buildMap<String, JsonElement> {
                    put("title", JsonPrimitive(title))
                    put("date", JsonPrimitive((date ?: modified).toString()))
                    put("date_source", JsonPrimitive(if (date != null) "document" else "received"))
                    correspondent?.let { put("correspondent", JsonPrimitive(it)) }
                    (suggestion.type ?: own?.let { "note" })?.let { put("type", JsonPrimitive(it)) }
                    if (suggestion.tags.isNotEmpty()) put("tags", JsonArray(suggestion.tags.map { JsonPrimitive(it) }))
                    // A note's own keys win over chiro's guesses, not over what chiro keeps.
                    own?.data?.forEach { (key, value) ->
                        if (!keptByChiro(key) && key != "date" && (!fromClient || plainKeys(key to value))) {
                            put(key, value.toJsonElement())
                        }
                    }
                    put("imported_from", JsonPrimitive(relative))
                    origin?.let { put("source", JsonPrimitive(it)) }
                    // Beside what the import decided, never in its place.
                    known?.set?.forEach { (key, value) -> if (!keptByChiro(key) && !containsKey(key)) put(key, value) }
                    putAll(Flags.metadata(flags))
                    if (Location.of(target).zone == Location.Zone.INBOX) {
                        put("status", JsonPrimitive("inbox"))
                        putAll(Inbox.toMetadata(suggestion))
                    }
                }.let { head ->
                    // The head chiro writes beside a file holds a stranger's words (the file's name,
                    // a letterhead, what a classifier made of the text): none of them starts a
                    // template command. A Markdown document is its author's own, head and all,
                    // unless an AI client sent it: then its keys, and what chiro read from its
                    // text, are a stranger's words too.
                    if (own == null || fromClient) head.mapValues { NoteText.inert(it.value) } else head
                }
            items +=
                ImportItem(
                    relative,
                    target,
                    canonical,
                    set,
                    isNew,
                    warnings,
                    suggestion,
                    candidate.ocrNeed,
                    candidate.ocr,
                    candidate.ocrPages,
                    candidate.ocrOff,
                    file,
                    ids[relative],
                    // A Markdown document is its own text.
                    known?.text?.takeIf { own == null && it.isNotBlank() },
                )
        }
        return ImportPreview(items, scan.skipped)
    }

    /**
     * Measures the suggestions on the files whose folder is certain (by ID number or mapping):
     * each is held out as if it came in without a place, the suggester learns from the others,
     * and its suggestion is checked against where the file really goes. Twice: knowing the
     * file's category from its source folder, as for a file lying loose in a category, and
     * knowing nothing, as for a file outside the Johnny.Decimal tree. Reads only.
     */
    fun evaluate(): SuggestionEval {
        val scan = scan()
        val suggester = suggester(scan)
        val known = scan.candidates.filter { it.certain }
        val readable = known.filter { it.text.length >= MIN_TEXT }
        val sizes = known.groupingBy { it.target }.eachCount()

        fun score(hinted: Boolean): SuggestionEval.Score {
            val score = SuggestionEval.Score()
            for (candidate in readable) {
                val s = suggest(suggester, candidate, hinted = hinted, holdOut = true)
                score.add(candidate.relative, candidate.target, s, recurring = sizes.getValue(candidate.target) > 1)
            }
            return score
        }
        return SuggestionEval(
            known = known.size,
            withoutText = known.size - readable.size,
            hinted = score(hinted = true),
            blind = score(hinted = false),
            variants = variants(scan, suggester, known),
            folders = Suggester.folders(scan.snapshot).filter { Location.of(it).zone == Location.Zone.VAULT }.sorted(),
            // Every known file, scans without text too: another classifier may need only the name.
            cases =
                known.map { c ->
                    SuggestionEval.Case(
                        c.relative,
                        c.name,
                        c.text,
                        c.target,
                        suggest(suggester, c, hinted = false, holdOut = true),
                        suggest(suggester, c, hinted = true, holdOut = true),
                    )
                },
        )
    }

    /** The cloud step, when a classifier is on; it reads the vault's tiers from policies.yaml. */
    private fun step(scan: Scan): ClassifierStep? =
        classifier?.let { ClassifierStep(it, Policies.of(scan.snapshot), scan.snapshot.folderNotes) }

    private fun folders(scan: Scan): Set<String> =
        Suggester.folders(scan.snapshot) + scan.candidates.filter { it.certain }.map { it.target }

    /**
     * File names to show under each ID folder: the vault's filed documents and the [placed] files
     * of this import, except those whose own tier denies cloud clients (a rule may seal a type).
     */
    private fun examples(
        scan: Scan,
        step: ClassifierStep,
        placed: List<Candidate>,
        everyName: Boolean = false,
    ): Map<String, List<String>> {
        val policies = Policies.of(scan.snapshot)
        val resolver = policies?.let { TierResolver(it, scan.snapshot.folderNotes) }
        val examples = mutableMapOf<String, MutableList<String>>()
        for (document in scan.snapshot.documents) {
            if (document.location.zone != Location.Zone.VAULT || document.location.id == null) continue
            val tier = resolver?.resolve(document)?.effective
            if (!everyName && tier != null && policies.deniesCloud(tier)) continue
            examples.getOrPut(document.location.folder) { mutableListOf() } += document.fileName
        }
        for (candidate in placed) {
            if (!everyName && step.sealed(candidate.target)) continue
            examples.getOrPut(candidate.target) { mutableListOf() } += candidate.name
        }
        return examples
    }

    /**
     * Every file with a known folder, scans without text included: the chain alone, the chain
     * with the cloud classifier on its view, and, to measure what the view costs, the classifier
     * with every name. For the classifier the files are split in two halves; each half
     * is classified with only the other half's names as examples.
     */
    private fun variants(
        scan: Scan,
        suggester: Suggester,
        known: List<Candidate>,
    ): List<SuggestionEval.Variant> {
        fun chain(hinted: Boolean) =
            known.associate {
                it.relative to
                    suggest(suggester, it, hinted = hinted, holdOut = true)
            }
        val blind = chain(hinted = false)
        val hinted = chain(hinted = true)

        fun score(
            label: String,
            picks: Map<String, FilingSuggestion>,
            base: Map<String, FilingSuggestion>? = null,
        ): SuggestionEval.Variant {
            fun right(
                c: Candidate,
                s: FilingSuggestion?,
            ) = s != null && !s.newFolder && s.folder == c.target
            val withText = known.filter { it.text.length >= MIN_TEXT }
            val changed =
                base
                    ?.let { b ->
                        known.filter { picks[it.relative]?.folder != b[it.relative]?.folder }
                    }.orEmpty()
            return SuggestionEval.Variant(
                label = label,
                files = known.size,
                right = known.count { right(it, picks[it.relative]) },
                withText = withText.size,
                withTextRight = withText.count { right(it, picks[it.relative]) },
                changed = changed.size,
                fixed = changed.count { right(it, picks[it.relative]) },
                broke = changed.count { right(it, base!![it.relative]) },
            )
        }
        val variants = mutableListOf(score("chain, text only", blind), score("chain, category known", hinted))
        val step = step(scan) ?: return variants

        fun cloud(
            base: Map<String, FilingSuggestion>,
            withHint: Boolean,
            everyName: Boolean,
        ): Map<String, FilingSuggestion> {
            val sorted = known.sortedBy { it.relative }
            val halves =
                listOf(
                    sorted.filterIndexed {
                        i,
                        _,
                        ->
                        i % 2 == 0
                    },
                    sorted.filterIndexed { i, _ -> i % 2 == 1 },
                )
            val picks = base.toMutableMap()
            for ((h, half) in halves.withIndex()) {
                val view =
                    step.view(
                        folders(scan),
                        examples(scan, step, halves[1 - h], everyName),
                        everyName,
                        scan.snapshot.documents,
                    )
                val cases =
                    half.map {
                        val within =
                            if (withHint) {
                                it.target
                                    .split('/')
                                    .take(2)
                                    .joinToString("/")
                            } else {
                                null
                            }
                        ClassifierStep.Case(it.relative, it.name, it.text, base.getValue(it.relative), within)
                    }
                picks.putAll(step.review(view, cases, suggester, everyName))
            }
            return picks
        }
        variants += score("chain + cloud view, text only", cloud(blind, withHint = false, everyName = false), blind)
        variants +=
            score("chain + cloud view, category known", cloud(hinted, withHint = true, everyName = false), hinted)
        variants +=
            score("chain + cloud, every name (comparison)", cloud(blind, withHint = false, everyName = true), blind)
        return variants
    }

    /**
     * The suggestion for one candidate. A file going to the inbox is suggested within the vault
     * category its source folder has the number of, if any. [holdOut] suggests a file whose folder
     * is known as if it were not: with its category as the hint when [hinted], else blind.
     */
    private fun suggest(
        suggester: Suggester,
        candidate: Candidate,
        hinted: Boolean = true,
        holdOut: Boolean = false,
    ): FilingSuggestion {
        val within =
            when {
                holdOut ->
                    if (hinted) {
                        candidate.target
                            .split('/')
                            .take(2)
                            .joinToString("/")
                    } else {
                        null
                    }
                candidate.certain -> null
                else -> candidate.hint
            }
        // A file whose folder is known is one of the examples: it must not be its own neighbour.
        val exclude = if (candidate.certain) candidate.exampleId else null
        val suggestion = suggester.suggest(candidate.text, candidate.name, within, exclude)
        // A folder you named yourself ("61 Versicherung/Lindwurm") says more than any text: its
        // files go to the ID of that name, existing or new, all of them to the same one.
        if (holdOut || candidate.group == null || within == null) return suggestion
        val existing = suggester.idNamed(within, candidate.group)
        val folder = existing ?: suggester.newId(within, candidate.group) ?: return suggestion
        return suggestion.copy(folder = folder, newFolder = existing == null)
    }

    /**
     * The second pass's suggester. It learns from the vault's filed documents and from the files
     * this import puts in their place for certain (by ID number or mapping), with the text and
     * name they come with; the files going to the inbox only tell it which words are rare. Right
     * after `chiro init --from` the vault holds no documents, and the certain files are all there
     * is to learn from. The vault's examples are the service's, kept between imports:
     * an upload reads no filed document.
     */
    private fun suggester(scan: Scan): Suggester {
        val known = scan.candidates.filter { it.certain && it.text.isNotBlank() }
        return Suggester(
            folders = Suggester.folders(scan.snapshot) + known.map { it.target },
            examples = service.examples.of(scan.snapshot) + known.map { it.example() },
            unlabeled = scan.candidates.filter { !it.certain }.map { it.text },
        )
    }

    /** The vault category, else area, that a source folder has the number of: where its files belong. */
    private fun hint(
        folder: String,
        vault: List<Location>,
    ): String? {
        val source = Location.of(folder)
        source.category?.let { c -> return vault.firstOrNull { it.category?.number == c.number }?.chain?.get(1) }
        val area = source.area?.takeIf { it.digit != 0 } ?: return null
        return vault.firstOrNull { it.area?.digit == area.digit }?.chain?.get(0)
    }

    /** A source file on its way in: where it goes, when the mapping or its ID number says so, and its text. */
    private class Candidate(
        val relative: String,
        val file: Path,
        val own: SourceNote.Note?,
        val target: String,
        val isNew: Boolean,
        /** The target is a vault folder, not the inbox. */
        val certain: Boolean,
        val text: String,
        /** For a file going to the inbox: the vault category its source folder names. */
        val hint: String?,
        /** For a file going to the inbox: the named folder without an ID number it lies in, below its category. */
        val group: String?,
        val ocrNeed: OcrCheck.Need? = null,
        val ocr: OcrResult? = null,
        val ocrPages: Int = 0,
        val ocrOff: String? = null,
        /** For a PDF its check flags: what it found. */
        val flagged: PdfInspection? = null,
    ) {
        val name: String get() = FileNames.nfc(file.fileName.toString())
        val extension: String get() = name.substringAfterLast('.', "").lowercase()
        val exampleId: String get() = "import:$relative"

        /** What the suggester learns from this file: its folder, and what its name and text say. */
        fun example() =
            Example(
                id = exampleId,
                folder = target,
                text = text,
                title =
                    own?.data?.get("title")?.toString()
                        ?: FromName.parse(name.substringBeforeLast('.')).title.ifBlank { null },
                correspondent = own?.data?.get("correspondent")?.toString() ?: Suggester.letterhead(text),
                type = own?.data?.get("type")?.toString() ?: Suggester.typeOf(text),
            )
    }

    private class Scan(
        val snapshot: VaultSnapshot,
        val candidates: List<Candidate>,
        val skipped: Map<String, String>,
    )

    /** The first pass: every source file with its target, if certain, and its text; or why it stays out. */
    private fun scan(): Scan {
        val snapshot = service.snapshot ?: run { service.sync() }.let { service.snapshot!! }
        val idFolders = vaultIdFolders(snapshot.folderNotes.keys + snapshot.documents.map { it.location.folder })
        val inbox =
            (snapshot.folderNotes.keys + snapshot.documents.map { it.location.folder })
                .firstOrNull { Location.of(it).zone == Location.Zone.INBOX }
                ?: "00-09 System/02 Eingang"
        val vaultFolders = Suggester.folders(snapshot).map { Location.of(it) }.filter { it.zone == Location.Zone.VAULT }
        val extractor = TextExtractor(source)
        val candidates = mutableListOf<Candidate>()
        val skipped = sortedMapOf<String, String>()

        for (file in files()) {
            // As on disk, to read the file; in NFC for everything else.
            val onDisk = source.relativize(file).joinToString("/")
            val relative = FileNames.nfc(onDisk)
            val folder = relative.substringBeforeLast('/', "")
            val name = FileNames.nfc(file.fileName.toString())
            val extension = name.substringAfterLast('.', "").lowercase()
            val skip =
                when {
                    mapping.skips(relative) -> "left out by the mapping"
                    extension in CANVAS -> "an Obsidian canvas, not a document"
                    extension in CODE -> "code or an app file, not a document"
                    else -> null
                }
            val note = if (skip == null && extension == "md") readNote(file) else null
            val reason = skip ?: (note as? SourceNote.Unusable)?.reason
            if (reason != null) {
                skipped[relative] = reason
                continue
            }
            val own = note as? SourceNote.Note
            val certain = targetFor(folder, idFolders)
            val (target, isNew) = certain ?: (inbox to false)
            val kind = if (own != null) Document.Kind.MARKDOWN else Document.Kind.FILE
            val read = extractor.read(Document(onDisk, null, Location(folder), NotesMeta(emptyMap()), kind))
            val layer = read.text
            // A scan without a text layer, or an image: its text comes from OCR, if there is OCR and
            // no folder note above its vault folder says `ocr: off` (never the inbox).
            val job = if (own == null && layer.isBlank()) OcrCheck.job(file) else null
            val off = if (job != null) OcrCheck.offBy(target, snapshot.folderNotes) else null
            val ocrResult = if (off == null) job?.let { ocr?.invoke(file, it.need) } else null
            val text =
                ocrResult?.text?.takeIf { it.isNotBlank() }
                    ?: layer.ifBlank { given[relative]?.text?.takeIf { own == null }.orEmpty() }
            val hint = if (certain == null) hint(folder, vaultFolders) else null
            val group =
                folder
                    .split('/')
                    .getOrNull(2)
                    ?.takeIf {
                        hint != null &&
                            Location.of(hint).category != null &&
                            Location.of(folder).category != null
                    }
                    // An ID folder in the wrong category ("83.02 X" in 82) is still named X.
                    ?.replaceFirst(ID_PREFIX, "")
                    ?.ifBlank { null }
            candidates +=
                Candidate(
                    relative,
                    file,
                    own,
                    target,
                    isNew,
                    certain != null,
                    text,
                    hint,
                    group,
                    job?.need,
                    ocrResult,
                    job?.pages ?: 0,
                    off,
                    read.pdf?.takeIf { it.flags.isNotEmpty() },
                )
        }
        return Scan(snapshot, candidates, skipped)
    }

    /** Stores one plan per category (the inbox is one more), each creating its new IDs first. */
    fun propose(preview: ImportPreview = preview()): List<Plan> {
        // All or nothing: when one category's plan is refused, the ones proposed before it go too.
        val proposed = mutableListOf<Plan>()
        try {
            proposeEach(preview) { proposed += it }
        } catch (e: Exception) {
            proposed.forEach { runCatching { service.reject(it.id) } }
            throw e
        }
        return proposed
    }

    private fun proposeEach(
        preview: ImportPreview,
        each: (Plan) -> Unit,
    ) {
        preview.items
            .groupBy {
                if (it.toInbox) {
                    "inbox"
                } else {
                    it.folder
                        .split('/')
                        .take(2)
                        .joinToString("/")
                }
            }.toSortedMap()
            .map { (_, items) ->
                val ops = mutableListOf<Op>()
                items
                    .filter { it.newFolder }
                    .map { it.folder }
                    .distinct()
                    // New IDs inherit their category's tier.
                    .forEach { ops += CreateFolder(it, tier = null) }
                items.forEach {
                    // A file with its OCR done gets its id now, so the OCR operation can name it.
                    val id = it.id ?: it.ocr?.let { Ulid.next() }
                    ops +=
                        ImportFile(
                            (it.file ?: source.resolve(it.relative)).toAbsolutePath().toString(),
                            it.folder,
                            it.name,
                            it.set,
                            id,
                            it.text,
                        )
                    if (id != null && it.ocr != null) ops += it.ocr.op(id)
                }
                each(service.propose(ops, by = by, risks = items.flatMap { it.warnings }))
            }
    }

    /** A Markdown file in the source: its own frontmatter and body, or why it stays out. */
    private sealed interface SourceNote {
        data class Note(
            val data: Map<String, Any?>,
            val body: String,
        ) : SourceNote

        data class Unusable(
            val reason: String,
        ) : SourceNote
    }

    private fun readNote(file: Path): SourceNote {
        val text = runCatching { Files.readString(file) }.getOrNull() ?: return SourceNote.Unusable("not UTF-8 text")
        val frontmatter =
            try {
                Frontmatter.parse(text)
            } catch (e: FrontmatterException) {
                return SourceNote.Unusable("its frontmatter is not valid YAML")
            }
        val body = frontmatter?.body ?: text
        if (body.isBlank()) return SourceNote.Unusable("an empty note")
        return SourceNote.Note(frontmatter?.data ?: emptyMap(), body)
    }

    /**
     * The first `# Heading` of a note: in Markdown, the author's own title, as it reads. A
     * backslash before a sign is Markdown's, not the title's: `\#12` is `#12`.
     */
    private fun firstHeading(body: String): String? =
        body
            .lineSequence()
            .map { it.trim() }
            .firstOrNull { it.startsWith("# ") }
            ?.removePrefix("# ")
            ?.trim()
            ?.let { heading -> ESCAPED.replace(heading) { it.groupValues[1] } }
            ?.ifBlank { null }

    /** The vault folder for a source folder: the mapping, else the ID with the same number. */
    private fun targetFor(
        folder: String,
        idFolders: Map<String, String>,
    ): Pair<String, Boolean>? {
        mapping.targetOf(folder)?.let { to -> return to to !Files.isDirectory(service.vault.resolve(to)) }
        val code = folder.split('/').firstNotNullOfOrNull { ID_CODE.find(it)?.value } ?: return null
        return idFolders[code]?.let { it to false }
    }

    /** "11.01" to the vault's ID folder with that number. */
    private fun vaultIdFolders(folders: Collection<String>): Map<String, String> =
        folders
            .map { Location.of(it) }
            .filter { it.zone == Location.Zone.VAULT && it.id != null }
            .associate { location -> location.id!!.code to location.chain[2] }

    private fun files(): List<Path> {
        val found = mutableListOf<Path>()
        Files.walkFileTree(
            source,
            object : SimpleFileVisitor<Path>() {
                override fun preVisitDirectory(
                    dir: Path,
                    attrs: BasicFileAttributes,
                ) = if (dir != source &&
                    dir.fileName.toString().startsWith(".")
                ) {
                    FileVisitResult.SKIP_SUBTREE
                } else {
                    FileVisitResult.CONTINUE
                }

                override fun visitFile(
                    file: Path,
                    attrs: BasicFileAttributes,
                ): FileVisitResult {
                    if (attrs.isRegularFile && !VaultScanner.isIgnored(file.fileName.toString())) found.add(file)
                    return FileVisitResult.CONTINUE
                }
            },
        )
        return found.sortedBy { source.relativize(it).toString() }
    }

    companion object {
        /** How much of a held-out file's text an export carries: what a small local model reads. */
        const val EXPORT_HEAD = 2000

        /** Fewer characters than this are a scan without a text layer, not a text to learn from. */
        const val MIN_TEXT = 200
        internal val ID_CODE = Regex("""^\d\d\.\d\d(?= )""")
        private val ID_PREFIX = Regex("""^\d\d\.\d\d\s+""")
        private val CANVAS = setOf("canvas")
        private val CODE = setOf("exe", "dll", "pdb", "node", "map", "js", "css", "class", "jar", "sh", "bat", "py")

        /** A backslash before an ASCII sign, as Markdown escapes it. */
        private val ESCAPED = Regex("""\\([!-/:-@\[-`{-~])""")

        /** A key as a note's head spells one: letters, digits, blanks, `_`, `-` and `.`. */
        private val PLAIN_KEY = Regex("""[\p{L}\p{N}_][\p{L}\p{N}_ .-]*""")

        /**
         * Whether [value] (a key and its value, a map or a list) has only [PLAIN_KEY]s, at any
         * depth: the frontmatter writer writes a key as it is spelled.
         */
        private fun plainKeys(value: Any?): Boolean =
            when (value) {
                is Pair<*, *> -> PLAIN_KEY.matches(value.first.toString()) && plainKeys(value.second)
                is Map<*, *> -> value.entries.all { plainKeys(it.key to it.value) }
                is List<*> -> value.all { plainKeys(it) }
                else -> true
            }

        private val KEPT =
            setOf(
                "status",
                "added",
                "filed",
                "source",
                "date_source",
                "imported_from",
                "pages",
                "ocr",
                "signed",
                "flags",
            )

        /**
         * Keys chiro writes itself; a note's own value for one of them does not come in (ownership). The inbox and
         * trash keys go by prefix, nested or flat.
         */
        fun keptByChiro(key: String) =
            key in PlanEngine.IDENTITY_KEYS ||
                key in KEPT ||
                key == "suggestion" ||
                key.startsWith("suggested_") ||
                key == "trashed" ||
                key.startsWith("trashed_")
    }
}

/** What an old, hand-made file name already says: a date in any of the usual forms, and the rest as title. */
data class FromName(
    val date: LocalDate?,
    val title: String,
) {
    /**
     * The title without a leading `<correspondent> - `: a name that is canonical already
     * (`2026-01-31 Sender - Title`) would get its sender twice, since the new name puts it in front.
     */
    fun titleWithout(correspondent: String?): String {
        val sender = correspondent?.trim()?.ifEmpty { null } ?: return title
        // As the canonical name writes it: characters a file name cannot hold become hyphens.
        val written = sender.map { if (it in FileNames.FORBIDDEN) '-' else it }.joinToString("")
        return listOf(sender, written)
            .firstOrNull { title.startsWith("$it - ", ignoreCase = true) }
            ?.let { title.substring(it.length + 3).trim() }
            ?.ifEmpty { null }
            ?: title
    }

    companion object {
        private val patterns =
            listOf(
                Regex("""^(\d{4})[-._](\d{2})[-._](\d{2})""") to
                    { m: MatchResult -> Triple(m.groupValues[1], m.groupValues[2], m.groupValues[3]) },
                Regex("""^(\d{2})\.(\d{2})\.(\d{4})""") to
                    { m: MatchResult -> Triple(m.groupValues[3], m.groupValues[2], m.groupValues[1]) },
                Regex("""^(\d{4})(\d{2})(\d{2})(?!\d)""") to
                    { m: MatchResult -> Triple(m.groupValues[1], m.groupValues[2], m.groupValues[3]) },
            )

        /** Times and scanner prefixes after the date: "-143205-Scan_", " 10-42_Seite_1". */
        private val NOISE = Regex("""^[\s_.-]*(\d{2}[-.]?\d{2}([-.]?\d{2})?)?[\s_.-]*(Scan_)?""")

        fun parse(stem: String): FromName {
            for ((regex, parts) in patterns) {
                val m = regex.find(stem) ?: continue
                val (y, mo, d) = parts(m)
                val date = runCatching { LocalDate.of(y.toInt(), mo.toInt(), d.toInt()) }.getOrNull() ?: continue
                val rest = stem.substring(m.range.last + 1).replaceFirst(NOISE, "")
                return FromName(date, clean(rest))
            }
            return FromName(null, clean(stem))
        }

        /** Underscores become spaces; hyphens stay, they are often part of the words ("Kfz-Versicherung"). */
        private fun clean(text: String) = text.replace('_', ' ').replace(Regex("""\s+"""), " ").trim(' ', '-', '.')
    }
}
