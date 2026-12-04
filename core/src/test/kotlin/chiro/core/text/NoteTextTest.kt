package chiro.core.text

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class NoteTextTest {
    @Test
    fun `a line stays the characters it is`() {
        val lines =
            mapOf(
                // What a note program would fetch, run or hide.
                "![](https://example.org/pixel.png)" to "!\\[](https://example.org/pixel.png)",
                "![[Vertrag.pdf]]" to "!\\[\\[Vertrag.pdf]]",
                "```dataviewjs" to "\\`\\`\\`dataviewjs",
                "~~~js" to "\\~\\~\\~js",
                "`= this.file.name`" to "\\`= this.file.name\\`",
                "<%* tp.user.run() %>" to "\\<\\%* tp.user.run() %>",
                "<img src=x onerror=y>" to "\\<img src=x onerror=y>",
                "%%unseen%%" to "\\%\\%unseen\\%\\%",
                "betrag:: 12" to "betrag:\\: 12",
                "# Rechnung #1124" to "\\# Rechnung \\#1124",
                "\$x\$" to "\\\$x\\\$",
                "**fett**" to "\\*\\*fett\\*\\*",
                // Underscores make bold as stars do; a line drawn of them to write on makes nothing.
                "- __From:__ bank@beispiel.example" to "- \\_\\_From:\\_\\_ bank@beispiel.example",
                "a__b" to "a\\_\\_b",
                "___fett___" to "\\_\\_\\_fett\\_\\_\\_",
                "Name: ________ Datum: ____" to "Name: ________ Datum: ____",
                "____" to "____",
                "datei_name_2026.pdf" to "datei_name_2026.pdf",
                "---" to "\\---",
                "====" to "\\====",
                "a \\[b]" to "a \\\\\\[b]",
                // What a letter is made of stays as it is: a search of the files finds it.
                "Summe: 12,40 EUR (inkl. 19 % USt.) *" to "Summe: 12,40 EUR (inkl. 19 % USt.) *",
                "Kettenweg 8 - 12345 Musterstadt, Tel. 0123/456" to "Kettenweg 8 - 12345 Musterstadt, Tel. 0123/456",
                "" to "",
            )
        for ((line, written) in lines) assertEquals(written, NoteText.escape(line), line)
    }

    @Test
    fun `a head's value never opens a template command`() {
        assertEquals("< %* tp.user.run() %> Rechnung", NoteText.inert("<%* tp.user.run() %> Rechnung"))
        assertEquals("<< %< %", NoteText.inert("<<%<%"))
        assertEquals("100 % <b>", NoteText.inert("100 % <b>"))
        // Twice is once: a value that was made inert stays as it is.
        assertEquals(NoteText.inert("a<%b"), NoteText.inert(NoteText.inert("a<%b")))

        assertEquals(JsonPrimitive("< %x"), NoteText.inert(JsonPrimitive("<%x")))
        assertEquals(
            JsonArray(listOf(JsonPrimitive("bank"), JsonPrimitive("< %y"))),
            NoteText.inert(JsonArray(listOf(JsonPrimitive("bank"), JsonPrimitive("<%y")))),
        )
        // What is no text is left alone.
        assertEquals(JsonPrimitive(true), NoteText.inert(JsonPrimitive(true)))
        assertEquals(JsonPrimitive(3), NoteText.inert(JsonPrimitive(3)))
    }

    @Test
    fun `a client's Markdown keeps its formatting and nothing else`() {
        val lines =
            mapOf(
                // Formatting stays what it is.
                "## Zusammenfassung" to "## Zusammenfassung",
                "Telefonat mit der **Musterversicherung** am 12.03." to
                    "Telefonat mit der **Musterversicherung** am 12.03.",
                "_kursiv_, __fett__ und ~~gestrichen~~" to "_kursiv_, __fett__ und ~~gestrichen~~",
                "- Kündigung zum 30.06. bestätigt" to "- Kündigung zum 30.06. bestätigt",
                "  1. erster Schritt" to "  1. erster Schritt",
                "- [ ] Zählerstand prüfen" to "- [ ] Zählerstand prüfen",
                "> - [x] ### Erledigt" to "> - [x] ### Erledigt",
                "| Monat | Betrag |" to "| Monat | Betrag |",
                "---" to "---",
                "Siehe [das Formular](https://example.org/formular?id=7#teil)." to
                    "Siehe [das Formular](https://example.org/formular?id=7#teil).",
                "- [x](https://example.org/x)" to "- [x](https://example.org/x)",
                "[Vermieter](mailto:vermieter@beispiel.example)" to "[Vermieter](mailto:vermieter@beispiel.example)",
                // What a note program would fetch, embed or open.
                "![](https://example.org/pixel.png)" to "!\\[](https://example.org/pixel.png)",
                "![Bild](https://example.org/p.png?d=1)" to "!\\[Bild](https://example.org/p.png?d=1)",
                "\\![x](https://example.org/p.png)" to "\\!\\[x](https://example.org/p.png)",
                "[![x](https://example.org/p.png)](https://example.org)" to
                    "\\[!\\[x](https://example.org/p.png)](https://example.org)",
                "![[Vertrag.pdf]]" to "!\\[\\[Vertrag.pdf]]",
                "[[Steuer 2025]]" to "\\[\\[Steuer 2025]]",
                "<https://example.org>" to "\\<https://example.org>",
                "[öffnen](obsidian://open?vault=x)" to "\\[öffnen](obsidian://open?vault=x)",
                "[a](javascript:alert(1))" to "\\[a](javascript:alert(1))",
                "[a](https://example.org/<%x%>)" to "\\[a](https://example.org/\\<\\%x%>)",
                "[a](https://example.org/a%%b)" to "\\[a](https://example.org/a\\%\\%b)",
                "[a](https://example.org/k::v)" to "\\[a](https://example.org/k:\\:v)",
                "[a](https://example.org/`x`)" to "\\[a](https://example.org/\\`x\\`)",
                "> [!warning] Achtung" to "> \\[!warning] Achtung",
                "[^1]: Fußnote" to "\\[^1]: Fußnote",
                "[ref]: https://example.org" to "\\[ref]: https://example.org",
                // What would run.
                "```dataviewjs" to "\\`\\`\\`dataviewjs",
                "~~~js" to "\\~\\~\\~js",
                "a ~~~~ b" to "a \\~\\~\\~\\~ b",
                "`= this.file.name`" to "\\`= this.file.name\\`",
                "`\$= dv.pages()`" to "\\`\\\$= dv.pages()\\`",
                "<%* tp.user.run() %>" to "\\<\\%* tp.user.run() %>",
                "<img src=x onerror=y>" to "\\<img src=x onerror=y>",
                "<iframe src=\"https://example.org\"></iframe>" to "\\<iframe src=\"https://example.org\">\\</iframe>",
                // What would hide, tag or query.
                "%%versteckt%%" to "\\%\\%versteckt\\%\\%",
                "betrag:: 12" to "betrag:\\: 12",
                "Rechnung #1124 #steuer" to "Rechnung \\#1124 \\#steuer",
                "#steuer" to "\\#steuer",
                "####### sieben" to "\\#\\#\\#\\#\\#\\#\\# sieben",
                "\$x^2\$" to "\\\$x^2\\\$",
                // Markdown's own escape stays as written; a backslash before anything else is a character.
                "a \\[b]" to "a \\[b]",
                "Rechnung \\#1124" to "Rechnung \\#1124",
                "\\<% tp.file.title %>" to "\\<\\% tp.file.title %>",
                "<\\%x" to "\\<\\%x",
                "\\%%versteckt" to "\\%\\%versteckt",
                "betrag:\\: 12" to "betrag:\\: 12",
                "\\\\`code`" to "\\\\\\`code\\`",
                "\\~~~js" to "\\~~~js",
                "C:\\Daten\\" to "C:\\\\Daten\\\\",
                "" to "",
            )
        for ((line, written) in lines) assertEquals(written, NoteText.formatted(line), line)
        assertEquals(
            "\\`\\`\\`dataviewjs\ndv.pages()\n\\`\\`\\`\n# Titel",
            NoteText.formatted("```dataviewjs\r\ndv.pages()\r```\n# Titel"),
        )
    }

    /** Whatever a client writes, nothing in it starts code, an element, an embed, a comment or a field. */
    @Test
    fun `no client text gets markup past the escape`() {
        val parts =
            "<,%,`,~,[,],(,),!,$,:,#,\\,*,_, ,a,-,>,|,1.,\n,\r,[ ] ,https://example.org/,mailto:a@example.org,](,<%,%%,::"
                .split(',')
        val random = Random(20261204)
        repeat(5_000) {
            val text = (0 until random.nextInt(1, 40)).joinToString("") { parts[random.nextInt(parts.size)] }
            val out = NoteText.formatted(text)
            assertFalse("<%" in out || "%%" in out || "::" in out, "$text -> $out")
            // Written through again, as a note a client edits is, it stays as it is.
            assertEquals(out, NoteText.formatted(out), text)
            for ((i, c) in out.withIndex()) {
                val escaped = (i - 1 downTo 0).takeWhile { out[it] == '\\' }.count() % 2 == 1
                if (c in "`<$") assertTrue(escaped, "$text -> $out at $i")
                if (c == '[' && !escaped) {
                    val box = out.startsWith("[ ]", i) || out.startsWith("[x]", i) || out.startsWith("[X]", i)
                    val link = keptLink.find(out, i)?.range?.first == i && out.getOrNull(i - 1) != '!'
                    assertTrue(box || link, "$text -> $out at $i")
                }
            }
        }
    }

    private val keptLink = Regex("""\[[^\[\]\n]+]\((https?://|mailto:)[A-Za-z0-9\-._~:/?#@!&'*+,;=%]+\)""")
}
