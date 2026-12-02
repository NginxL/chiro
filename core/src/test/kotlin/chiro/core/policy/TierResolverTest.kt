package chiro.core.policy

import chiro.core.vault.Document
import chiro.core.vault.FolderNote
import chiro.core.vault.JohnnyDecimal
import chiro.core.vault.Location
import chiro.core.vault.NotesMeta
import chiro.core.vault.Problem
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class TierResolverTest {
    private val policies =
        Policies(
            tiers =
                listOf(
                    Tier("open", "Open", Release.FULL, Release.FULL),
                    Tier("redacted", "Redacted", Release.FULL, Release.REDACTED),
                    Tier("ask", "Ask", Release.APPROVE, Release.APPROVE_REDACTED),
                    Tier("sealed", "Sealed", Release.DENY, Release.DENY),
                ),
            defaultTier = "redacted",
            rules = listOf(Rule("tax", tags = listOf("steuer/*"), tier = "ask", holdYears = 10)),
        )

    private fun note(
        folder: String,
        tier: String,
    ) = folder to FolderNote(folder, mapOf("chiro" to 0, "tier" to tier))

    private fun doc(
        folder: String,
        vararg meta: Pair<String, Any?>,
    ): Document {
        val segments = folder.split('/')
        val area = JohnnyDecimal.area(segments[0])!!
        val category = JohnnyDecimal.category(segments[1], area)!!
        val id = JohnnyDecimal.id(segments[2], category)
        return Document(
            "$folder/x.pdf",
            "$folder/x.pdf.md",
            Location(folder, area, category, id),
            NotesMeta(mapOf(*meta)),
            Document.Kind.FILE,
        )
    }

    @Test
    fun `an unconfigured folder gets the default tier`() {
        val resolver = TierResolver(policies, emptyMap())
        assertEquals("redacted", resolver.resolve(doc("50-59 Zuhause/51 Wohnung/51.01 A")).effective)
    }

    @Test
    fun `a note left under the folder's old name only tightens`() {
        fun lost(
            folder: String,
            tier: String,
        ) = folder to FolderNote(folder, mapOf("chiro" to 0, "tier" to tier), lostName = "old.md")
        val wm = doc("50-59 Zuhause/55 Geräte/55.01 WM")
        assertEquals(
            "redacted",
            TierResolver(policies, mapOf(lost("50-59 Zuhause/55 Geräte", "open"))).resolve(wm).effective,
        )
        assertEquals(
            "sealed",
            TierResolver(policies, mapOf(lost("50-59 Zuhause/55 Geräte", "sealed"))).resolve(wm).effective,
        )
        val below = mapOf(note("50-59 Zuhause", "open"), lost("50-59 Zuhause/55 Geräte/55.01 WM", "redacted"))
        assertEquals("redacted", TierResolver(policies, below).resolve(wm).effective)
    }

    @Test
    fun `a folder may set an open tier for everything below it`() {
        val resolver = TierResolver(policies, mapOf(note("50-59 Zuhause/55 Geräte", "open")))
        assertEquals("open", resolver.resolve(doc("50-59 Zuhause/55 Geräte/55.01 WM")).effective)
    }

    @Test
    fun `nothing below can loosen what a folder above set`() {
        val notes = mapOf(note("40-49 Gesundheit", "sealed"), note("40-49 Gesundheit/42 Befunde", "open"))
        val resolver = TierResolver(policies, notes)
        val document = doc("40-49 Gesundheit/42 Befunde/42.01 Praxis", "tier" to "open")
        assertEquals("sealed", resolver.resolve(document).effective)
        assertEquals(
            listOf(Problem.Code.TIER_LOOSENING, Problem.Code.TIER_LOOSENING),
            resolver.problems(listOf(document)).map { it.code },
        )
    }

    @Test
    fun `rules and flags only tighten`() {
        val resolver = TierResolver(policies, mapOf(note("50-59 Zuhause/55 Geräte", "open")))
        assertEquals(
            "ask",
            resolver.resolve(doc("50-59 Zuhause/55 Geräte/55.01 WM", "tags" to listOf("steuer/2025"))).effective,
        )
        assertEquals(
            "ask",
            resolver
                .resolve(
                    doc(
                        "50-59 Zuhause/55 Geräte/55.01 WM",
                        "flags" to listOf("injection_suspect"),
                    ),
                ).effective,
        )
    }

    @Test
    fun `injection_suspect raises to the first tier that asks, whatever the vault calls it`() {
        val renamed =
            Policies(
                tiers =
                    listOf(
                        Tier("offen", "Offen", Release.FULL, Release.FULL),
                        Tier("geschwaerzt", "Geschwärzt", Release.FULL, Release.REDACTED),
                        Tier("fragen", "Fragen", Release.APPROVE, Release.APPROVE_REDACTED),
                        Tier("tresor", "Tresor", Release.DENY, Release.DENY),
                    ),
                defaultTier = "geschwaerzt",
            )
        assertEquals("fragen", renamed.suspectTier)
        val resolver = TierResolver(renamed, mapOf(note("50-59 Zuhause/55 Geräte", "offen")))
        val flagged = doc("50-59 Zuhause/55 Geräte/55.01 WM", "flags" to listOf("injection_suspect"))
        assertEquals("fragen", resolver.resolve(flagged).effective)
        // Without a tier that asks: the most restrictive one a client can be given.
        val noAsk = renamed.copy(tiers = renamed.tiers.filter { it.id != "fragen" })
        assertEquals("geschwaerzt", noAsk.suspectTier)
    }

    @Test
    fun `an ID pinned at the default tier below an open category is a notice`() {
        val notes =
            mapOf(
                note("50-59 Zuhause/55 Geräte", "open"),
                note("50-59 Zuhause/55 Geräte/55.01 WM", "redacted"),
                note("50-59 Zuhause/55 Geräte/55.02 Tresor", "sealed"),
                note("50-59 Zuhause/51 Wohnung/51.01 A", "redacted"),
            )
        val problems = TierResolver(policies, notes).problems(emptyList())
        assertEquals(
            listOf(Problem.Code.TIER_PINNED to "50-59 Zuhause/55 Geräte/55.01 WM/55.01 WM.md"),
            problems.map { it.code to it.path },
        )
        assertTrue("remove it to inherit \"open\"" in problems.single().message, problems.single().message)
    }

    @Test
    fun `unknown tiers are reported and ignored`() {
        val resolver = TierResolver(policies, emptyMap())
        val document = doc("50-59 Zuhause/51 Wohnung/51.01 A", "tier" to "secret")
        assertEquals("redacted", resolver.resolve(document).effective)
        assertEquals(listOf(Problem.Code.UNKNOWN_TIER), resolver.problems(listOf(document)).map { it.code })
    }

    @Test
    fun `policies refuse a v1 tier list whose last tier is not server-only`() {
        assertFailsWith<IllegalArgumentException> {
            Policies(
                listOf(
                    Tier("open", "Open", Release.FULL, Release.FULL),
                    Tier("ask", "Ask", Release.APPROVE, Release.APPROVE),
                ),
                "open",
            )
        }
    }

    @Test
    fun `globs match within and across segments`() {
        assertEquals(true, Glob("steuer/*").matches("steuer/2025"))
        assertEquals(false, Glob("steuer/*").matches("steuer/2025/q1"))
        assertEquals(true, Glob("40-49 */**").matches("40-49 Gesundheit/42 Befunde/42.01 A/x.pdf"))
    }
}
