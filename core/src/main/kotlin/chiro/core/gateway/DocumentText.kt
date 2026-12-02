package chiro.core.gateway

import chiro.core.text.PdfInspector
import chiro.core.text.TextExtractor
import chiro.core.vault.Document
import chiro.core.vault.Frontmatter
import java.nio.file.Path
import kotlin.io.path.readText

/** The part of a document's text one `get_document` call releases. */
data class TextPart(
    val text: String,
    /** For a PDF: first and last page released, and how many it has; null otherwise. */
    val firstPage: Int? = null,
    val lastPage: Int? = null,
    val pageCount: Int? = null,
    /** Whether text was left out: pages after [lastPage], or the end of an overlong page or text. */
    val truncated: Boolean = false,
) {
    /** `1-7 of 12`, for the audit log and the client. */
    val pages: String?
        get() = pageCount?.let { if (firstPage == lastPage) "$firstPage of $it" else "$firstPage-$lastPage of $it" }

    /** The pages to ask for next, e.g. `8-12`; null when nothing is left. */
    val nextPages: String?
        get() =
            if (pageCount != null &&
                lastPage != null &&
                lastPage < pageCount
            ) {
                "${lastPage + 1}-$pageCount"
            } else {
                null
            }
}

/**
 * Reads what `get_document` releases: a PDF page by page (its text layer as a reader sees it,
 * without hidden text), then the notes file's
 * body with your notes and any OCR text; a Markdown document's body; an image's notes. At most
 * [maxChars] per call, whole pages where they fit.
 */
class DocumentText(
    private val root: Path,
    private val maxChars: Int = MAX_CHARS,
) {
    /**
     * With [redact], every segment ([segments]) that goes out passes it first, page by page and
     * the notes body on its own, so offsets found in a segment fit it.
     */
    fun read(
        document: Document,
        pages: IntRange? = null,
        redact: ((String) -> String)? = null,
    ): TextPart {
        val r = redact ?: { it }
        if (document.kind == Document.Kind.FILE && document.path.endsWith(".pdf", ignoreCase = true)) {
            return pdf(document, pages, r)
        }
        return cut(r(TextExtractor(root).extract(document)))
    }

    private fun pdf(
        document: Document,
        wanted: IntRange?,
        redact: (String) -> String,
    ): TextPart {
        val texts = pageTexts(root.resolve(document.path))
        val notes = document.notesPath?.let { notesBody(it) }.orEmpty()
        if (texts.isEmpty()) return cut(redact(notes))
        val first = (wanted?.first ?: 1).coerceIn(1, texts.size)
        val last = (wanted?.last ?: texts.size).coerceIn(first, texts.size)
        val out = StringBuilder()
        var lastDone = first - 1
        for (page in first..last) {
            val text = redact(texts[page - 1].trim())
            if (out.isNotEmpty() && out.length + text.length + 2 > maxChars) break
            if (out.isNotEmpty()) out.append("\n\n")
            out.append(text)
            lastDone = page
            if (out.length >= maxChars) break
        }
        var truncated = lastDone < last || out.length > maxChars
        if (out.length > maxChars) out.setLength(maxChars)
        // Your notes and the OCR text belong to the whole document: they come with its first page.
        if (first == 1 && notes.isNotBlank()) {
            val released = redact(notes)
            if (out.length + released.length + 2 <= maxChars) out.append("\n\n").append(released) else truncated = true
        }
        return TextPart(out.toString().trim(), first, lastDone.coerceAtLeast(first), texts.size, truncated)
    }

    /**
     * The pieces [read] releases text from, each as it is released: a PDF's pages, trimmed, then
     * its notes file's body; any other document's text whole. PII detection analyses each one;
     * redaction works on them before they are joined.
     */
    fun segments(document: Document): List<String> = labelled(document).map { it.text }

    /** A piece of [segments] with where it comes from: a PDF's page (from 1), or its notes file's body. */
    data class Segment(
        val text: String,
        val page: Int? = null,
        val notes: Boolean = false,
    )

    /** [segments], each with its page or notes. */
    fun labelled(document: Document): List<Segment> {
        if (document.kind == Document.Kind.FILE && document.path.endsWith(".pdf", ignoreCase = true)) {
            val pages = pageTexts(root.resolve(document.path)).mapIndexed { i, t -> Segment(t.trim(), page = i + 1) }
            val notes = document.notesPath?.let { notesBody(it) }.orEmpty()
            return if (notes.isBlank()) pages else pages + Segment(notes, notes = true)
        }
        return listOf(Segment(TextExtractor(root).extract(document)))
    }

    private fun cut(text: String): TextPart =
        if (text.length <= maxChars) TextPart(text) else TextPart(text.take(maxChars), truncated = true)

    private fun pageTexts(file: Path): List<String> = PdfInspector.pageTexts(file)

    /** [document]'s notes body as [labelled] reads it; empty without a notes file. */
    fun notesBody(document: Document): String = document.notesPath?.let { notesBody(it) }.orEmpty()

    private fun notesBody(path: String): String {
        val text = runCatching { root.resolve(path).readText() }.getOrDefault("")
        val body = runCatching { Frontmatter.parse(text)?.body }.getOrNull() ?: text
        return body
            .lineSequence()
            .filterNot { it.trim().startsWith("![[") }
            .joinToString("\n")
            .trim()
    }

    companion object {
        /** About 10 000 tokens: what clients take in one tool result without complaint. */
        const val MAX_CHARS = 40_000
    }
}
