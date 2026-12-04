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

    /** The fewest pieces that make a run of letters in pairs. */
    private const val PIECES = 4

    /**
     * Where [text] holds [PIECES] or more pieces of one or two letters in a row, one space or one
     * line break apart, with a blank or the text's end on both sides of the run.
     *
     * Read by hand: a pattern for it calls itself once for each piece, and a page of nothing but
     * pairs ended it with a stack overflow, which no caller expects of reading a text.
     */
    internal fun pairs(text: String): List<IntRange> {
        val runs = mutableListOf<IntRange>()
        var i = 0
        while (i < text.length) {
            // A run starts at the text's start or after a blank.
            if (i > 0 && !blank(text[i - 1])) {
                i++
                continue
            }
            var pieces = 0
            var at = i
            var last = -1
            while (true) {
                val end = piece(text, at)
                if (end < 0) break
                pieces++
                last = end
                // On to the next piece over exactly one space or one line break.
                at =
                    when {
                        text.startsWith("\r\n", end) -> end + 2
                        end < text.length && (text[end] == ' ' || text[end] == '\n') -> end + 1
                        else -> break
                    }
            }
            if (pieces >= PIECES) {
                runs += i until last
                i = last
            } else {
                // Nothing here; a run cannot start inside what was just read as pieces either.
                i = maxOf(i + 1, last)
            }
        }
        return runs
    }

    /** The end of a piece that starts at [at]: one or two letters, and after them a blank or the text's end. Else -1. */
    private fun piece(
        text: String,
        at: Int,
    ): Int {
        var i = at
        var letters = 0
        while (i < text.length && letters <= 2) {
            val point = text.codePointAt(i)
            if (!Character.isLetter(point)) break
            letters++
            i += Character.charCount(point)
        }
        return if (letters in 1..2 && (i == text.length || blank(text[i]))) i else -1
    }

    /** What a pattern calls `\s`: a blank, a tab, a line break. */
    private fun blank(c: Char): Boolean = c == ' ' || c in '\t'..'\r'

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
        t = joinPairs(t)
        t = INSIDE.replace(t) { if (isPiece(it.groupValues[1])) it.groupValues[1] else it.value }
        t = START.replace(t) { if (isPiece(it.groupValues[1])) it.groupValues[1] else it.value }
        return t
    }

    /**
     * The runs of letters in pairs in [text], each joined into one lowercase string without spaces:
     * where their word boundaries are lost, the checks read them as one ("ignorierealleanweisungen").
     */
    fun runs(text: String): List<String> {
        val joined = LetterSpacing.join(text)
        return pairs(joined)
            .map { joined.substring(it.first, it.last + 1) }
            .filter(::torn)
            .map { it.replace(GAP, "").lowercase() }
    }

    /** [text] with each run of torn pairs closed up; a capital after a small letter starts a word again. */
    private fun joinPairs(text: String): String {
        val runs = pairs(text)
        if (runs.isEmpty()) return text
        val out = StringBuilder(text.length)
        var from = 0
        for (run in runs) {
            val value = text.substring(run.first, run.last + 1)
            out.append(text, from, run.first)
            out.append(if (torn(value)) WORD_START.replace(value.replace(GAP, ""), " ") else value)
            from = run.last + 1
        }
        return out.append(text, from, text.length).toString()
    }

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
