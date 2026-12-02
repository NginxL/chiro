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
