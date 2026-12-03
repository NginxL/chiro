package chiro.core.classify

import chiro.core.intake.FilingSuggestion
import chiro.core.intake.SuggestedFields
import chiro.core.intake.Suggester
import chiro.core.policy.Policies
import chiro.core.policy.TierResolver
import chiro.core.vault.Document
import chiro.core.vault.FolderNote
import chiro.core.vault.Location
import chiro.core.vault.NotesMeta

/**
 * The cloud step after the rules and nearest neighbours. It decides
 * in code what may go out: nothing about a file the rules already place in a sealed folder, or
 * one known to lie in a sealed category; then lets the [classifier] review the rest on the
 * classifier view and turns its answers into suggestions. A sealed answer gets its ID picked
 * here, by the [Suggester] inside that folder; nothing about the folder's contents goes out.
 *
 * Beside the folder, the classifier may add: its tags join the rules', its title takes the
 * rules' place, and its type and correspondent do where the rules in `policies.yaml` give the
 * document no looser tier and no shorter hold for it, wherever it is filed. Otherwise the rules'
 * stay, and the classifier's is kept beside them for the owner to choose.
 */
class ClassifierStep(
    val classifier: CloudClassifier,
    private val policies: Policies?,
    private val folderNotes: Map<String, FolderNote>,
) {
    private val resolver = policies?.let { TierResolver(it, folderNotes) }

    /** A file the chain has suggested for, and what is known about it. */
    data class Case(
        val key: String,
        val fileName: String,
        val text: String,
        val suggestion: FilingSuggestion,
        /** The vault category or area the file is known to belong in. */
        val within: String? = null,
        /** The document's id, or the one it gets when it comes in: the audit log names it. */
        val doc: String? = null,
    )

    /** Whether [folder]'s tier denies cloud clients everything; without policies.yaml, nothing is sealed. */
    fun sealed(folder: String): Boolean =
        policies != null && resolver != null && policies.deniesCloud(resolver.folderTier(folder))

    /**
     * The classifier view of [folders], with [examples] outside sealed folders, and the types, tags
     * and correspondents of those [documents] whose tier lets cloud clients see anything.
     */
    fun view(
        folders: Collection<String>,
        examples: Map<String, List<String>>,
        everyName: Boolean = false,
        documents: Collection<Document> = emptyList(),
    ): ClassifierView =
        ClassifierView(
            folders,
            if (everyName) ({ false }) else ::sealed,
            examples,
            vocabulary = vocabulary(documents, everyName),
        )

    /**
     * What the classifier answers a type, tags and correspondent from: the filed [documents], less
     * every one whose tier denies cloud clients everything. A tag used only in Sealed is never sent.
     */
    fun vocabulary(
        documents: Collection<Document>,
        everyName: Boolean = false,
    ): Vocabulary =
        Vocabulary.of(
            documents.filter { d -> d.location.zone == Location.Zone.VAULT && (everyName || !deniesCloud(d)) },
        )

    private fun deniesCloud(document: Document): Boolean {
        val policies = policies ?: return false
        return resolver?.resolve(document)?.effective?.let { policies.deniesCloud(it) } == true
    }

    /**
     * Whether [case] must stay on the server: the rules point to a sealed folder (or a rule seals
     * a document of its type or sender there), or it is known to lie in a sealed one.
     */
    fun staysLocal(case: Case): Boolean {
        if (case.within != null && sealed(case.within)) return true
        val folder = case.suggestion.folder ?: return false
        if (sealed(folder)) return true
        val policies = policies ?: return false
        val meta =
            NotesMeta(
                buildMap {
                    case.suggestion.type?.let { put("type", it) }
                    case.suggestion.correspondent?.let { put("correspondent", it) }
                    put("tags", case.suggestion.tags)
                },
            )
        val document = Document("$folder/${case.fileName}", null, Location.of(folder), meta, Document.Kind.FILE)
        return resolver?.resolve(document)?.effective?.let { policies.deniesCloud(it) } == true
    }

    /**
     * The suggestions the classifier changes, by key. [everyName] sends every case and shows the
     * whole tree, sealed folders included: only to measure what the view costs.
     */
    fun review(
        view: ClassifierView,
        cases: List<Case>,
        suggester: Suggester,
        everyName: Boolean = false,
    ): Map<String, FilingSuggestion> {
        val sent = cases.filter { everyName || !staysLocal(it) }
        val items =
            sent.map { c ->
                CloudClassifier.Item(
                    key = c.key,
                    fileName = c.fileName,
                    chosen = c.suggestion.folder,
                    chosenNew = c.suggestion.newFolder,
                    category = c.within?.takeIf { Location.of(it).category != null },
                    text = c.text,
                    doc = c.doc,
                    type = c.suggestion.type,
                )
            }
        val answers = classifier.review(view, items)
        val byKey = sent.associateBy { it.key }
        val changed = mutableMapOf<String, FilingSuggestion>()
        for ((key, answer) in answers) {
            val case = byKey.getValue(key)
            val s = case.suggestion
            val updated =
                when (answer) {
                    is CloudClassifier.Answer.Existing ->
                        if (answer.folder == s.folder &&
                            !s.newFolder
                        ) {
                            null
                        } else {
                            s.copy(folder = answer.folder, newFolder = false)
                        }
                    is CloudClassifier.Answer.Sealed -> {
                        val local = suggester.suggest(case.text, case.fileName, within = answer.folder)
                        local.folder?.let { s.copy(folder = it, newFolder = local.newFolder) }
                    }
                    is CloudClassifier.Answer.New ->
                        if (s.newFolder && s.folder?.startsWith("${answer.category}/") == true) {
                            null
                        } else {
                            suggester.newId(answer.category, answer.name)?.let { s.copy(folder = it, newFolder = true) }
                        }
                }
            val placed =
                if (updated != null &&
                    updated.folder != s.folder
                ) {
                    updated.copy(by = classifier.client.by)
                } else {
                    s
                }
            val merged = merge(placed, answer.fields, view.vocabulary.correspondents)
            if (merged != s) changed[key] = merged
        }
        return changed
    }

    /**
     * [s] with the classifier's [fields]. Its tags join the rules', and its title takes the rules'
     * place. Its type and correspondent take the rules' place only together with what the rules in
     * `policies.yaml` give the document: no looser tier and no shorter hold than with the rules'
     * values and all the tags, wherever it is filed; else the rules' stay. A correspondent the vault
     * knows ([known]) stays against one it does not. What the classifier said, and the rules' values it
     * replaced, go along for the inbox to show.
     */
    internal fun merge(
        s: FilingSuggestion,
        fields: CloudClassifier.Fields,
        known: Collection<String>,
    ): FilingSuggestion {
        if (fields == CloudClassifier.Fields.NONE) return s
        val added = fields.tags.filter { it !in s.tags }
        val tags = s.tags + added
        val title = fields.title ?: s.title
        val knowsRules = s.correspondent != null && known.any { it.equals(s.correspondent, ignoreCase = true) }
        val knowsClassifier =
            fields.correspondent != null && known.any { it.equals(fields.correspondent, ignoreCase = true) }
        val type = fields.type ?: s.type
        val correspondent =
            if (knowsRules &&
                !knowsClassifier
            ) {
                s.correspondent
            } else {
                fields.correspondent ?: s.correspondent
            }
        val rules = effect(tags, s.type, s.correspondent)
        val (kept, keptCorrespondent) =
            listOf(type to correspondent, type to s.correspondent, s.type to correspondent)
                .firstOrNull { (t, c) -> effect(tags, t, c).atLeast(rules) }
                ?: (s.type to s.correspondent)
        return s.copy(
            title = title,
            type = kept,
            correspondent = keptCorrespondent,
            tags = tags,
            classifier =
                SuggestedFields(fields.type, fields.title, fields.correspondent, added).takeUnless { it.isEmpty },
            rules =
                SuggestedFields(
                    type = s.type.takeIf { it != kept },
                    title = s.title.takeIf { it != title },
                    correspondent = s.correspondent.takeIf { it != keptCorrespondent },
                ).takeUnless { it.isEmpty },
        )
    }

    /** What the rules give a document with this metadata; nothing without policies.yaml. */
    private fun effect(
        tags: List<String>,
        type: String?,
        correspondent: String?,
    ): Policies.RuleEffect = policies?.ruleEffect(tags, type, correspondent) ?: Policies.RuleEffect(-1, -1)
}
