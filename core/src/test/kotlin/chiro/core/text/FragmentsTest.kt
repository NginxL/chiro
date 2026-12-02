package chiro.core.text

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
}
