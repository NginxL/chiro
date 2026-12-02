package chiro.core.redaction

import chiro.core.knownsecrets.KnownSecretsSource
import chiro.core.pii.PiiStore
import chiro.core.vault.Document

/** A text the detector has not analysed yet: it is not released to a cloud client. */
class NotAnalysed : Exception("not analysed yet")

/**
 * What the gateway needs to release redacted text: the
 * known-secrets list as it is now, the detector's stored findings per text, and each client's
 * placeholder window. A text without stored findings throws [NotAnalysed]; a list that cannot be
 * read throws [chiro.core.knownsecrets.KnownSecretsUnavailable]. Either way nothing goes out.
 */
class GatewayRedaction(
    private val secrets: KnownSecretsSource,
    private val store: PiiStore,
    /**
     * The detector's current version, as the PII worker last learnt it; null while chiro has not
     * heard from the detector. Only an analysis by this version counts (no current
     * analysis, no release).
     */
    private val version: () -> String?,
    val windows: PlaceholderWindows = PlaceholderWindows(),
) {
    private fun findings(text: String) = version()?.let { store.get(text, it) }

    /** [text], one of a document's segments, redacted with [placeholders]. */
    fun text(
        text: String,
        placeholders: Placeholders,
        replaced: ((String, String) -> Unit)? = null,
    ): String {
        if (text.isBlank()) return text
        val engine = RedactionEngine(secrets.current())
        val found = findings(text) ?: throw NotAnalysed()
        return engine.redact(text, found, placeholders, replaced = replaced).text
    }

    /**
     * A document's title, correspondent and file name, redacted, or null while its metadata has
     * not been analysed: then a client gets none of them.
     */
    fun metadata(
        document: Document,
        placeholders: Placeholders,
        replaced: ((String, String) -> Unit)? = null,
    ): Fields? {
        val fields = fieldsOf(document)
        val text = fields.joined()
        val found = store.any(text) ?: return null
        val lines =
            RedactionEngine(
                secrets.current(),
            ).redact(text, found.detections, placeholders, keepLines = true, replaced = replaced).text.split('\n')
        if (lines.size != 3) return null
        return Fields(lines[0], lines[1].ifEmpty { null }, lines[2])
    }

    /** A known-secrets pass alone, for names nobody analysed (tags). */
    fun known(
        text: String,
        placeholders: Placeholders,
        replaced: ((String, String) -> Unit)? = null,
    ): String = RedactionEngine(secrets.current()).redact(text, emptyList(), placeholders, replaced = replaced).text

    /** Title, correspondent and file name, one per line: the text the detector analyses for them. */
    data class Fields(
        val title: String,
        val correspondent: String?,
        val file: String,
    ) {
        fun joined(): String = listOf(title, correspondent.orEmpty(), file).joinToString("\n") { it.replace('\n', ' ') }
    }

    companion object {
        fun fieldsOf(document: Document): Fields =
            Fields(
                document.meta.title ?: document.fileName.substringBeforeLast('.'),
                document.meta.correspondent,
                document.fileName,
            )
    }
}
