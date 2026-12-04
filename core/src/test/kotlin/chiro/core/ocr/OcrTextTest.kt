package chiro.core.ocr

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class OcrTextTest {
    private val notes =
        """
        |---
        |chiro: 0
        |---
        |![[IMG_4711.jpg]]
        |
        |## Notes
        |Mine.
        |
        |## Later
        |Also mine.
        |
        """.trimMargin()

    @Test
    fun `cleans OCR output for a notes file`() {
        assertEquals(
            "Apotheke am Markt\n\n\\# 3 Ibuprofen\nSumme 12,40",
            OcrText.clean("Apotheke am Markt  \r\n\n\n\n# 3 Ibuprofen\u000CSumme 12,40\n\n"),
        )
        // Cleaning twice changes nothing: undo and redo write the same text.
        assertEquals(OcrText.clean("# a\n\n\nb"), OcrText.clean(OcrText.clean("# a\n\n\nb")))
    }

    @Test
    fun `OCR text goes into the section as the characters it is`() {
        val read =
            "Apotheke am Markt  \r\n# 3 Ibuprofen\n\n\n\n![](https://example.org/pixel.png)\n" +
                "```dataviewjs\n<%* tp.user.run() %>\n## Later\nSumme 12,40\n"
        val written =
            "Apotheke am Markt\n\\# 3 Ibuprofen\n\n!\\[](https://example.org/pixel.png)\n" +
                "\\`\\`\\`dataviewjs\n\\<\\%* tp.user.run() %>\n\\#\\# Later\nSumme 12,40"
        assertEquals(written, OcrText.inert(read))
        // Cleaned text, as a result that waited holds it, is written the same: one backslash before a leading #.
        assertEquals(written, OcrText.inert(OcrText.clean(read)))
        // A heading in the text does not end the section, and what is set is what is read.
        val withText = OcrText.set(notes, OcrText.inert(read))
        assertEquals(written, OcrText.of(withText))
        assertEquals(withText, OcrText.set(withText, OcrText.of(withText)!!))
    }

    @Test
    fun `sets, reads and removes the section, leaving yours alone`() {
        assertNull(OcrText.of(notes))
        val withText = OcrText.set(notes, "Summe 12,40")
        assertEquals(notes.trimEnd() + "\n\n## Extracted text\nSumme 12,40\n", withText)
        assertEquals("Summe 12,40", OcrText.of(withText))

        // In place, before a section of yours that follows it.
        val between = notes.replace("## Later", "## Extracted text\nold\n\n## Later")
        val replaced = OcrText.set(between, "new")
        assertEquals("new", OcrText.of(replaced))
        assertEquals(true, replaced.contains("new\n\n## Later\nAlso mine."))
        assertEquals(notes, OcrText.remove(replaced))
        assertEquals(notes, OcrText.remove(withText))
    }
}
