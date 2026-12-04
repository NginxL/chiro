package chiro.core.intake

import chiro.core.classify.ClassifierStep
import chiro.core.classify.CloudClassifier
import chiro.core.journal.JournalEvent
import chiro.core.plan.Adopt
import chiro.core.plan.CreateFolder
import chiro.core.plan.Move
import chiro.core.plan.Op
import chiro.core.plan.Plan
import chiro.core.plan.PlanRejected
import chiro.core.plan.Rename
import chiro.core.plan.SetMetadata
import chiro.core.policy.Policies
import chiro.core.policy.TierResolver
import chiro.core.service.VaultService
import chiro.core.text.NoteText
import chiro.core.text.TextExtractor
import chiro.core.util.Ulid
import chiro.core.vault.Document
import chiro.core.vault.FileNames
import chiro.core.vault.Flags
import chiro.core.vault.JohnnyDecimal
import chiro.core.vault.Location
import chiro.core.vault.NotesMeta
import chiro.core.vault.VaultSnapshot
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import java.nio.file.Files
import java.time.LocalDate

/** What you accept, or fix, when filing a document from the inbox. */
data class Filing(
    val folder: String,
    val title: String,
    val date: LocalDate,
    val correspondent: String? = null,
    val type: String? = null,
    val tags: List<String> = emptyList(),
    /** The ID folder does not exist yet: create it. */
    val createFolder: Boolean = false,
    /** The new ID folder's own `tier`; null lets it inherit from its category and area. */
    val folderTier: String? = null,
    /**
     * Where [date] comes from: `document`, the document's own date (chiro read it,
     * or you gave it), or `received`, the day it came in.
     */
    val dateSource: String = "document",
)

/**
 * The inbox. [intake] gives every new file in `00-09 System/02 …` a notes file
 * with `status: inbox` and chiro's suggestion; [file] turns your accepted (or fixed) suggestion
 * into one plan: create the ID if needed, move, rename to the canonical name, set the metadata
 * and clear the inbox state. Both are plans like any other: journalled and undoable.
 */
class Inbox(
    private val service: VaultService,
    /** The opt-in cloud classifier; null keeps every suggestion local. */
    private val classifier: CloudClassifier? = null,
) {
    /**
     * Adopts the inbox's new files. Runs as `chiro` and applies at once: it only adds notes files
     * to the inbox. A PDF's notes file gets the `flags` its check calls for. With a [classifier], the rules' and
     * neighbours' suggestions go through the
     * cloud step on the classifier view.
     */
    fun intake(): List<JournalEvent> {
        val snapshot = service.snapshot ?: run { service.sync() }.let { service.snapshot!! }
        val fresh =
            snapshot.documents.filter {
                it.location.zone == Location.Zone.INBOX &&
                    it.kind == Document.Kind.FILE &&
                    it.notesPath == null
            }
        if (fresh.isEmpty()) return emptyList()
        val suggester = Suggester(Suggester.folders(snapshot), service.examples.of(snapshot))
        val extractor = TextExtractor(service.vault)
        // One read per file: its text, and for a PDF the flags its check calls for.
        val reads = fresh.associate { it.path to extractor.read(it) }
        val texts = reads.mapValues { it.value.text }
        val suggestions =
            fresh
                .associate {
                    it.path to
                        suggester.suggest(
                            texts.getValue(it.path),
                            it.fileName,
                        )
                }.toMutableMap()
        // Ids now, not when the plan is made: the cloud classifier's audit record names the documents.
        val ids = fresh.associate { it.path to Ulid.next() }
        val cases =
            fresh.map {
                ClassifierStep.Case(
                    it.path,
                    it.fileName,
                    texts.getValue(it.path),
                    suggestions.getValue(it.path),
                    doc = ids.getValue(it.path),
                )
            }
        suggestions.putAll(review(snapshot, suggester, cases))
        val ops =
            fresh.map { document ->
                Adopt(
                    document.path,
                    set =
                        mapOf("status" to JsonPrimitive("inbox")) +
                            Flags.metadata(reads.getValue(document.path).flags) +
                            toMetadata(suggestions.getValue(document.path)),
                    id = ids.getValue(document.path),
                )
            }
        val plan = service.propose(ops, by = "chiro")
        return service.apply(plan.id)
    }

    /**
     * The suggestions the cloud classifier changes among [cases], by key; none without one. For
     * [intake], and for OCR, which suggests again from the text it found in a scan.
     */
    internal fun review(
        snapshot: VaultSnapshot,
        suggester: Suggester,
        cases: List<ClassifierStep.Case>,
    ): Map<String, FilingSuggestion> {
        val classifier = classifier ?: return emptyMap()
        if (cases.isEmpty()) return emptyMap()
        val step = ClassifierStep(classifier, Policies.of(snapshot), snapshot.folderNotes)
        val view = step.view(Suggester.folders(snapshot), examples(snapshot), documents = snapshot.documents)
        return step.review(view, cases, suggester)
    }

    /** The filed documents' names per ID folder, except those whose tier denies cloud clients. */
    private fun examples(snapshot: VaultSnapshot): Map<String, List<String>> {
        val policies = Policies.of(snapshot)
        val resolver = policies?.let { TierResolver(it, snapshot.folderNotes) }
        return snapshot.documents
            .filter { it.location.zone == Location.Zone.VAULT && it.location.id != null }
            .filterNot { d -> resolver?.resolve(d)?.effective?.let { policies.deniesCloud(it) } == true }
            .groupBy({ it.location.folder }, { it.fileName })
    }

    /** Proposes filing [docId] as [filing] says; you apply it after reviewing the plan. */
    fun file(
        docId: String,
        filing: Filing,
        by: String = "user",
    ): Plan {
        val snapshot = service.snapshot ?: run { service.sync() }.let { service.snapshot!! }
        val document =
            snapshot.document(docId)?.takeIf { it.location.zone == Location.Zone.INBOX }
                ?: throw IllegalArgumentException("$docId is not in the inbox")
        return service.propose(filingOps(document, filing), by)
    }

    /**
     * The filing chiro suggests for inbox [document], in [folder] if given, else in its
     * suggested folder; null when it has neither. Missing fields fall back to the file name,
     * the document's date and today.
     */
    fun suggestedFiling(
        document: Document,
        folder: String? = null,
    ): Filing? {
        val s = document.meta.suggestion
        // A suggestion made before its folder was renamed names the folder with its number now.
        val target = folder ?: s["path"]?.toString()?.let { JohnnyDecimal.current(service.vault, it) } ?: return null
        val suggested = s["date"]?.toString()?.let { LocalDate.parse(it) }
        // A suggested date is the document's own; without one, the date it has, and where that came from.
        val (date, source) =
            when {
                suggested != null -> suggested to "document"
                document.meta.date != null ->
                    document.meta.date!! to (document.meta.raw["date_source"]?.toString() ?: "received")
                else -> LocalDate.now() to "received"
            }
        return Filing(
            folder = target,
            title = s["title"]?.toString() ?: document.fileName.substringBeforeLast('.'),
            date = date,
            dateSource = source,
            correspondent = s["correspondent"]?.toString(),
            type = s["type"]?.toString(),
            tags = (s["tags"] as? List<*>)?.map { it.toString() }.orEmpty(),
            createFolder = !Files.isDirectory(service.vault.resolve(target)),
        )
    }

    /**
     * One plan that files every inbox document with a suggested folder as chiro suggests, for
     * review; null when none has one. Documents without a suggested folder stay in the inbox.
     */
    fun acceptAll(by: String = "user"): Plan? {
        val snapshot = service.snapshot ?: run { service.sync() }.let { service.snapshot!! }
        val documents =
            snapshot.documents
                .filter { it.location.zone == Location.Zone.INBOX && it.notesPath != null }
                .filter { it.meta.suggestion["path"] != null }
                .sortedBy { it.path }
        if (documents.isEmpty()) return null
        val created = mutableSetOf<String>()
        // Which document each operation files, to name it, not "operation 9", when the plan is refused.
        val owners = mutableListOf<Document>()
        val ops =
            documents.flatMap { document ->
                // Two documents for one new ID: the folder is created once. Two new IDs that were
                // suggested apart may share a number (12.04 for each): the second gets the next free one.
                filingOps(document, numbered(suggestedFiling(document)!!, created), created)
                    .also { mine -> repeat(mine.size) { owners += document } }
            }
        return try {
            service.propose(ops, by)
        } catch (e: PlanRejected) {
            throw PlanRejected(
                e.reasons.map { reason ->
                    val m = OP.find(reason) ?: return@map reason
                    val owner = owners.getOrNull(m.groupValues[1].toInt() - 1) ?: return@map reason
                    "${owner.fileName}: ${reason.removeRange(m.range)}"
                },
            )
        }
    }

    /**
     * [filing] with its new ID folder renumbered when that number is taken under another name, by a
     * folder in the vault or one [created] earlier in the same plan: two suggestions made apart (at
     * intake and after OCR, say) can both name 12.04. A folder of the same name in the category, new
     * or there, is used instead of a second one; with no free number left, [filing] as it is.
     */
    private fun numbered(
        filing: Filing,
        created: Set<String>,
    ): Filing {
        if (!filing.createFolder) return filing
        val id = Location.of(filing.folder).id ?: return filing
        val segments = filing.folder.split('/')
        val categoryPath = segments.take(2).joinToString("/")
        val home = segments.take(3).joinToString("/")
        val rest = filing.folder.removePrefix(home)
        if (home in created) return filing
        val category = Location.of(categoryPath).category ?: return filing
        val ids =
            (JohnnyDecimal.folders(service.vault) + created)
                .filter { it.startsWith("$categoryPath/") && it.count { c -> c == '/' } == 2 }
                .mapNotNull { path -> JohnnyDecimal.id(path.substringAfterLast('/'), category)?.let { path to it } }
        if (ids.none { (path, other) -> other.number == id.number && path != home }) return filing
        val moved =
            ids.firstOrNull { (_, other) -> other.name == id.name }?.first
                ?: (1..99)
                    .firstOrNull { n -> ids.none { it.second.number == n } }
                    ?.let { n -> "$categoryPath/%02d.%02d %s".format(category.number, n, id.name) }
                ?: return filing
        return filing.copy(folder = moved + rest, createFolder = !Files.isDirectory(service.vault.resolve(moved)))
    }

    /**
     * Files [document] as [filing] says. A new ID folder is created first, and its category too when
     * that is new; [created] holds the folders an earlier document of the same plan creates.
     */
    private fun filingOps(
        document: Document,
        filing: Filing,
        created: MutableSet<String> = mutableSetOf(),
    ): List<Op> {
        val docId = document.meta.id!!
        val name =
            FileNames.canonical(
                filing.date,
                filing.correspondent,
                filing.title,
                document.fileName.substringAfterLast('.', ""),
            )
        val set =
            buildMap<String, JsonElement> {
                put("title", JsonPrimitive(filing.title))
                put("date", JsonPrimitive(filing.date.toString()))
                put("date_source", JsonPrimitive(filing.dateSource))
                filing.correspondent?.let { put("correspondent", JsonPrimitive(it)) }
                filing.type?.let { put("type", JsonPrimitive(it)) }
                if (filing.tags.isNotEmpty()) put("tags", JsonArray(filing.tags.map { JsonPrimitive(it) }))
            }
        val ops =
            buildList {
                if (filing.createFolder) {
                    val category = filing.folder.substringBeforeLast('/', "")
                    if (Location.of(filing.folder).id != null &&
                        !Files.isDirectory(service.vault.resolve(category)) &&
                        created.add(category)
                    ) {
                        add(CreateFolder(category, tier = null))
                    }
                    if (created.add(filing.folder)) add(CreateFolder(filing.folder, filing.folderTier))
                }
                add(Move(docId, filing.folder))
                if (name != document.fileName) add(Rename(docId, name))
                add(SetMetadata(docId, set = set, unset = listOf("status") + NotesMeta.SUGGESTION_KEYS))
            }
        return ops
    }

    companion object {
        /** The engine's "operation 9: " before a reason. */
        private val OP = Regex("^operation (\\d+): ")

        /**
         * The notes file's `suggested_*` keys, flat so Obsidian shows each as a property;
         * `suggested_new_folder` when the ID does not exist yet.
         */
        fun toMetadata(s: FilingSuggestion): Map<String, JsonElement> =
            buildMap<String, JsonElement> {
                s.folder?.let { put("path", JsonPrimitive(it)) }
                if (s.newFolder) put("new_folder", JsonPrimitive(true))
                s.title?.let { put("title", JsonPrimitive(it)) }
                s.date?.let { put("date", JsonPrimitive(it.toString())) }
                s.correspondent?.let { put("correspondent", JsonPrimitive(it)) }
                s.type?.let { put("type", JsonPrimitive(it)) }
                if (s.tags.isNotEmpty()) put("tags", JsonArray(s.tags.map { JsonPrimitive(it) }))
                s.by?.let { put("by", JsonPrimitive(it)) }
                // Where the fields came from: the classifier's answer, and the rules' values it replaced.
                for ((side, fields) in listOf(CLASSIFIER to s.classifier, RULES to s.rules)) {
                    fields ?: continue
                    fields.type?.let { put("${side}_type", JsonPrimitive(it)) }
                    fields.title?.let { put("${side}_title", JsonPrimitive(it)) }
                    fields.correspondent?.let { put("${side}_correspondent", JsonPrimitive(it)) }
                    if (fields.tags.isNotEmpty()) put("${side}_tags", JsonArray(fields.tags.map { JsonPrimitive(it) }))
                }
            }.entries
                // A suggestion is made of the document's own words (a letterhead, a classifier's
                // answer to its text): in the head of a notes file none starts a template command.
                .associate { (key, value) -> NotesMeta.SUGGESTED + key to NoteText.inert(value) }

        /** The prefixes of a suggestion's keys for what the classifier said and the rules' values it replaced. */
        const val CLASSIFIER = "classifier"
        const val RULES = "rules"
    }
}
