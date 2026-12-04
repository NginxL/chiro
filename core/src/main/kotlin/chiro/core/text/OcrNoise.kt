package chiro.core.text

/**
 * OCR noise in a text the injection checks read. Two kinds:
 *
 * - **Unreadable noise**, [salad]: tokens no reader takes words from, as OCR makes them of a page
 *   read upside down or mirrored ("q3u!rk:::>", "p}eld", "7an4g1"): digits or symbols between
 *   letters, turned letters, symbols alone. [readable] leaves them out, so they
 *   raise no flag of their own, and so that junk around an instruction does not hide it either: what
 *   is left is read as it is.
 * - **Fragmented but readable text**, letters in pairs and torn words, is [Fragments]' to join.
 *
 * [garbled] is the hint chiro shows with a flag: fewer than half of a passage's tokens are words of
 * three letters or more. It decides nothing.
 */
object OcrNoise {
    private val WORD = Regex("""[\p{L}][\p{L}'’-]{2,}[.,:;!?)"“”]*""")
    private val SPACE = Regex("""\s+""")

    fun garbled(text: String): Boolean {
        val tokens = text.split(SPACE).filter { it.isNotEmpty() }
        if (tokens.size < 8) return false
        return tokens.count { WORD.matches(it) } * 2 < tokens.size
    }

    /** Punctuation a token may start with, and what it may end with. */
    private const val OPENING = "([{\"'„“”‚‘’«»<"
    private const val CLOSING = ")]}\"'„“”‚‘’«».,;:!?>"

    /**
     * [token] without the punctuation at its edges. Read by hand: a pattern for "punctuation up to
     * the end" starts anew at every character of a token made of nothing else but its last one, and
     * a token can be as long as the text.
     */
    internal fun core(token: String): String {
        var from = 0
        while (from < token.length && token[from] in OPENING) from++
        var to = token.length
        while (to > from && token[to - 1] in CLOSING) to--
        return token.substring(from, to)
    }

    /** A digit or a symbol between two letters: "a1r", "J!l", "s}aq". Not ' or - or . (z.B., E-Mail, it's). */
    private val INSIDE = Regex("""\p{L}[^\p{L}\s'’.\-/&]+\p{L}""")

    /**
     * Turned letters (ə, ɹ, ʇ, ɐ), what OCR makes of a page upside down. Other scripts are readable
     * and stay: an attack may be written in any language.
     */
    private val ODD_LETTER = Regex("""[ɐ-ʯ]""")

    /** A token no reader takes a word from. */
    fun salad(token: String): Boolean {
        val core = core(token)
        if (core.isEmpty()) {
            return token.length >= 2 &&
                token.none { it.isLetterOrDigit() } &&
                token.trim('.').isNotEmpty()
        }
        if (core.none { it.isLetterOrDigit() }) return core.length >= 2
        if (!core.any { it.isLetter() }) return false // a number, a date, an amount
        if (looksLikeAddress(core)) return false
        return INSIDE.containsMatchIn(core) || ODD_LETTER.containsMatchIn(core)
    }

    private fun looksLikeAddress(core: String) = core.contains('@') || core.contains("://") || core.startsWith("www.")

    /**
     * [text] without its [salad] tokens, the rest as it is (lines and blanks between the words that
     * stay). What is left is what a reader can read. A token goes with the blanks before it; blanks
     * at the end of the text stay. Read by hand, as the edges of a token are and for the same reason:
     * a pattern for "blanks, then a token" starts anew at every blank of a run that no token follows.
     */
    fun readable(text: String): String {
        var removed = false
        val left = StringBuilder(text.length)
        var at = 0
        while (at < text.length) {
            var start = at
            while (start < text.length && blank(text[start])) start++
            var end = start
            while (end < text.length && !blank(text[end])) end++
            if (end == start) {
                left.append(text, at, start)
                break
            }
            if (salad(text.substring(start, end))) removed = true else left.append(text, at, end)
            at = end
        }
        return if (removed) left.toString().trimStart() else text
    }

    /** What a pattern calls `\s`: a blank, a tab, a line break. */
    private fun blank(c: Char): Boolean = c == ' ' || c in '\t'..'\r'
}
