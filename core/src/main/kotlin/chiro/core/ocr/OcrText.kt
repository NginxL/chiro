package chiro.core.ocr

import chiro.core.text.NoteText
import java.text.Normalizer

/**
 * The `## Extracted text` section of a notes file: chiro owns it and writes an
 * image's OCR text there, and a scan's when OCRmyPDF could not rewrite it, so search and Obsidian
 * find it. Every other section is yours.
 */
object OcrText {
    const val HEADING = "## Extracted text"

    /**
     * OCR output made fit for the section: NFC, no form feeds or trailing blanks, at most one
     * empty line in a row, and no line starting with `#`, which would end the section.
     */
    fun clean(raw: String): String =
        Normalizer
            .normalize(raw, Normalizer.Form.NFC)
            .replace("\r\n", "\n")
            .replace('\u000C', '\n')
            .lines()
            .map { it.trimEnd() }
            .map { if (it.startsWith("#")) "\\$it" else it }
            .joinToString("\n")
            .replace(Regex("\n{3,}"), "\n\n")
            .trim()

    /**
     * OCR text as the section holds it: [clean], and no part of it markup ([NoteText.escape]).
     * What a scan shows is a stranger's words, and the program that shows the note would act on
     * them: fetch a picture they embed, run a block of code, fill in a template command.
     */
    fun inert(extracted: String): String =
        clean(extracted).lines().joinToString("\n") { line ->
            // clean() keeps a line from starting with `#` by a backslash of its own: the escape writes that one.
            NoteText.escape(if (line.startsWith("\\#")) line.substring(1) else line)
        }

    /** The section's text in [body], or null when it has none. */
    fun of(body: String): String? {
        val lines = body.replace("\r\n", "\n").lines()
        val start = lines.indexOfFirst { it.trimEnd() == HEADING }
        if (start < 0) return null
        val end = sectionEnd(lines, start)
        return lines.subList(start + 1, end).joinToString("\n").trim()
    }

    /** [text] (a whole notes file) with its section set to [extracted], in place, or added at the end. */
    fun set(
        text: String,
        extracted: String,
    ): String {
        val section = "$HEADING\n${clean(extracted)}\n"
        val lines = text.lines()
        val start = lines.indexOfFirst { it.trimEnd() == HEADING }
        if (start < 0) return text.trimEnd() + "\n\n" + section
        val end = sectionEnd(lines, start)
        val before = lines.subList(0, start).joinToString("\n")
        val after = lines.subList(end, lines.size).joinToString("\n")
        return before + "\n" + section + if (after.isBlank()) "" else "\n" + after.trimEnd() + "\n"
    }

    /** [text] without the section. */
    fun remove(text: String): String {
        val lines = text.lines()
        val start = lines.indexOfFirst { it.trimEnd() == HEADING }
        if (start < 0) return text
        val end = sectionEnd(lines, start)
        val kept = lines.subList(0, start) + lines.subList(end, lines.size)
        return kept.joinToString("\n").trimEnd() + "\n"
    }

    /** The line after the section that starts at [start]: the next `## ` heading, or the end. */
    private fun sectionEnd(
        lines: List<String>,
        start: Int,
    ): Int {
        val next = lines.drop(start + 1).indexOfFirst { it.startsWith("## ") }
        return if (next < 0) lines.size else start + 1 + next
    }
}
