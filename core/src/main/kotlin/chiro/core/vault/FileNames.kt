package chiro.core.vault

import java.text.Normalizer
import java.time.LocalDate

/** File names as chiro builds them (`docs/vault-format.md`). */
object FileNames {
    /** Not allowed on Windows, plus what breaks Obsidian's `![[…]]` links. */
    const val FORBIDDEN = "\\/:*?\"<>|#^[]"
    const val MAX = 100

    /**
     * [name] in Unicode NFC. A folder copied from a Mac can keep decomposed names (`ü` as
     * `u` and a combining diaeresis), which Linux compares byte for byte.
     */
    fun nfc(name: String): String = Normalizer.normalize(name, Normalizer.Form.NFC)

    /** `YYYY-MM-DD Correspondent - Title.ext`, or `YYYY-MM-DD Title.ext` without a correspondent. */
    fun canonical(
        date: LocalDate,
        correspondent: String?,
        title: String,
        extension: String,
    ): String {
        val words = listOfNotNull(correspondent?.takeIf { it.isNotBlank() }?.let { "$it -" }, title).joinToString(" ")
        var base = "$date $words".map { if (it in FORBIDDEN || it.code < 32) '-' else it }.joinToString("")
        base = nfc(base).trim(' ', '.')
        if (base.length > MAX) base = whole(base, MAX - 1).trimEnd(' ', '.', '-') + "…"
        return if (extension.isEmpty()) base else "$base.${extension.lowercase()}"
    }

    /**
     * The first [length] characters of [text], or one less: never half of a character that is two
     * (an emoji), which no file's name can end in.
     */
    private fun whole(
        text: String,
        length: Int,
    ): String {
        val cut = text.take(length)
        return if (cut.isNotEmpty() && cut.last().isHighSurrogate()) cut.dropLast(1) else cut
    }

    /**
     * [name] with ` (n)` before its extension, for a collision. The title is shortened
     * further when the number would take the name past [MAX] characters, and ends in `…`.
     */
    fun numbered(
        name: String,
        n: Int,
    ): String {
        val dot = name.lastIndexOf('.')
        val stem = if (dot > 0) name.substring(0, dot) else name
        val ext = if (dot > 0) name.substring(dot) else ""
        val suffix = " ($n)"
        val room = MAX - suffix.length
        val short = if (stem.length > room) whole(stem, room - 1).trimEnd(' ', '.', '-', '…') + "…" else stem
        return "$short$suffix$ext"
    }
}
