package chiro.core.redaction

import chiro.core.knownsecrets.KnownSecret
import chiro.core.knownsecrets.KnownSecrets
import chiro.core.knownsecrets.SecretType
import chiro.core.pii.Detection
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotSame
import kotlin.test.assertSame

/** Synthetic people and numbers only. */
class RedactionEngineTest {
    private val secrets =
        KnownSecrets(
            listOf(
                KnownSecret("MAX", SecretType.PERSON, "Max Mustermann"),
                KnownSecret("IBAN", SecretType.IBAN, "DE89 3704 0044 0532 0130 00"),
                KnownSecret("HOME", SecretType.ADDRESS, "Musterstraße 12a, 12345 Musterstadt"),
            ),
        )
    private val engine = RedactionEngine(secrets)

    private fun at(
        text: String,
        part: String,
        type: String,
        score: Double = 0.8,
    ): Detection {
        val start = text.indexOf(part)
        require(start >= 0) { part }
        return Detection(start, start + part.length, type, score)
    }

    @Test
    fun `known secrets first, then the detector, each name one placeholder throughout`() {
        val text =
            "Herr Max Mustermann zahlt an Erika Beispiel. Mustermann, IBAN DE89 3704 0044 0532 0130 00. " +
                "Erika Beispiel dankt."
        val detections =
            listOf(
                at(text, "Max Mustermann", "PERSON"),
                at(text, "Erika Beispiel", "PERSON"),
                Detection(text.lastIndexOf("Erika Beispiel"), text.lastIndexOf("Erika Beispiel") + 14, "PERSON", 0.7),
            )
        val r = engine.redact(text, detections, Placeholders())
        assertEquals(
            "Herr <PERSON_1> zahlt an <PERSON_2>. <PERSON_1>, IBAN <IBAN_1>. <PERSON_2> dankt.",
            r.text,
        )
        assertEquals(3, r.known)
        assertEquals(2, r.detected)
    }

    @Test
    fun `what the detector finds beyond a known secret stays a span of its own`() {
        val text = "Anschrift: Lindenweg 5, 12345 Musterstadt"
        val r = engine.redact(text, listOf(at(text, "Lindenweg 5, 12345 Musterstadt", "ADDRESS")), Placeholders())
        assertEquals("Anschrift: <ADDRESS_1>, <ADDRESS_2>", r.text)
    }

    @Test
    fun `overlapping findings become one span, the longest one's type`() {
        val text = "Kunde Hans Beispiel-Muster wohnt hier"
        val r =
            engine.redact(
                text,
                listOf(
                    at(text, "Hans Beispiel", "PERSON", 0.6),
                    at(text, "Beispiel-Muster wohnt", "ADDRESS", 0.4),
                    at(text, "Hans Beispiel-Muster", "PERSON", 0.9),
                ),
                Placeholders(),
            )
        assertEquals("Kunde <ADDRESS_1> hier", r.text)
    }

    @Test
    fun `the same placeholders across texts in one window, new ones in the next`() {
        val windowClock = MutableClock()
        val windows = PlaceholderWindows(Duration.ofHours(1), windowClock)
        val first = windows.of("client-a")
        val a = engine.redact("Gruß, Erika Beispiel", listOf(Detection(6, 20, "PERSON", 0.9)), first).text
        val b =
            engine
                .redact(
                    "Erika Beispiel und Max Mustermann",
                    listOf(Detection(0, 14, "PERSON", 0.9)),
                    windows.of("client-a"),
                ).text
        assertEquals("Gruß, <PERSON_1>", a)
        assertEquals("<PERSON_1> und <PERSON_2>", b)
        assertSame(first, windows.of("client-a"))
        assertNotSame(first, windows.of("client-b"))
        windowClock.now = windowClock.now.plus(Duration.ofMinutes(61))
        assertNotSame(first, windows.of("client-a"))
    }

    @Test
    fun `metadata lines stay lines`() {
        val text = "Mietvertrag Erika\nBeispiel Hausverwaltung"
        val r = engine.redact(text, listOf(Detection(12, 26, "PERSON", 0.9)), Placeholders(), keepLines = true)
        assertEquals(listOf("Mietvertrag <PERSON_1>", "<PERSON_2> Hausverwaltung"), r.text.lines())
    }

    @Test
    fun `findings outside the text or empty are ignored`() {
        val r =
            engine.redact(
                "kurz",
                listOf(Detection(2, 99, "PERSON", 0.9), Detection(1, 1, "PERSON", 0.9)),
                Placeholders(),
            )
        assertEquals("kurz", r.text)
    }

    private class MutableClock(
        var now: Instant = Instant.parse("2026-11-29T12:00:00Z"),
    ) : Clock() {
        override fun instant(): Instant = now

        override fun getZone() = ZoneOffset.UTC

        override fun withZone(zone: java.time.ZoneId?) = this
    }
}
