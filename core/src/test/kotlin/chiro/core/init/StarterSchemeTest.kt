package chiro.core.init

import chiro.core.policy.Glob
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class StarterSchemeTest {
    private val languages = listOf("de", "en")

    /** Every combination of answers the questions allow, the defaults' scheme first. */
    private fun everyAnswer(): List<Map<String, Any>> {
        var combinations = listOf(emptyMap<String, Any>())
        for (q in StarterScheme.bundled("en").questions) {
            val values: List<Any> =
                when (q.kind) {
                    SchemeQuestion.Kind.ANY ->
                        q.options.fold(listOf(emptyList<String>())) { subsets, option ->
                            subsets + subsets.map { it + option }
                        }
                    SchemeQuestion.Kind.ONE -> q.options
                    SchemeQuestion.Kind.YES_OR_NO -> listOf(false, true)
                }
            combinations = combinations.flatMap { c -> values.map { c + (q.id to it) } }
        }
        return combinations
    }

    private fun StarterScheme.numbers() =
        areas.flatMap { a -> listOf(a.folder.number) + a.categories.map { it.number } }

    /**
     * Every set of answers, in both languages: no number twice and every category in its area
     * (parse refuses both), the same folders and hints in German and English, and every rule
     * that names folders finds one.
     */
    @Test
    fun `every combination of answers makes a sound structure in both languages`() {
        val all = everyAnswer()
        assertEquals(32 * 3 * 2 * 4, all.size)
        for (answers in all) {
            val (de, en) = languages.map { StarterScheme.bundled(it, answers) }
            assertEquals(de.numbers(), en.numbers(), "$answers")

            fun hints(s: StarterScheme) =
                s.areas.flatMap { a -> a.categories.map { Triple(it.number, it.about != null, it.ids != null) } }
            assertEquals(hints(de), hints(en), "$answers: an about or ids in one language only")
            assertEquals(de.rules.map { it.holdYears to it.tier }, en.rules.map { it.holdYears to it.tier }, "$answers")
            for (scheme in listOf(de, en)) {
                assertTrue(
                    scheme.areas
                        .first()
                        .folder.number == "00-09",
                    "$answers",
                )
                val documents =
                    scheme.areas.flatMap { a ->
                        a.categories.map { "${a.folder.dir}/${it.dir}/${it.number}.01 X/doc.pdf" }
                    }
                for (rule in scheme.rules) {
                    for (pattern in (rule.match["path"] as? List<*>).orEmpty()) {
                        assertTrue(
                            documents.any { Glob(pattern.toString()).matches(it) },
                            "$answers: the rule \"${rule.name}\" names $pattern, which is not there",
                        )
                    }
                }
            }
        }
    }

    @Test
    fun `without answers it is private papers and a job`() {
        val scheme = StarterScheme.bundled("de")
        assertEquals(
            listOf("00-09", "10-19", "20-29", "40-49", "50-59", "60-69", "70-79", "80-89", "90-99"),
            scheme.areas.map { it.folder.number },
        )
        assertEquals(setOf("private", "employee"), scheme.answers["use"])
        assertEquals("de", scheme.answers["country"])
        assertEquals(listOf("80-89 Freizeit", "90-99 Persönlich"), scheme.areas.takeLast(2).map { it.folder.dir })
        assertEquals(
            listOf("91", "92", "93", "94", "95", "99"),
            scheme.areas
                .last()
                .categories
                .map { it.number },
        )
        assertEquals(2, scheme.rules.size)
    }

    @Test
    fun `a side business gets 30-39 and the retention of its records, in German and English`() {
        val answers = mapOf("use" to listOf("private", "employee", "business"), "form" to "small")
        val de = StarterScheme.bundled("de", answers)
        val business = de.areas.single { it.folder.number == "30-39" }
        assertEquals("Geschäft", business.folder.name)
        assertEquals((31..38).map { "$it" }, business.categories.map { it.number })
        assertEquals("Steuern", business.categories.single { it.number == "36" }.name)
        assertEquals("Buchhaltung & EÜR", business.categories.single { it.number == "35" }.name)
        assertEquals(listOf(10, null, 9, 11, 7), de.rules.map { it.holdYears })
        assertEquals("Buchungsbelege, 8 Jahre ab Jahresende", de.rules[2].name)
        assertEquals(listOf("30-39 */32 */**", "30-39 */33 */**", "30-39 */34 */**"), de.rules[2].match["path"])

        val en = StarterScheme.bundled("en", answers + ("form" to "vat") + ("staff" to true))
        val enBusiness = en.areas.single { it.folder.number == "30-39" }
        assertEquals("Business", enBusiness.folder.name)
        assertEquals("Taxes & VAT", enBusiness.categories.single { it.number == "36" }.name)
        assertEquals("sealed", enBusiness.categories.single { it.number == "39" }.tier)
        assertEquals("Accounting records, 8 years from year end", en.rules[2].name)

        val company = StarterScheme.bundled("de", answers + ("form" to "company"))
        assertEquals(
            "Gesellschaft & Register",
            company.areas
                .single { it.folder.number == "30-39" }
                .categories
                .first()
                .name,
        )
    }

    @Test
    fun `the country chooses names and retention, the language only the words`() {
        fun names(
            lang: String,
            country: String,
        ) = StarterScheme.bundled(lang, mapOf("country" to country)).areas.flatMap { it.categories }.associate {
            it.number to
                it.name
        }
        assertEquals("Broadcasting fee", names("en", "de")["54"])
        assertEquals("Rundfunkbeitrag", names("de", "de")["54"])
        assertEquals("ORF-Beitrag", names("de", "at")["54"])
        assertEquals("Radio & TV fee", names("en", "ch")["54"])
        assertEquals("Vorsorge (AHV, BVG, 3a)", names("de", "ch")["63"])
        assertNull(names("en", "ch")["64"])
        val other = names("en", "other")
        assertNull(other["54"])
        assertNull(other["64"])
        assertEquals("Retirement", other["63"])

        val business = mapOf("use" to listOf("private", "business"))
        assertEquals(
            listOf(10, null, 8),
            StarterScheme.bundled("de", business + ("country" to "at")).rules.map {
                it.holdYears
            },
        )
        assertEquals(
            listOf(10, null, 11),
            StarterScheme.bundled("en", business + ("country" to "ch")).rules.map {
                it.holdYears
            },
        )
        assertEquals(2, StarterScheme.bundled("en", business + ("country" to "other")).rules.size)
    }

    @Test
    fun `kids and study add their folders and cut IDs per person`() {
        val scheme = StarterScheme.bundled("en", mapOf("use" to listOf("private", "kids", "study")))
        val categories = scheme.areas.flatMap { it.categories }.associateBy { it.number }
        for (number in listOf("67", "73", "74", "75")) assertTrue(number in categories, number)
        for (number in listOf(
            "42",
            "43",
            "71",
            "91",
        )) {
            assertEquals("one ID per person", categories.getValue(number).ids, number)
        }
        assertEquals("BAföG, scholarships, student loan", categories.getValue("74").about)
        assertFalse(scheme.areas.any { it.folder.number == "20-29" })

        val alone = StarterScheme.bundled("en", mapOf("use" to listOf("private")))
        assertEquals(
            "one ID per condition or practice",
            alone.areas
                .flatMap { it.categories }
                .single {
                    it.number ==
                        "42"
                }.ids,
        )
        assertNull(
            alone.areas
                .flatMap { it.categories }
                .single { it.number == "91" }
                .ids,
        )
    }

    @Test
    fun `answers the scheme does not take are refused`() {
        assertFailsWith<IllegalArgumentException> { StarterScheme.bundled("de", mapOf("pets" to true)) }
        assertFailsWith<IllegalArgumentException> {
            StarterScheme.bundled(
                "de",
                mapOf("use" to listOf("private", "pets")),
            )
        }
        assertFailsWith<IllegalArgumentException> { StarterScheme.bundled("de", mapOf("use" to "private")) }
        assertFailsWith<IllegalArgumentException> { StarterScheme.bundled("de", mapOf("form" to "gmbh")) }
        assertFailsWith<IllegalArgumentException> { StarterScheme.bundled("de", mapOf("staff" to "yes")) }
        assertFailsWith<IllegalArgumentException> { StarterScheme.bundled("fr") }
    }

    @Test
    fun `a scheme with a wrong condition or a number twice is refused for any answers`() {
        val head =
            "chiro: 0\nlanguages: [de, en]\nquestions:\n  use: { any: [a, b], default: [a] }\nareas:\n" +
                "  - number: \"00-09\"\n    name: System\n    categories: [{ number: \"01\", name: Chiro }]\n"

        fun area(
            category: String,
            condition: String? = null,
        ) = "  - number: \"10-19\"\n" + (condition?.let { "    when: $it\n" } ?: "") +
            "    name: X$category\n    categories: [{ number: \"$category\", name: Y }]\n"
        // A typo in a `when` fails although these answers never reach it.
        assertFailsWith<IllegalStateException> { StarterScheme.parse(head + area("11", "{ use: c }"), "de") }
        assertFailsWith<IllegalStateException> { StarterScheme.parse(head + area("11", "{ size: big }"), "de") }
        // Two areas with one number when both are chosen.
        val twice = head + area("11", "{ use: a }") + area("12", "{ use: b }")
        assertEquals(listOf("00-09", "10-19"), StarterScheme.parse(twice, "de").areas.map { it.folder.number })
        assertFailsWith<IllegalStateException> { StarterScheme.parse(twice, "de", mapOf("use" to listOf("a", "b"))) }
        assertFailsWith<IllegalStateException> { StarterScheme.parse(head + area("21"), "de") }
        val system = head.replace("    name: System\n", "    when: { use: a }\n    name: System\n")
        assertFailsWith<IllegalStateException> { StarterScheme.parse(system, "de") }
        // A text in one language only.
        val oneLanguage =
            head + "  - number: \"10-19\"\n    name: { de: X }\n    categories: [{ number: \"11\", name: Y }]\n"
        assertEquals(
            "X",
            StarterScheme
                .parse(oneLanguage, "de")
                .areas
                .last()
                .folder.name,
        )
        assertFailsWith<IllegalStateException> { StarterScheme.parse(oneLanguage, "en") }
    }
}
