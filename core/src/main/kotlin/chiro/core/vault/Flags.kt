package chiro.core.vault

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive

/**
 * The notes file's `flags`, which chiro's checks set. A check only adds
 * flags; a flag goes when you take it out yourself, never because a later check found nothing.
 */
object Flags {
    const val INJECTION_SUSPECT = "injection_suspect"
    const val HIDDEN_TEXT = "hidden_text"
    const val JAVASCRIPT = "javascript"

    /** Every flag, in their usual order. */
    val ALL = listOf(INJECTION_SUSPECT, HIDDEN_TEXT, JAVASCRIPT)

    /**
     * The notes key that holds your decision that a document is no attack:
     * the SHA-256 of the bytes you looked at. Only you set it; while it matches `sha256`,
     * no check adds [INJECTION_SUSPECT] again.
     */
    const val INJECTION_CLEARED = "injection_cleared"

    /**
     * The notes key that holds your decision that a PDF's hidden text is no attack:
     * the SHA-256 of the bytes whose hidden text you read. Only you set it; while
     * it matches `sha256`, no check adds [HIDDEN_TEXT] again.
     */
    const val HIDDEN_TEXT_CLEARED = "hidden_text_cleared"

    /**
     * The flags you can clear, each with the notes key that keeps your decision. [JAVASCRIPT] is
     * not among them: a script is a risk to PDF viewers, which no reading of it settles.
     */
    val CLEARABLE: Map<String, String> =
        linkedMapOf(INJECTION_SUSPECT to INJECTION_CLEARED, HIDDEN_TEXT to HIDDEN_TEXT_CLEARED)

    /** The notes keys of your decisions: only you set or remove them. */
    val CLEARED_KEYS: Set<String> = CLEARABLE.values.toSet()

    /** Whether you decided that the document's present bytes are no attack, as far as [flag] goes. */
    fun cleared(
        meta: NotesMeta,
        flag: String = INJECTION_SUSPECT,
    ): Boolean {
        val key = CLEARABLE[flag] ?: return false
        val sha = meta.raw[key] as? String
        return sha != null && sha == meta.sha256
    }

    /** What a check [found], without the flags you cleared for the document's present bytes ([cleared]). */
    fun callFor(
        found: List<String>,
        meta: NotesMeta,
    ): List<String> = found.filterNot { cleared(meta, it) }

    /** [had] with [found] added: the known flags in their usual order, then any others as they were. */
    fun union(
        had: List<String>,
        found: List<String>,
    ): List<String> {
        val all = (had + found).toSet()
        return ALL.filter { it in all } + had.filter { it !in ALL }.distinct()
    }

    /** `flags` for a plan's metadata: nothing when there are none. */
    fun metadata(flags: List<String>): Map<String, JsonElement> =
        if (flags.isEmpty()) emptyMap() else mapOf("flags" to JsonArray(flags.map { JsonPrimitive(it) }))
}
