package chiro.core.classify

import chiro.core.knownsecrets.KnownSecrets

/**
 * Replaces personal data with fixed placeholders before a name or excerpt leaves the server,
 * until PII detection lands: first the known [secrets] as `<PERSON>`,
 * `<IBAN>` and so on, then the [names] you list (each word, also run together with others:
 * "MaxMustermann"), IBANs, e-mail addresses, street addresses, postcodes, and numbers of six
 * digits or more (customer, contract, insurance, account and phone numbers). Dates stay:
 * "2024-03-15" and "20240315" say when, not who.
 */
class Redactor(
    names: List<String> = emptyList(),
    private val secrets: KnownSecrets = KnownSecrets.EMPTY,
) {
    private val nameWords =
        names
            .flatMap { name -> WORD.findAll(name).map { it.value } }
            .filter { it.length >= 3 }
            .distinct()
            .sortedByDescending { it.length }
            .map { Regex(Regex.escape(it), RegexOption.IGNORE_CASE) }

    fun redact(text: String): String {
        var out = known(text)
        for ((pattern, placeholder) in PATTERNS) out = pattern.replace(out, placeholder)
        out =
            NUMBER.replace(out) { m -> if (m.value.count(Char::isDigit) >= 6 && !isDate(m.value)) "<NUM>" else m.value }
        for (word in nameWords) out = word.replace(out, NAME)
        return out
    }

    private fun known(text: String): String {
        val found = secrets.find(text)
        if (found.isEmpty()) return text
        val sb = StringBuilder(text)
        for (m in found.asReversed()) sb.replace(m.start, m.end, "<${m.type.placeholder}>")
        return sb.toString()
    }

    private fun isDate(value: String): Boolean {
        val digits = value.filter(Char::isDigit)
        if (digits.length != 8) return false
        val y = digits.take(4).toInt()
        val m = digits.substring(4, 6).toInt()
        val d = digits.substring(6, 8).toInt()
        return y in 1900..2099 && m in 1..12 && d in 1..31
    }

    companion object {
        const val NAME = "<NAME>"
        private val WORD = Regex("""\p{L}+""")

        /** Digits, possibly in groups separated by single spaces or slashes: "0151 2345678". */
        private val NUMBER = Regex("""(?<![\d<])\+?\d(?:[ /]?\d)+(?![\d>])""")

        private val PATTERNS =
            listOf(
                Regex("""\b[A-Z]{2}\d{2}(?: ?[A-Z0-9]{4}){3,7}(?: ?[A-Z0-9]{1,4})?\b""") to "<IBAN>",
                Regex("""[\w.+-]+@[\w-]+(\.[\w-]+)+""") to "<EMAIL>",
                Regex(
                    """\p{L}[\p{L}.-]*(straße|strasse|str\.|weg|allee|platz|gasse|ring|damm|ufer)\s*\d+\s?[a-zA-Z]?\b""",
                    RegexOption.IGNORE_CASE,
                ) to "<ADDRESS>",
                Regex("""\b\d{5}(?=\s+\p{Lu})""") to "<POSTCODE>",
            )
    }
}
