package chiro.core.policy

/**
 * Glob patterns for rule matches: `*` matches within one `/` segment, `**` across segments,
 * `?` one character. Case-sensitive, like the vault's paths and tags.
 */
class Glob(
    pattern: String,
) {
    private val regex: Regex =
        buildString {
            var i = 0
            while (i < pattern.length) {
                val c = pattern[i]
                when {
                    c == '*' && pattern.getOrNull(i + 1) == '*' -> {
                        append(".*")
                        i++
                    }
                    c == '*' -> append("[^/]*")
                    c == '?' -> append("[^/]")
                    else -> append(Regex.escape(c.toString()))
                }
                i++
            }
        }.toRegex()

    fun matches(value: String) = regex.matches(value)
}
