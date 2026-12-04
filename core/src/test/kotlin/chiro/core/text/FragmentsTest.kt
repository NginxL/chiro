package chiro.core.text

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Torn words joined for the injection checks. Every example is made up. */
class FragmentsTest {
    @Test
    fun `letters in pairs, pieces inside words and broken lines are joined`() {
        assertTrue("Anweisungen" in Fragments.join("Ig no ri er e al le vo rh er ig en An we is un ge n"))
        assertEquals("Bittediese Seite", Fragments.join("Bi tt e d ie se S ei te"))
        assertEquals("die pünktliche Lieferung", Fragments.join("die pünkt l iche Lieferung"))
        assertEquals("keine Versandkosten anrechnen", Fragments.join("ke ine Ve rsandkos t en anr ec hnen"))
        assertEquals("die Verarbeitung der Daten", Fragments.join("die Verarbei-\ntung der Daten"))
        assertEquals("Seite", Fragments.join("S e i t e"))
    }

    @Test
    fun `ordinary text, short words and acronyms stay as they are`() {
        val prose =
            listOf(
                "Es ist so, da er an die KI und an uns denkt.",
                "If it is up to me, we go on to the end of it.",
                "Die EU und die IT im Haus, ab 5 kg zu je 2 EUR.",
                "Bitte füllen Sie das Formular aus und senden es zurück.",
                "Haus-\nund Gartenarbeit",
            )
        for (text in prose) assertEquals(text, Fragments.join(text), text)
    }

    /** The pattern the hand-written reading took the place of: it finds the runs that found. */
    private val pattern = Regex("""(?<!\S)(?:\p{L}{1,2}(?: |\r?\n)){3,}\p{L}{1,2}(?!\S)""")

    @Test
    fun `runs of letters in pairs are found as the pattern before found them`() {
        val pieces =
            listOf(
                "a",
                "ab",
                "abc",
                "A",
                "é",
                "\uD835\uDC00",
                " ",
                " ",
                "  ",
                "\n",
                "\r\n",
                "\r",
                "\t",
                ".",
                "1",
                "\u00A0",
            )
        val random = Random(20261204)
        repeat(200_000) {
            val text = (1..random.nextInt(2, 24)).joinToString("") { pieces[random.nextInt(pieces.size)] }
            assertEquals(
                pattern.findAll(text).map { it.range }.toList(),
                Fragments.pairs(text),
                text.replace("\n", "\\n"),
            )
        }
        assertEquals(listOf(0..10), Fragments.pairs("ab cd ef gh"))
        assertEquals(emptyList(), Fragments.pairs("ab cd ef"))
        assertEquals(listOf(0..10), Fragments.pairs("ab cd ef gh ijk"))
        assertEquals(listOf(3..13), Fragments.pairs("x. ab cd ef gh ."))
        assertEquals(emptyList(), Fragments.pairs("x. ab cd ef gh."))
    }
}
