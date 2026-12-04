package chiro.core.text

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals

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
}
