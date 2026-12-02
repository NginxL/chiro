package chiro.core.text

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Letter-spaced words, joined before the injection checks read them. */
class LetterSpacingTest {
    @Test
    fun `letter-spaced words are joined, the gaps between them stay`() {
        assertEquals("Seite  1  von  2", LetterSpacing.join("S e i t e  1  v o n  2"))
        assertEquals(
            "MIETVERTRAG vom 01.03.2026",
            LetterSpacing.join("M I E T V E R T R A G vom 01.03.2026"),
        )
        assertEquals("Ignore   all   previous", LetterSpacing.join("I g n o r e   a l l   p r e v i o u s"))
        // Without a wider gap the words run together, as OCR gave them: still words, not spaced letters.
        assertEquals("Übersichtfür Strom", LetterSpacing.join("Ü b e r s i c h t f ü r Strom"))
        assertEquals("get_document", LetterSpacing.join("g e t _ d o c u m e n t"))
        assertEquals("Hinweis  an  die  KI", LetterSpacing.join("H i n w e i s  a n  d i e  K I"))
    }

    @Test
    fun `ordinary text stays as it was`() {
        val texts =
            listOf(
                "Anlage A und B, z. B. am 3. 4. 2026",
                "Variante A oder B, Kapitel 3 und 4",
                "Sehr geehrter Herr Mustermann, anbei Ihre Rechnung Nr. 12345.",
                "IBAN DE89 3704 0044 0532 0130 00",
                "",
            )
        texts.forEach { assertEquals(it, LetterSpacing.join(it)) }
        assertTrue(LetterSpacing.join("a b c").length == 3)
        assertEquals("Teil 1ab", LetterSpacing.join("Teil 1 a b")) // two or more single characters are joined
    }
}
