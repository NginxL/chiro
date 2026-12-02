package chiro.core.vault

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class FrontmatterTest {
    @Test
    fun `splits frontmatter from the body`() {
        val fm = assertNotNull(Frontmatter.parse("---\nchiro: 0\ntitle: Brief\n---\n![[a.pdf]]\n"))
        assertEquals(mapOf("chiro" to 0, "title" to "Brief"), fm.data)
        assertEquals("![[a.pdf]]\n", fm.body)
    }

    @Test
    fun `reads YAML 1_2 so values stay what they look like`() {
        val fm = assertNotNull(Frontmatter.parse("---\nwrite_mode: off\ndate: 2026-03-31\nlang: [no]\n---\n"))
        assertEquals("off", fm.data["write_mode"])
        assertEquals("2026-03-31", fm.data["date"])
        assertEquals(listOf("no"), fm.data["lang"])
    }

    @Test
    fun `accepts CRLF line endings and a byte order mark`() {
        assertEquals(
            "x",
            assertNotNull(Frontmatter.parse(Char(0xFEFF) + "---\r\ntitle: x\r\n---\r\nbody")).data["title"],
        )
    }

    @Test
    fun `no frontmatter is null, broken frontmatter is an error`() {
        assertNull(Frontmatter.parse("# Notizen\n"))
        assertFailsWith<FrontmatterException> { Frontmatter.parse("---\ntitle: [unclosed\n---\n") }
        assertFailsWith<FrontmatterException> { Frontmatter.parse("---\n- a list\n---\n") }
        assertFailsWith<FrontmatterException> { Frontmatter.parse("---\nid: a\nid: b\n---\n") }
    }
}
