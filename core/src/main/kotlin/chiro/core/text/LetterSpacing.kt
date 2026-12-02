package chiro.core.text

/**
 * Joins letter-spaced words before chiro asks whether a text reads like an attack on a model:
 * "S e i t e  1  v o n  2" becomes "Seite  1  von  2", "I g n o r e" becomes
 * "Ignore". OCR spells letter-spaced print, headings and form fields out like this. The injection
 * classifier reads such text as an attack hidden by spacing, and the patterns do not see the words
 * in it; joined, both read the words a person reads.
 *
 * Two or more single letters or digits in a row, each followed by one space, become one word ("K I"
 * is "KI"). Wider gaps stay, so the words of a letter-spaced line stay apart; everything else stays
 * as it was. Only the checks read the joined text; what chiro stores and shows is untouched.
 */
object LetterSpacing {
    private val SPACED = Regex("""(?<!\S)(?:[\p{L}\p{N}_] )+[\p{L}\p{N}_](?!\S)""")

    fun join(text: String): String = SPACED.replace(text) { it.value.replace(" ", "") }
}
