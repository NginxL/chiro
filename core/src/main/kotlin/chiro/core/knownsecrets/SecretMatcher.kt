package chiro.core.knownsecrets

import java.time.LocalDate
import java.time.format.DateTimeFormatter

/** Where one known secret stands in a text: `[start, end)` in the original's chars. */
data class SecretMatch(
    val start: Int,
    val end: Int,
    val secret: KnownSecret,
    /** Edits it took (OCR errors, typos); 0 for an exact match up to case, accents and separators. */
    val edits: Int = 0,
) {
    val type: SecretType get() = secret.type
}

/**
 * Finds the known secrets in a text, exactly and nearly. Each entry becomes one or more
 * patterns, read against [FoldedText]: separators, case and accents never matter. A pattern
 * matches from the start of a word to the end of a word, with a few edits for long ones (OCR
 * errors, typos; for numbers, 0/O, 1/l/I, 5/S, 8/B, 2/Z and 6/G count as the same):
 *
 * - **person:** the whole name, and each of its words of three letters or more alone (first name,
 *   last name), except particles such as "von". A word under six letters alone must start with a
 *   capital, so "max." in "max. 3 Stück" stays. Names may run on: "Mustermanns" and
 *   "Mustermannstraße" lose only the name.
 * - **address:** the street with its house number, the street alone, and postcode with town;
 *   "Straße", "Strasse" and "Str." are the same. A part after the postcode (a country) is not
 *   matched.
 * - **iban:** the IBAN, and for German ones the account number inside it too.
 * - **phone:** with +49, 0049 or the leading 0.
 * - **date_of_birth:** written as 12.03.1985, 12.3.85, 1985-03-12, 12. März 1985, March 12, 1985.
 * - **everything else:** the value as written.
 */
internal class SecretMatcher(
    secrets: List<KnownSecret>,
) {
    private enum class Kind { WORDS, NUMBER }

    private class Pattern(
        val secret: KnownSecret,
        val text: String,
        val kind: Kind,
        /** The word must start with a capital in the text. */
        val capitalized: Boolean = false,
        /** Letters may follow in the same word (compounds); a following genitive `s` is matched too. */
        val openEnd: Boolean = false,
    ) {
        /** Edits allowed: by the letters of a name (a house number or postcode in it must be right), by the length of a number. */
        val maxEdits: Int =
            when (kind) {
                Kind.WORDS ->
                    text.count { it.isLetter() }.let {
                        if (it >= 12) {
                            2
                        } else if (it >= 6) {
                            1
                        } else {
                            0
                        }
                    }
                Kind.NUMBER ->
                    if (text.length >= 16) {
                        2
                    } else if (text.length >= 8) {
                        1
                    } else {
                        0
                    }
            }

        /** Short patterns must lie within one word; longer ones may span words ("Max Mustermann"). */
        val oneWord: Boolean = text.length < 6
    }

    private val patterns: List<Pattern>
    private val dates: List<Pair<KnownSecret, Regex>>

    init {
        val seen = HashSet<Pair<String, Kind>>()
        patterns =
            secrets
                .flatMap { patternsOf(it) }
                .filter { it.text.isNotEmpty() && seen.add(it.text to it.kind) }
        dates =
            secrets.filter { it.type == SecretType.DATE_OF_BIRTH }.mapNotNull { s ->
                dateRegex(s.value)?.let { s to it }
            }
    }

    fun find(text: String): List<SecretMatch> {
        val folded = FoldedText(text)
        val found = ArrayList<SecretMatch>()
        for (p in patterns) found += matches(p, folded)
        for ((secret, regex) in dates) {
            regex.findAll(text).forEach { found += SecretMatch(it.range.first, it.range.last + 1, secret) }
        }
        // The longest wins where two overlap: "Max Mustermann" over "Mustermann" alone.
        val kept = ArrayList<SecretMatch>()
        for (m in found.sortedWith(
            compareByDescending<SecretMatch> {
                it.end - it.start
            }.thenBy { it.edits }.thenBy { it.start },
        )) {
            if (kept.none { it.start < m.end && m.start < it.end }) kept += m
        }
        return kept.sortedBy { it.start }
    }

    private fun matches(
        p: Pattern,
        t: FoldedText,
    ): List<SecretMatch> {
        val out = ArrayList<SecretMatch>()
        val size = p.text.length + p.maxEdits + 1
        val rows = Array(3) { IntArray(size) }
        var i = 0
        while (i < t.length) {
            if (!t.starts[i] || (p.capitalized && !t.upper[i])) {
                i++
                continue
            }
            val hit = best(p, t, i, rows)
            if (hit == null) {
                i++
                continue
            }
            val (endExclusive, edits) = hit
            var end = t.to[endExclusive - 1]
            // A genitive or plural s after the name: "Mustermanns".
            if (!t.ends[endExclusive - 1] &&
                endExclusive < t.length &&
                t.chars[endExclusive] == 's' &&
                t.ends[endExclusive]
            ) {
                end = t.to[endExclusive]
            }
            // "+49 …": the plus belongs to the number.
            val start =
                if (p.secret.type == SecretType.PHONE &&
                    t.from[i] > 0 &&
                    t.original[t.from[i] - 1] == '+'
                ) {
                    t.from[i] - 1
                } else {
                    t.from[i]
                }
            out += SecretMatch(start, end, p.secret, edits)
            i = endExclusive.coerceAtLeast(i + 1)
        }
        return out
    }

    /**
     * The best end of a match of [p] starting at folded position [i]: (end exclusive, edits), or
     * null. [rows] are scratch space, three rows of the pattern's length plus its edits plus one.
     */
    private fun best(
        p: Pattern,
        t: FoldedText,
        i: Int,
        rows: Array<IntArray>,
    ): Pair<Int, Int>? {
        val pat = p.text
        val m = pat.length
        val k = p.maxEdits
        val maxLen = minOf(m + k, t.length - i)
        if (maxLen < m - k) return null
        val number = p.kind == Kind.NUMBER
        // The first letter must be right: an edit there would let a match start a word too early.
        if (!same(pat[0], t.chars[i], number)) return null
        if (k == 0) {
            if (maxLen < m) return null
            for (a in 0 until m) if (!same(pat[a], t.chars[i + a], number)) return null
            return if (acceptEnd(p, t, i, i + m)) i + m to 0 else null
        }
        // Optimal string alignment distance of the pattern against t[i, i + b), banded by k.
        val inf = Int.MAX_VALUE / 2
        var prev2 = rows[0].also { it.fill(inf) }
        // Row 0: nothing of the text may be skipped before the pattern's first letter, or the
        // match would only be one that starts a word later.
        var prev = rows[1].also { r -> for (b in r.indices) r[b] = if (b == 0) 0 else inf }
        var cur = rows[2]
        for (a in 1..m) {
            cur.fill(inf)
            if (a <= k) cur[0] = a
            var rowMin = cur[0]
            val lo = maxOf(1, a - k)
            val hi = minOf(maxLen, a + k)
            for (b in lo..hi) {
                val cost = if (same(pat[a - 1], t.chars[i + b - 1], number)) 0 else 1
                var v = minOf(prev[b] + 1, cur[b - 1] + 1, prev[b - 1] + cost)
                if (a > 1 &&
                    b > 1 &&
                    same(pat[a - 1], t.chars[i + b - 2], number) &&
                    same(pat[a - 2], t.chars[i + b - 1], number)
                ) {
                    v = minOf(v, prev2[b - 2] + 1)
                }
                cur[b] = v
                if (v < rowMin) rowMin = v
            }
            if (rowMin > k) return null
            val tmp = prev2
            prev2 = prev
            prev = cur
            cur = tmp
        }
        // Of the ends within the edits: the fewest edits, then one at the end of a word, then the
        // shortest. A longer window with as many edits only takes letters of what follows: the "I"
        // of ", IBAN" after a name that lacks its last letter.
        var best: Pair<Int, Int>? = null
        var bestAtWordEnd = false
        for (b in maxOf(1, m - k)..maxLen) {
            val d = prev[b]
            if (d > k || !acceptEnd(p, t, i, i + b)) continue
            val atWordEnd = wordEnds(t, i + b)
            if (best == null || d < best.second || (d == best.second && atWordEnd && !bestAtWordEnd)) {
                best = i + b to d
                bestAtWordEnd = atWordEnd
            }
        }
        return best
    }

    /** Whether a match ending before folded position [endExclusive] ends a word, or would with a genitive `s`. */
    private fun wordEnds(
        t: FoldedText,
        endExclusive: Int,
    ): Boolean =
        t.ends[endExclusive - 1] ||
            (endExclusive < t.length && t.chars[endExclusive] == 's' && t.ends[endExclusive])

    private fun acceptEnd(
        p: Pattern,
        t: FoldedText,
        start: Int,
        endExclusive: Int,
    ): Boolean {
        if (endExclusive <= start) return false
        if (p.oneWord) {
            for (x in start + 1 until endExclusive) if (t.starts[x]) return false
        }
        val last = endExclusive - 1
        if (t.ends[last]) return true
        // A word that runs on: open patterns (names) match its start; any name takes a genitive s.
        if (p.kind == Kind.WORDS && p.openEnd && t.chars[last].isLetter()) return true
        return p.kind == Kind.WORDS && t.chars[endExclusive] == 's' && t.ends[endExclusive]
    }

    private fun patternsOf(s: KnownSecret): List<Pattern> =
        when (s.type) {
            SecretType.PERSON -> personPatterns(s)
            SecretType.ADDRESS -> addressPatterns(s)
            SecretType.IBAN -> ibanPatterns(s)
            SecretType.PHONE -> phonePatterns(s)
            SecretType.DATE_OF_BIRTH -> emptyList()
            SecretType.EMAIL -> listOf(Pattern(s, FoldedText.of(s.value), Kind.WORDS))
            SecretType.OTHER -> {
                val folded = FoldedText.of(s.value)
                val digits = folded.count { it.isDigit() }
                listOf(Pattern(s, folded, if (digits * 2 >= folded.length) Kind.NUMBER else Kind.WORDS))
            }
            else -> listOf(Pattern(s, FoldedText.of(s.value), Kind.NUMBER))
        }

    private fun personPatterns(s: KnownSecret): List<Pattern> {
        val whole = FoldedText.of(s.value)
        val words =
            WORD
                .findAll(s.value)
                .map { FoldedText.of(it.value) }
                .filter { it.length >= 3 && it !in PARTICLES }
                .toList()
        return (listOf(whole) + words).map {
            Pattern(
                s,
                it,
                Kind.WORDS,
                capitalized = it.length < 6,
                openEnd =
                    it.length >= 5,
            )
        }
    }

    private fun addressPatterns(s: KnownSecret): List<Pattern> {
        val parts =
            s.value
                .split(',', ';', '\n')
                .map { it.trim() }
                .filter { it.isNotEmpty() }
        val out = ArrayList<Pattern>()
        for (part in parts) {
            val postcode = POSTCODE_TOWN.matchEntire(part)
            if (postcode != null) {
                out += Pattern(s, FoldedText.of(part), Kind.WORDS)
                break
            }
            val street = STREET_NUMBER.matchEntire(part)
            val name = street?.groupValues?.get(1) ?: part
            for (variant in streetVariants(name)) {
                val foldedName = FoldedText.of(variant)
                if (street != null) out += Pattern(s, foldedName + FoldedText.of(street.groupValues[2]), Kind.WORDS)
                if (foldedName.length >= 6) out += Pattern(s, foldedName, Kind.WORDS)
            }
        }
        return out
    }

    /** "Musterstraße", "Musterstrasse" and "Musterstr." for each other. */
    private fun streetVariants(name: String): List<String> {
        val m = STREET_SUFFIX.find(name) ?: return listOf(name)
        val stem = name.substring(0, m.range.first)
        val rest = name.substring(m.range.last + 1)
        return listOf("${stem}strasse$rest", "${stem}str$rest")
    }

    private fun ibanPatterns(s: KnownSecret): List<Pattern> {
        val iban = FoldedText.of(s.value)
        return buildList {
            add(Pattern(s, iban, Kind.NUMBER))
            // DE: 2 letters, 2 check digits, 8 digits bank code, 10 digits account number.
            if (iban.length == 22 && iban.startsWith("de")) {
                val account = iban.substring(12).trimStart('0')
                if (account.length >= 6) add(Pattern(s, account, Kind.NUMBER))
            }
        }
    }

    private fun phonePatterns(s: KnownSecret): List<Pattern> {
        val digits = s.value.filter { it.isDigit() }
        val plus = s.value.trim().startsWith("+")
        val national =
            when {
                plus && digits.startsWith("49") -> digits.substring(2)
                digits.startsWith("0049") -> digits.substring(4)
                digits.startsWith("0") -> digits.substring(1)
                else -> return listOf(Pattern(s, digits, Kind.NUMBER))
            }
        return listOf("0$national", "49$national", "490$national", "0049$national").map { Pattern(s, it, Kind.NUMBER) }
    }

    companion object {
        private val WORD = Regex("""[\p{L}\p{N}]+""")

        /** Name particles that are not matched alone. */
        private val PARTICLES =
            setOf("von", "van", "der", "den", "dem", "des", "zum", "zur", "ten", "ter", "del", "dos", "las")

        private val POSTCODE_TOWN = Regex("""(?:D-)?\d{4,5}\s+\S.*""")
        private val STREET_NUMBER = Regex("""(.*?\p{L}.*?)\s*(\d+\s*[a-zA-Z]?(?:\s*[-/]\s*\d+\s*[a-zA-Z]?)?)""")
        private val STREET_SUFFIX = Regex("""(?i)(straße|strasse|str\.?)(?=\s|$|-)""")

        private val MONTHS =
            listOf(
                "jan(?:uar|uary)?|jän(?:ner)?",
                "feb(?:ruar|ruary)?",
                "m(?:ä|ae)rz|mar(?:ch)?|mrz",
                "apr(?:il)?",
                "mai|may",
                "jun[ie]?",
                "jul[iy]?",
                "aug(?:ust)?",
                "sep(?:t(?:ember)?)?",
                "o[kc]t(?:ober)?",
                "nov(?:ember)?",
                "de[zc](?:ember)?",
            )

        /** Every common spelling of the date [value] (ISO or German, as you entered it). */
        internal fun dateRegex(value: String): Regex? {
            val date =
                listOf("yyyy-MM-dd", "d.M.yyyy", "dd.MM.yyyy", "d.M.yy").firstNotNullOfOrNull { f ->
                    runCatching { LocalDate.parse(value.trim(), DateTimeFormatter.ofPattern(f)) }.getOrNull()
                } ?: return null
            val d = date.dayOfMonth
            val m = date.monthValue
            val day = if (d < 10) "0?$d" else "$d"
            val month = if (m < 10) "0?$m" else "$m"
            val year = "(?:${date.year}|${"%02d".format(date.year % 100)})"
            val name = MONTHS[m - 1]
            val sep = """\s?[./-]\s?"""
            val forms =
                listOf(
                    "$day$sep$month$sep$year",
                    "${date.year}-$month-$day",
                    """$day\.?\s*(?:$name)\.?\s*$year""",
                    """(?:$name)\.?\s+$day(?:st|nd|rd|th)?,?\s+$year""",
                    "$month/$day/$year",
                )
            return Regex(forms.joinToString("|", "(?<![\\d])(?:", ")(?![\\d])"), RegexOption.IGNORE_CASE)
        }

        /** OCR confuses these in numbers. */
        private fun digitOf(c: Char): Char =
            when (c) {
                'o', 'q' -> '0'
                'i', 'l' -> '1'
                'z' -> '2'
                's' -> '5'
                'g' -> '6'
                'b' -> '8'
                else -> c
            }

        private fun same(
            a: Char,
            b: Char,
            number: Boolean,
        ): Boolean = a == b || (number && digitOf(a) == digitOf(b))
    }
}
