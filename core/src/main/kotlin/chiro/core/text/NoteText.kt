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
     * The start of a line that [formatted] keeps as written: quote marks, list marks (`-`, `+`,
     * `*`, `1.`, `1)`) with the blank after them, a task's box, and a heading's hashes.
     */
    private val BLOCK =
        Regex(
            """^(?:[ \t]*(?:>|[-+*](?=[ \t])|\d{1,9}[.)](?=[ \t])))*[ \t]*(?:\[[ xX]](?=[ \t]|$)[ \t]*)?(?:#{1,6}(?=[ \t]|$))?""",
        )

    /**
     * A link [formatted] keeps: `[text](address)`, the text without brackets, the address one of a
     * web page or a mail address, without blanks and without a sign that starts markup.
     *
     * The text is read as Markdown reads it: a backslash and the sign of punctuation after it are
     * one escaped sign, and the text ends at the first `]` that is not. A backslash right before the
     * `]` escapes it, so that `]` closes nothing and the next `](…)` on the line, with any address,
     * would close the link instead: such a text matches no link here, and its `[` gets a backslash.
     * A lone backslash, before anything else, matches nothing either.
     */
    private val LINK =
        Regex("""\[(?:[^\[\]\\\n]|\\[!-/:-@\[-`{-~])+]\(((https?://|mailto:)[A-Za-z0-9\-._~:/?#@!&'*+,;=%]+)\)""")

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
        val out = written(line, 0, formatting = false)
        // A line of dashes or of equals signs makes a heading of the line above it.
        return if (RULE.matches(out)) "\\$out" else out
    }

    /**
     * [text], Markdown an AI client wrote, as Markdown that keeps its formatting and nothing else.
     * Headings, bold, italics and strikethrough, lists and task boxes, quotes, tables, rules, and
     * links to a web page or a mail address stay what they are. Everything else that starts markup
     * gets its backslash as in [escape]: code of every kind, so that no plugin finds a block or a
     * query of its own to run; an element, and with it a template command (`<%`); a picture or
     * any other embed, a link into the vault (`[[`), a tag, a formula, a comment and a field.
     *
     * What stays is a list of what may stay, not of what may not: a plugin chiro does not know
     * finds no code in the text either. A link stays only to an address that cannot hold a sign
     * that would start markup.
     *
     * A backslash the text has before a sign of punctuation stays with that sign: it is Markdown's
     * own escape, and the sign is the character it is either way. So a text written through here
     * reads the same when it is written through here again, as a note a client edits is: the
     * client reads the note with its backslashes and sends them back.
     */
    fun formatted(text: String): String =
        text
            .replace("\r\n", "\n")
            .replace('\r', '\n')
            .split('\n')
            .joinToString("\n") { line ->
                // A quote's and a list's marks, a task's box and a heading's hashes, as written.
                val start =
                    BLOCK
                        .find(line)
                        ?.range
                        ?.last
                        ?.plus(1) ?: 0
                line.substring(0, start) + written(line, start, formatting = true)
            }

    /** The signs a backslash escapes in Markdown: every ASCII sign of punctuation. */
    private const val PUNCTUATION = """!"#$%&'()*+,-./:;<=>?@[\]^_`{|}~"""

    /**
     * [line] from [from] on, with a backslash before what starts markup. [formatting] leaves bold,
     * italics and strikethrough, the opening bracket of a link [formatted] keeps, and a backslash
     * the line has before a sign of punctuation, with that sign.
     */
    private fun written(
        line: String,
        from: Int,
        formatting: Boolean,
    ): String {
        // Where a kept link opens, and where its address starts and ends: the address is copied as it is.
        val opens = HashSet<Int>()
        val addresses = HashMap<Int, Int>()
        if (formatting) {
            for (link in LINK.findAll(line, from)) {
                val address = link.groups[1]!!
                // A picture's link opens with `![`; `%%` and `::` would start a comment or a field.
                if (line.getOrNull(link.range.first - 1) == '!' ||
                    "%%" in address.value ||
                    "::" in address.value
                ) {
                    continue
                }
                opens += link.range.first
                addresses[address.range.first - 1] = link.range.last + 1
            }
        }
        val out = StringBuilder(line.length - from + 16)
        var i = from
        while (i < line.length) {
            val end = addresses[i]
            if (end != null) {
                out.append(line, i, end)
                i = end
                continue
            }
            val c = line[i]
            val before = line.getOrNull(i - 1)
            val after = line.getOrNull(i + 1)
            if (c == '\\' && formatting && after != null && after in PUNCTUATION) {
                // Already escaped: the sign after it starts nothing, and the pair stays as it is.
                out.append(c).append(after)
                i += 2
                continue
            }
            if (c == '_' && after == '_' && !formatting) {
                // A run of underscores makes bold where it touches a word on either side.
                var end = i
                while (end < line.length && line[end] == '_') end++
                val touches =
                    (before != null && !before.isWhitespace()) || (end < line.length && !line[end].isWhitespace())
                repeat(end - i) { out.append(if (touches) "\\_" else "_") }
                i = end
                continue
            }
            if (c == '~' && formatting) {
                // One or two tildes strike a text through; three or more open a block of code.
                var end = i
                while (end < line.length && line[end] == '~') end++
                repeat(end - i) { out.append(if (end - i < 3) "~" else "\\~") }
                i = end
                continue
            }
            val markup =
                when (c) {
                    '[' -> i !in opens
                    '\\', '`', '<', '#', '$' -> true
                    '%' -> before == '%' || before == '<' || after == '%'
                    '~' -> before == '~' || after == '~'
                    '*' -> !formatting && (before == '*' || after == '*')
                    ':' -> before == ':'
                    else -> false
                }
            if (markup) out.append('\\')
            out.append(c)
            i++
        }
        return out.toString()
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
