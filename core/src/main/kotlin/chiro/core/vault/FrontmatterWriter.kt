package chiro.core.vault

/**
 * Writes frontmatter back into a Markdown file: the keys in the order given, values as plain
 * YAML scalars where that is unambiguous, the body untouched. Unknown keys survive because the
 * caller passes the whole map back (ownership).
 */
object FrontmatterWriter {
    fun write(
        text: String,
        data: Map<String, Any?>,
    ): String {
        val body = Frontmatter.parse(text)?.body ?: text
        return "---\n" + data.entries.joinToString("") { (key, value) -> emit(key, value, 0) } + "---\n" + body
    }

    private fun emit(
        key: String,
        value: Any?,
        indent: Int,
    ): String {
        val pad = " ".repeat(indent)
        return when (value) {
            null -> ""
            is Map<*, *> ->
                "$pad$key:\n" +
                    value.entries.joinToString("") { (k, v) -> emit(k.toString(), v, indent + 2) }
            is List<*> -> "$pad$key: " + value.joinToString(", ", "[", "]") { scalar(it, flow = true) } + "\n"
            else -> "$pad$key: ${scalar(value)}\n"
        }
    }

    /** [flow]: inside `[a, b]`, where commas and brackets need quoting too. */
    fun scalar(
        value: Any?,
        flow: Boolean = false,
    ): String =
        when (value) {
            null -> "null"
            is Boolean, is Number -> value.toString()
            else ->
                value.toString().let {
                    if (needsQuotes(it) ||
                        (flow && it.any { c -> c in ",[]{}" })
                    ) {
                        quote(it)
                    } else {
                        it
                    }
                }
        }

    private val ambiguous = setOf("true", "false", "yes", "no", "on", "off", "y", "n", "null", "~")
    private val number =
        Regex(
            """^[-+]?(\d[\d_]*)?(\.\d+)?([eE][-+]?\d+)?$|^0x[0-9a-fA-F]+$|^0o[0-7]+$|^[-+]?\.(inf|Inf|INF)$|^\.(nan|NaN|NAN)$""",
        )

    /** Plain is fine unless YAML would read the text as something else, or it breaks the line's syntax. */
    private fun needsQuotes(text: String): Boolean =
        text.isEmpty() ||
            text.lowercase() in ambiguous ||
            number.matches(text) ||
            text.first() in "-?:,[]{}#&*!|>'\"%@`" ||
            text.first().isWhitespace() ||
            text.last().isWhitespace() ||
            ": " in text ||
            " #" in text ||
            text.endsWith(":") ||
            text.any { it == '\n' || it == '\t' }

    private fun quote(text: String) =
        "\"" + text.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n") + "\""
}
