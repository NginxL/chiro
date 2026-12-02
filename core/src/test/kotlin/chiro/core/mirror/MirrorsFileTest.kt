package chiro.core.mirror

import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** `mirrors.yaml` edited line by line: comments and unknown keys stay. */
class MirrorsFileTest {
    private val laptop =
        Mirror(
            "laptop",
            "open",
            listOf("10-19"),
            active = true,
            syncTool = "syncthing",
            created = "2026-12-01T10:00:00Z",
        )

    private val written =
        """
        chiro: 0
        # The phone gets less than the laptop.
        mirrors:
          - name: phone
            tier_limit: open   # only Open
            areas:
              - "10-19"
              - "50-59"
            active: true
            sync_tool: pcloud
            colour: blue
            created: 2026-11-30T08:00:00+01:00
        """.trimIndent() + "\n"

    @Test
    fun `a mirror goes into an empty list, and its name is never used twice`() {
        val text = MirrorsFile.add(MirrorsFile.EMPTY, laptop)
        assertEquals(listOf(laptop), MirrorRegistry.parse(text).mirrors)
        assertContains(text, "areas: [\"10-19\"]")
        assertFailsWith<IllegalArgumentException> { MirrorsFile.add(text, laptop.copy(tierLimit = "ask")) }
    }

    @Test
    fun `adding and changing keep comments and keys chiro does not know`() {
        var text = MirrorsFile.add(written, laptop)
        assertEquals(listOf("phone", "laptop"), MirrorRegistry.parse(text).mirrors.map { it.name })
        text = MirrorsFile.change(text, "phone", "redacted", listOf("10-19"), active = false, syncTool = "pCloud Drive")
        val phone = MirrorRegistry.parse(text).find("phone")!!
        assertEquals("redacted", phone.tierLimit)
        assertEquals(listOf("10-19"), phone.areas)
        assertEquals(false, phone.active)
        assertEquals("pCloud Drive", phone.syncTool)
        assertContains(text, "# The phone gets less than the laptop.")
        assertContains(text, "colour: blue")
        assertTrue(text.contains("tier_limit: redacted   # only Open"), text)
        // Every area again.
        text = MirrorsFile.change(text, "phone", "redacted", null, active = false, syncTool = null)
        assertNull(MirrorRegistry.parse(text).find("phone")!!.areas)
        assertEquals("pCloud Drive", MirrorRegistry.parse(text).find("phone")!!.syncTool)
    }

    @Test
    fun `a retired mirror keeps its entry and cannot be changed`() {
        val text = MirrorsFile.revoke(written, "phone", "2026-12-01T12:00:00Z")
        val phone = MirrorRegistry.parse(text).find("phone")!!
        assertEquals("2026-12-01T12:00:00Z", phone.revoked)
        assertEquals(false, phone.syncs)
        assertFailsWith<IllegalArgumentException> { MirrorsFile.change(text, "phone", "open", null, true, null) }
        assertFailsWith<IllegalArgumentException> { MirrorsFile.revoke(text, "phone", "2026-12-02T00:00:00Z") }
        assertFailsWith<IllegalArgumentException> { MirrorsFile.revoke(text, "nobody", "2026-12-02T00:00:00Z") }
    }
}
