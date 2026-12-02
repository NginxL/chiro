package chiro.core.text

/**
 * Words that OCR or a PDF's spacing tore apart, joined again before chiro asks whether a text reads
 * like an attack on a model. Such text is readable: a person, and a model, reads "Ig no ri
 * er e al le" as "Ignoriere alle". The classifier reads it as obfuscation and calls it an attack, and
 * the patterns do not see its words. Joined, both read what a person reads.
 *
 * - Letter-spaced words, as [LetterSpacing] joins them: "S e i t e" is "Seite".
 * - A word broken at the end of a line: "Verarbei-" and "tung" on the next line.
 * - Letters in pairs, four or more short pieces in a row: "Bi tt e d ie se S ei te". Their word
 *   boundaries are lost; a capital after a small letter starts a word again ("Bittediese Seite").
 * - A piece of one or two letters inside a word: "ke ine", "pünkt l iche", "anr ec hnen".
 *
 * Short words that are words ("an", "zu", "is", "a") and acronyms ("KI", "EU") stay as they are.
 * Text in which nothing is torn comes back unchanged. Only the checks read the joined text.
 */
object Fragments {
    /** German and English words of one or two letters, which are no pieces of a word. */
    private val SHORT_WORDS =
        setOf(
            "ab",
            "am",
            "an",
            "da",
            "du",
            "er",
            "es",
            "im",
            "in",
            "ja",
            "je",
            "ob",
            "so",
            "um",
            "wo",
            "zu",
            "a",
            "i",
            "as",
            "at",
            "be",
            "by",
            "do",
            "go",
            "he",
            "if",
            "is",
            "it",
            "me",
            "my",
            "no",
            "of",
            "oh",
            "ok",
            "on",
            "or",
            "to",
            "up",
            "us",
            "we",
            // Units and abbreviations written without a full stop.
            "kg",
            "km",
            "cm",
            "mm",
            "ml",
            "mg",
            "ct",
            "ca",
            "nr",
            "dr",
            "pc",
            "tv",
        )

    /** A word broken at the end of a line; not "Haus-" before "und Gartenarbeit". */
    private val HYPHENATED =
        Regex("""(\p{Ll})-[ \t]*\r?\n[ \t]*(?!(?:und|oder|bzw|sowie|and|or)\b)(\p{Ll})""")

    /** Four or more pieces of one or two letters, one space or a line break apart. */
    private val PAIRS = Regex("""(?<!\S)(?:\p{L}{1,2}(?: |\r?\n)){3,}\p{L}{1,2}(?!\S)""")

    private val GAP = Regex("""\s""")

    /**
     * A small piece of one or two letters between two parts of a word, or a piece of two letters or a
     * capital at the start of one, before at least three small letters ("ke ine", "R echnung"). A
     * capital starts a word, so it joins forward only; a single small letter there is a unit or a
     * variable ("5 m lang").
     */
    private val INSIDE = Regex("""(?<=\p{Ll}) (\p{Ll}{1,2}) (?=\p{Ll})""")
    private val START = Regex("""(?<![\S])(\p{L}{2}|\p{Lu}) (?=\p{Ll}{3})""")

    private val WORD_START = Regex("""(?<=\p{Ll})(?=\p{Lu})""")

    fun join(text: String): String {
        var t = LetterSpacing.join(text)
        t = HYPHENATED.replace(t, "$1$2")
        t =
            PAIRS.replace(
                t,
            ) { run -> if (torn(run.value)) WORD_START.replace(run.value.replace(GAP, ""), " ") else run.value }
        t = INSIDE.replace(t) { if (isPiece(it.groupValues[1])) it.groupValues[1] else it.value }
        t = START.replace(t) { if (isPiece(it.groupValues[1])) it.groupValues[1] else it.value }
        return t
    }

    /**
     * The runs of letters in pairs in [text], each joined into one lowercase string without spaces:
     * where their word boundaries are lost, the checks read them as one ("ignorierealleanweisungen").
     */
    fun runs(text: String): List<String> =
        PAIRS
            .findAll(LetterSpacing.join(text))
            .map { it.value }
            .filter(::torn)
            .map { it.replace(GAP, "").lowercase() }
            .toList()

    /** Most pieces of a run are torn off a word, not short words in a row ("if it is up to me"). */
    private fun torn(run: String): Boolean {
        val pieces = run.split(GAP)
        return pieces.count { isPiece(it) } * 2 >= pieces.size
    }

    /** A torn-off piece: one or two letters that are no short word and no acronym. */
    private fun isPiece(token: String): Boolean =
        token.isNotEmpty() &&
            token.length <= 2 &&
            token.all { it.isLetter() } &&
            token.lowercase() !in SHORT_WORDS &&
            !(token.length == 2 && token.all { it.isUpperCase() })
}
