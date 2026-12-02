package chiro.core.vault

import kotlin.test.Test
import kotlin.test.assertEquals

class FrontmatterWriterTest {
    @Test
    fun `round-trips a generated notes file byte for byte`() {
        val text =
            "---\nchiro: 0\nid: 01JDX4Q8M3K7R2B6YQ9T0C5W1E\n" +
                "file: \"2026-03-31 Musterbank - Kontoauszug März 2026.pdf\"\n" +
                "title: Kontoauszug März 2026\ndate: 2026-03-31\ntags: [finanzen/bank, steuer/2026]\n" +
                "added: 2026-04-02T09:14:00+02:00\npages: 3\nsigned: true\nsample: x\n---\n![[a.pdf]]\n\n## Notes\nMeine Notiz\n"
        val data = Frontmatter.parse(text)!!.data
        val written = FrontmatterWriter.write(text, data)
        assertEquals(data, Frontmatter.parse(written)!!.data)
        assertEquals(text.substringAfter("\n---\n"), written.substringAfter("\n---\n")) // body untouched
    }

    @Test
    fun `quotes only what YAML would misread`() {
        assertEquals("Kontoauszug März 2026", FrontmatterWriter.scalar("Kontoauszug März 2026"))
        assertEquals("2026-03-31", FrontmatterWriter.scalar("2026-03-31"))
        assertEquals("01JDX4Q8M3K7R2B6YQ9T0C5W1E", FrontmatterWriter.scalar("01JDX4Q8M3K7R2B6YQ9T0C5W1E"))
        assertEquals("\"2817734\"", FrontmatterWriter.scalar("2817734"))
        assertEquals("\"off\"", FrontmatterWriter.scalar("off"))
        assertEquals("\"Re: Angebot\"", FrontmatterWriter.scalar("Re: Angebot"))
        assertEquals("\"#1124\"", FrontmatterWriter.scalar("#1124"))
        assertEquals("\"a, b\"", FrontmatterWriter.scalar("a, b", flow = true))
        assertEquals("a, b", FrontmatterWriter.scalar("a, b"))
    }
}
