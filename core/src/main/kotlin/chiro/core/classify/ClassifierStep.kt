package chiro.core.classify

import chiro.core.intake.FilingSuggestion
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

    /** The classifier view of [folders], with [examples] outside sealed folders. */
    fun view(
        folders: Collection<String>,
        examples: Map<String, List<String>>,
        everyName: Boolean = false,
    ): ClassifierView = ClassifierView(folders, if (everyName) ({ false }) else ::sealed, examples)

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
            if (updated != null && updated.folder != s.folder) changed[key] = updated.copy(by = classifier.client.by)
        }
        return changed
    }
}
