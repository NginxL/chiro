package chiro.core.text

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Text chiro did not write, made fit for a notes file. A notes file is Markdown, and the program
 * that shows it (Obsidian, and the plugins its owner added) acts on what it reads there: it
 * fetches a picture a note embeds, runs a block of code or a query, fills in a template command.
 * What a scan shows, what a mail says, a file's name and a letterhead are a stranger's words.
 * Written through here, they stay the characters they are.
 */
object NoteText {
    private val RULE = Regex("""[-=]+""")

    /**
     * One line of text as Markdown that reads as those characters and nothing more. A backslash
     * goes before what would start markup: a link, a picture or an embed (`[`), an element (`<`),
     * a tag or a heading (`#`), code (a backtick, or tildes in a row), a formula (`$`), an
     * Obsidian comment (`%%`), a template command (`<%`), and a field a note's queries would read
     * (`key:: value`). Stars in a row are kept from making bold, and so are underscores in a row
     * that touch a word: a line drawn of them to write on (`Name: ______`) stays as it is.
     *
     * The list names what starts markup, not every sign: a text with a backslash before each
     * full stop and comma would be found by no search of the vault's files.
     */
    fun escape(line: String): String {
        val out = StringBuilder(line.length + 16)
        var i = 0
        while (i < line.length) {
            val c = line[i]
            val before = line.getOrNull(i - 1)
            val after = line.getOrNull(i + 1)
            if (c == '_' && after == '_') {
                // A run of underscores makes bold where it touches a word on either side.
                var end = i
                while (end < line.length && line[end] == '_') end++
                val touches =
                    (before != null && !before.isWhitespace()) || (end < line.length && !line[end].isWhitespace())
                repeat(end - i) { out.append(if (touches) "\\_" else "_") }
                i = end
                continue
            }
            val markup =
                when (c) {
                    '\\', '`', '[', '<', '#', '$' -> true
                    '%' -> before == '%' || before == '<' || after == '%'
                    '~' -> before == '~' || after == '~'
                    '*' -> before == '*' || after == '*'
                    ':' -> before == ':'
                    else -> false
                }
            if (markup) out.append('\\')
            out.append(c)
            i++
        }
        // A line of dashes or of equals signs makes a heading of the line above it.
        return if (RULE.matches(out)) "\\$out" else out.toString()
    }

    /**
     * [text] for the head of a notes file (a title, a sender, a file's name) without the opening
     * of a template command: a note program's plugin that fills in new notes runs `<%` wherever it
     * stands in the file, and no backslash stops it. A blank between the two characters does.
     */
    fun inert(text: String): String = text.replace("<%", "< %")

    /** [value] of a notes file's head with every text in it made [inert]: one value, or a list of them. */
    fun inert(value: JsonElement): JsonElement =
        when (value) {
            is JsonPrimitive -> if (value.isString) JsonPrimitive(inert(value.content)) else value
            is JsonArray -> JsonArray(value.map { inert(it) })
            is JsonObject -> JsonObject(value.mapValues { inert(it.value) })
        }
}
