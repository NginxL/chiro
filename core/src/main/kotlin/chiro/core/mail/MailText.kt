package chiro.core.mail

import chiro.core.text.NoteText
import chiro.core.vault.FileNames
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
     * Whether the mail's HTML holds more styles than chiro reads: its text may then be hidden from
     * a reader, and is checked as hidden text is.
     */
    val strained: Boolean = false,
    /**
     * Whether the mail holds more text it shows no reader than chiro read of it ([hidden], [other]):
     * what lies behind the cut was checked by nothing.
     */
    val unread: Boolean = false,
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
            return cut(text) + "\n\n" + CUT
        }

    /**
     * The first [MAX_MARKDOWN] characters of [text], up to the end of a line where one ends near
     * there: one long line is cut in the line, not left out. Never half of a character that is
     * two, and never the backslash alone of an escaped character.
     */
    private fun cut(text: String): String {
        val most = FileNames.whole(text, MAX_MARKDOWN)
        val line = most.lastIndexOf('\n')
        if (line >= most.length - LAST_LINE) return most.substring(0, line)
        val backslashes = most.length - most.trimEnd('\\').length
        return if (backslashes % 2 == 1) most.dropLast(1) else most
    }

    private fun cutLine(): List<String> = if (cut) listOf("", CUT) else emptyList()

    companion object {
        /** The most characters of a mail's text chiro keeps, and of the Markdown made of them. */
        const val MAX_BODY = 200_000
        const val MAX_MARKDOWN = 280_000

        /** How far back from the cut a line's end is looked for. */
        private const val LAST_LINE = 2_000

        /**
         * The most characters chiro reads of the text a mail shows no reader. More than of the
         * text it keeps: this text is only checked, and a check that stops early is none.
         */
        const val MAX_UNSEEN = 1_000_000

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
            // A text part cut or left out at the parser's limit may be one no reader is shown.
            var unread = cut

            fun read(
                part: MailBody.Text,
                into: MutableList<String>,
            ) {
                if (!part.html) {
                    val read = lines(part.text)
                    into += read
                    // Cut where the text was: what a reader is not shown lies unread behind it.
                    if (into !== shown && (part.text.length > MailHtml.MAX_HTML || read.length >= MailHtml.MAX_TEXT)) {
                        unread = true
                    }
                    return
                }
                val read = MailHtml.text(part.text)
                into += read.visible
                hidden += read.hidden
                if (into === shown && read.cut) cut = true
                if (read.strained) strained = true
                if (read.unread || (into !== shown && read.cut)) unread = true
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
            val concealed = hidden.filter { it.isNotBlank() }.joinToString("\n")
            val beside = other.filter { it.isNotBlank() }.joinToString("\n")
            return MailText(
                head,
                FileNames.whole(body, MAX_BODY),
                concealed.take(MAX_UNSEEN),
                beside.take(MAX_UNSEEN),
                cut = cut || body.length > MAX_BODY,
                strained = strained,
                unread = unread || concealed.length > MAX_UNSEEN || beside.length > MAX_UNSEEN,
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

        /**
         * One line of a mail's text as Markdown that reads as those characters and nothing more
         * ([NoteText.escape]). The lines above the text are told from the text by their bold
         * labels, which is one reason stars in a row are kept from making bold.
         */
        fun escape(line: String): String = NoteText.escape(line)
    }
}
