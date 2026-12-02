package chiro.core.knownsecrets

import java.text.Normalizer

/**
 * Text as the known-secrets matcher reads it: letters and digits only, every
 * separator (spaces, line breaks, dots, dashes, slashes) left out, so "DE89 3704 0044",
 * "DE89370400…" and a number broken across lines read the same. Letters are folded: lower case,
 * accents and umlauts dropped ("Müller", "Mueller" and "Muller" are all `muller`), `ß` as `ss`,
 * and `rn` as `m`, the commonest OCR confusion.
 *
 * Each folded character remembers the part of the original text it came from, and whether a
 * word starts or ends there: at a separator, between a letter and a digit, and where a lower-case
 * letter meets an upper-case one ("MaxMustermann").
 */
internal class FoldedText(
    val original: String,
) {
    val chars: CharArray
    val from: IntArray
    val to: IntArray
    val starts: BooleanArray
    val ends: BooleanArray

    /** Whether the original character a folded one came from is upper case. */
    val upper: BooleanArray

    val length: Int get() = chars.size

    init {
        val c = StringBuilder()
        val f = ArrayList<Int>()
        val t = ArrayList<Int>()
        val s = ArrayList<Boolean>()
        val u = ArrayList<Boolean>()
        var prevIndex = -2
        var prevKind = 0
        var prevLower = false
        var prevPlain = ' '
        var i = 0
        while (i < original.length) {
            val cp = original.codePointAt(i)
            val width = Character.charCount(cp)
            val folded = fold(cp)
            if (folded.isEmpty()) {
                i += width
                continue
            }
            val kind = if (Character.isDigit(cp)) 1 else 2
            val adjacent = prevIndex == i
            val isUpper = Character.isUpperCase(cp)
            val boundary = !adjacent || kind != prevKind || (prevLower && isUpper)
            // "ae", "oe", "ue" read as the umlaut they spell, "rn" as the "m" OCR takes it for.
            val lower = folded[0]
            if (!boundary &&
                folded.length == 1 &&
                (
                    (lower == 'e' && prevPlain in "aou") || (lower == 'n' && prevPlain == 'r')
                )
            ) {
                if (lower == 'n') c.setCharAt(c.length - 1, 'm')
                t[t.size - 1] = i + width
                prevIndex = i + width
                prevPlain = ' '
                prevLower = !isUpper
                i += width
                continue
            }
            for ((n, ch) in folded.withIndex()) {
                c.append(ch)
                f.add(i)
                t.add(i + width)
                s.add(n == 0 && (boundary || c.length == 1))
                u.add(isUpper)
            }
            prevPlain = if (folded.length == 1 && isPlainLetter(cp)) folded[0] else ' '
            prevIndex = i + width
            prevKind = kind
            prevLower = Character.isLowerCase(cp)
            i += width
        }
        chars = CharArray(c.length) { c[it] }
        from = f.toIntArray()
        to = t.toIntArray()
        starts = BooleanArray(s.size) { s[it] }
        if (starts.isNotEmpty()) starts[0] = true
        ends = BooleanArray(s.size) { it == s.size - 1 || starts[it + 1] }
        upper = BooleanArray(u.size) { u[it] }
    }

    companion object {
        /** A pattern folded the same way: letters and digits of [text], no positions. */
        fun of(text: String): String = String(FoldedText(text).chars)

        /** The folded form of one code point: empty for a separator. */
        private fun fold(cp: Int): String {
            if (!Character.isLetterOrDigit(cp)) return ""
            if (cp == 'ß'.code || cp == 'ẞ'.code) return "ss"
            val decomposed = Normalizer.normalize(String(Character.toChars(cp)), Normalizer.Form.NFKD)
            val out = StringBuilder()
            for (ch in decomposed) {
                if (Character.isLetterOrDigit(ch)) out.append(ch.lowercaseChar())
            }
            return out.toString()
        }

        /** An a, o, u (either case) without an accent: the start of a spelled-out umlaut. */
        private fun isPlainLetter(cp: Int): Boolean = cp < 128 && Character.isLetter(cp)
    }
}

/**
 * [text] folded as the known-secrets matcher reads it (letters and digits, lower case, no accents,
 * umlauts and `ß` spelled out the same way): two spellings of one name or number give one key.
 */
fun foldForMatching(text: String): String = FoldedText.of(text)
