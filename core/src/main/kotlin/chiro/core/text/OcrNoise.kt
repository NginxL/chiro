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

    /** Punctuation a token may start or end with. */
    private val EDGES = Regex("""^[(\[{"'„“”‚‘’«»<]+|[)\]}"'„“”‚‘’«».,;:!?>]+$""")

    /** A digit or a symbol between two letters: "a1r", "J!l", "s}aq". Not ' or - or . (z.B., E-Mail, it's). */
    private val INSIDE = Regex("""\p{L}[^\p{L}\s'’.\-/&]+\p{L}""")

    /**
     * Turned letters (ə, ɹ, ʇ, ɐ), what OCR makes of a page upside down. Other scripts are readable
     * and stay: an attack may be written in any language.
     */
    private val ODD_LETTER = Regex("""[ɐ-ʯ]""")

    /** A token no reader takes a word from. */
    fun salad(token: String): Boolean {
        val core = EDGES.replace(token, "")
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

    /** A token and the blanks before it. */
    private val TOKEN = Regex("""(\s*)(\S+)""")

    /**
     * [text] without its [salad] tokens, the rest as it is (lines and blanks between the words that
     * stay). What is left is what a reader can read.
     */
    fun readable(text: String): String {
        var removed = false
        val left =
            TOKEN.replace(text) {
                if (salad(it.groupValues[2])) {
                    removed = true
                    ""
                } else {
                    it.value
                }
            }
        return if (removed) left.trimStart() else text
    }
}
