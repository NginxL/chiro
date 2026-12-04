package chiro.core.mail

import java.text.Normalizer
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * A mail read as text: a few lines of who, when and what about, and below them what a reader of
 * the mail is shown. The HTML part when there is one, as mail programs show it, else the plain
 * text. What the mail holds and shows no reader (hidden HTML, the plain text beside an HTML part)
 * is kept apart: it never becomes part of the document's text, and the checks read it.
 */
data class MailText(
    /** The lines above the text, a label and a value each. */
    val head: List<Pair<String, String>>,
    /** What a reader of the mail sees, as plain text. */
    val body: String,
    /** What the mail's HTML holds and hides from its reader. */
    val hidden: String,
    /** The form of the text a mail program does not show: the plain text beside an HTML part. */
    val other: String,
    /** Whether the mail's text is longer than what chiro kept of it. */
    val cut: Boolean,
    /**
     * Whether the mail's HTML holds more styles, or more hidden text, than chiro reads: its text
     * may then be hidden from a reader, and is checked as hidden text is.
     */
    val strained: Boolean = false,
) {
    /** Head and body as plain lines, for a printed page. */
    val plain: String
        get() = (head.map { (label, value) -> "$label: $value" } + "" + body + cutLine()).joinToString("\n").trim()

    /**
     * Head and body as the Markdown of a notes file's section. No word of the mail becomes markup:
     * what Markdown, Obsidian or HTML would read as a link, a picture, a tag, a heading, code or an
     * element is written so that it stays the characters it is. A picture a note embeds would be
     * fetched by the program that shows the note, and a block of code may be run by one of its
     * plugins.
     */
    val markdown: String
        get() {
            val lines =
                head.map { (label, value) -> "- **$label:** ${escape(value)}" } + "" +
                    body.lines().map { escape(it) } + cutLine()
            val text = lines.joinToString("\n").trim()
            if (text.length <= MAX_MARKDOWN) return text
            return text.take(MAX_MARKDOWN).substringBeforeLast('\n') + "\n\n" + CUT
        }

    private fun cutLine(): List<String> = if (cut) listOf("", CUT) else emptyList()

    companion object {
        /** The most characters of a mail's text chiro keeps, and of the Markdown made of them. */
        const val MAX_BODY = 200_000
        const val MAX_MARKDOWN = 280_000

        /** The most addresses a line of the head names. */
        private const val MAX_ADDRESSES = 10

        private const val CUT = "(The mail goes on: the rest is in the original.)"

        private val DATE = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm xxx")

        /** [mail] as text; its date in [zone]. Needs the mail's own text ([MailParser.parse] with its body). */
        fun of(
            mail: ParsedMail,
            zone: ZoneId,
        ): MailText {
            val shown = mutableListOf<String>()
            val hidden = mutableListOf<String>()
            val other = mutableListOf<String>()
            var cut = mail.body?.cut == true
            var strained = false

            fun read(
                part: MailBody.Text,
                into: MutableList<String>,
            ) {
                if (!part.html) {
                    into += lines(part.text)
                    return
                }
                val read = MailHtml.text(part.text)
                into += read.visible
                hidden += read.hidden
                if (into === shown && read.cut) cut = true
                if (read.strained) strained = true
            }
            mail.body?.shown?.forEach { read(it, shown) }
            mail.body?.unseen?.forEach { read(it, other) }
            val body = shown.filter { it.isNotBlank() }.joinToString("\n\n")
            val head =
                buildList {
                    add("From" to addresses(mail.from))
                    if (mail.to.isNotEmpty()) add("To" to addresses(mail.to))
                    if (mail.cc.isNotEmpty()) add("Cc" to addresses(mail.cc))
                    mail.date?.let { add("Date" to DATE.format(it.atZone(zone))) }
                    add("Subject" to (mail.subject ?: "(none)"))
                }
            return MailText(
                head,
                body.take(MAX_BODY),
                hidden.filter { it.isNotBlank() }.joinToString("\n").take(MAX_BODY),
                other.filter { it.isNotBlank() }.joinToString("\n").take(MAX_BODY),
                cut = cut || body.length > MAX_BODY,
                strained = strained,
            )
        }

        private fun addresses(list: List<String>): String =
            when {
                list.isEmpty() -> "(none)"
                list.size <= MAX_ADDRESSES -> list.joinToString(", ")
                else -> list.take(MAX_ADDRESSES).joinToString(", ") + " and ${list.size - MAX_ADDRESSES} more"
            }

        /**
         * [text] as the lines of a note: without the characters no reader sees ([MailFiles.seen]),
         * in NFC, each line trimmed, at most one empty line in a row.
         */
        fun lines(text: String): String =
            Normalizer
                .normalize(
                    MailFiles.seen(
                        text
                            .take(MailHtml.MAX_HTML)
                            .replace("\r\n", "\n")
                            .replace('\r', '\n')
                            .replace('\u000C', '\n')
                            .replace('\u2028', '\n')
                            .replace('\u2029', '\n')
                            .replace('\t', ' '),
                        lineBreaks = true,
                    ),
                    Normalizer.Form.NFC,
                ).lines()
                .joinToString("\n") { it.trim() }
                .replace(Regex("""\n{3,}"""), "\n\n")
                .trim()
                .take(MailHtml.MAX_TEXT)

        private val RULE = Regex("""[-=]+""")

        /**
         * One line of a mail's text as Markdown that reads as those characters and nothing more.
         * A backslash goes before what would start markup: a link, a picture or an embed (`[`), an
         * element (`<`), a tag or a heading (`#`), code (a backtick, or tildes in a row), a formula
         * (`$`), an Obsidian comment (`%%`), a template command (`<%`), and a field a note's
         * queries would read (`key:: value`). Stars in a row are kept from making bold: the lines
         * above the text are told from the text by their bold labels.
         */
        fun escape(line: String): String {
            val out = StringBuilder(line.length + 16)
            for ((i, c) in line.withIndex()) {
                val before = line.getOrNull(i - 1)
                val after = line.getOrNull(i + 1)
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
            }
            // A line of dashes or of equals signs makes a heading of the line above it.
            return if (RULE.matches(out)) "\\$out" else out.toString()
        }
    }
}
