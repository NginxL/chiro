package chiro.core.vault

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class FileNamesTest {
    @Test
    fun `a number is added before the extension, within the limit`() {
        assertEquals(
            "2026-03-31 Musterbank - Kontoauszug (2).pdf",
            FileNames.numbered("2026-03-31 Musterbank - Kontoauszug.pdf", 2),
        )
        assertEquals("Notizen (3)", FileNames.numbered("Notizen", 3))

        val long = "2020-03-17 " + "Antrag ".repeat(20).trim()
        val canonical = FileNames.canonical(java.time.LocalDate.of(2020, 3, 17), null, long.drop(11), "pdf")
        assertEquals(FileNames.MAX, canonical.substringBeforeLast('.').length)
        val numbered = FileNames.numbered(canonical, 12)
        assertEquals(FileNames.MAX, numbered.substringBeforeLast('.').length, numbered)
        assertTrue(numbered.endsWith("… (12).pdf"), numbered)
    }

    @Test
    fun `a name is never cut in the middle of a character that is two`() {
        fun whole(name: String): Boolean {
            val stem = name.substringBeforeLast('.')
            return stem.indices.none { stem[it].isHighSurrogate() && stem.getOrNull(it + 1)?.isLowSurrogate() != true }
        }
        // The camera stands where the name is cut: after the date and 87 letters.
        val title = "a".repeat(87) + "\uD83D\uDCF7" + "b".repeat(20)
        val canonical = FileNames.canonical(java.time.LocalDate.of(2020, 3, 17), null, title, "pdf")
        assertTrue(canonical.endsWith("….pdf") && whole(canonical), canonical)
        val numbered = FileNames.numbered("a".repeat(93) + "\uD83D\uDCF7" + "b".repeat(5) + ".pdf", 12)
        assertTrue(numbered.endsWith("… (12).pdf") && whole(numbered), numbered)
    }
}
