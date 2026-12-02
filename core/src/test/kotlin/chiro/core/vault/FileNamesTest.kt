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
}
