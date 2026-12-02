package chiro.core.knownsecrets

import java.nio.file.Files
import java.security.GeneralSecurityException
import kotlin.io.path.readBytes
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Synthetic people and numbers only (CLAUDE.md): the matcher's rules, the age file, the store. */
class KnownSecretsTest {
    private fun secret(
        type: SecretType,
        value: String,
        id: String = "S${value.hashCode().toUInt()}",
    ) = KnownSecret(id, type, value)

    private val max = secret(SecretType.PERSON, "Max Mustermann", "MAX")
    private val erika = secret(SecretType.PERSON, "Erika Mustermann", "ERIKA")
    private val juergen = secret(SecretType.PERSON, "Jürgen Müller", "JUERGEN")
    private val iban = secret(SecretType.IBAN, "DE89 3704 0044 0532 0130 00", "IBAN")
    private val home = secret(SecretType.ADDRESS, "Musterstraße 12a, 12345 Musterstadt, Deutschland", "HOME")
    private val phone = secret(SecretType.PHONE, "+49 151 23456789", "PHONE")
    private val taxId = secret(SecretType.TAX_ID, "12 345 678 903", "TAX")
    private val born = secret(SecretType.DATE_OF_BIRTH, "1985-03-12", "BORN")
    private val mail = secret(SecretType.EMAIL, "max.mustermann@example.org", "MAIL")

    private val all = KnownSecrets(listOf(max, erika, juergen, iban, home, phone, taxId, born, mail))

    /** The text with every match replaced by `<id>`. */
    private fun masked(
        text: String,
        secrets: KnownSecrets = all,
    ): String {
        val sb = StringBuilder(text)
        for (m in secrets.find(text).sortedByDescending { it.start }) sb.replace(m.start, m.end, "<${m.secret.id}>")
        return sb.toString()
    }

    @Test
    fun `names exactly, reversed, inflected, run together and in capitals`() {
        assertEquals("Sehr geehrter Herr <MAX>,", masked("Sehr geehrter Herr Max Mustermann,"))
        assertEquals("<MAX>, <MAX>", masked("Mustermann, Max"))
        assertEquals("<MAX> Konto", masked("Max Mustermanns Konto"))
        assertEquals("Kontoinhaber: <MAX>", masked("Kontoinhaber: MaxMustermann"))
        assertEquals("<MAX> ", masked("MAX MUSTERMANN "))
        assertEquals("an <MAX>", masked("an M. Mustermann").replace("M. <MAX>", "<MAX>"))
    }

    @Test
    fun `names letter-spaced, broken across lines, with umlauts spelled out and OCR errors`() {
        assertEquals("<MAX>", masked("M a x  M u s t e r m a n n"))
        assertEquals("<MAX>", masked("Max Muster-\nmann"))
        assertEquals("Herrn <JUERGEN>", masked("Herrn Juergen Mueller"))
        assertEquals("<JUERGEN>", masked("JURGEN MULLER"))
        assertEquals("<MAX>", masked("Max Musterrnann"))
        assertEquals("<MAX>", masked("Max Mustennann"))
        assertEquals("Frau <ERIKA>", masked("Frau Erika Mustermarm"))
    }

    /**
     * A near match of a name whose last letter is doubled ended inside the next word
     * ("<J>BAN folgt"); it ends with the name now, and still hides all of it.
     */
    @Test
    fun `a near match ends with the name, not inside the word after it`() {
        val jorinde = KnownSecrets(listOf(secret(SecretType.PERSON, "Jorinde Morgenstett", "J")))

        fun hidden(text: String) = masked(text, jorinde)
        assertEquals("Frau <J>, IBAN folgt", hidden("Frau Jorinde Morgenstett, IBAN folgt"))
        assertEquals("Frau <J>, IBAN folgt", hidden("Frau Jorinde Morgenstet, IBAN folgt"))
        assertEquals("von <J> und Lea", hidden("von Jorinde Morgenstet und Lea"))
        assertEquals("<J>. Danke", hidden("Jorinde Morgenstet. Danke"))
        assertEquals("Herr <J>, IBAN folgt", hidden("Herr Morgenstet, IBAN folgt"))
        assertEquals("<J> Konto", hidden("Jorinde Morgenstets Konto"))
        assertEquals("<J>straße 4", hidden("Morgenstettstraße 4"))
        assertEquals("<J>straße 4", hidden("Morgenstetstraße 4"))
        // A wrong last letter, two letters swapped, one too many: the whole word goes.
        assertEquals("<J>, bitte", hidden("Jorinde Morgenstetx, bitte"))
        assertEquals("<J> und", hidden("Jorinde Morgentsett und"))
        assertEquals("<J> und", hidden("Jorinde Morgennstett und"))
        val shapes =
            listOf(
                "Frau Jorinde Morgenstet, IBAN folgt",
                "von Jorinde Morgenstet und Lea",
                "Jorinde Morgenstet. Danke",
                "JORINDE MORGENSTET, z. Hd.",
                "Jorlnde Morgenstett",
                "Morgenstet, Jorinde",
                "Jorinde Morgensett",
            )
        for (text in shapes) {
            val out = hidden(text).lowercase()
            assertFalse("orinde" in out || "orlnde" in out || "morgens" in out, "$text -> $out")
        }
    }

    @Test
    fun `short words stay where they are not names`() {
        assertEquals("max. 3 Stück, Maximilian, Maxdorf", masked("max. 3 Stück, Maximilian, Maxdorf"))
        assertEquals("<MAX> Rad", masked("Maxs Rad"))
        assertEquals("<ERIKA>straße 4", masked("Erikastraße 4"))
    }

    @Test
    fun `IBANs in groups, joined, across lines, letter-spaced, with an OCR error, and the account number`() {
        assertEquals("IBAN: <IBAN>", masked("IBAN: DE89 3704 0044 0532 0130 00"))
        assertEquals("IBAN:<IBAN>", masked("IBAN:DE89370400440532013000"))
        assertEquals("<IBAN>\nBIC", masked("DE89 3704 0044\n0532 0130 00\nBIC"))
        assertEquals("<IBAN>", masked("D E 8 9 3 7 0 4 0 0 4 4 0 5 3 2 0 1 3 0 0 0"))
        assertEquals("<IBAN>", masked("DE89 37O4 0044 O532 0130 00"))
        assertEquals("<IBAN>", masked("DE89 3704 0044 0532 0130 01"))
        assertEquals("Konto-Nr. <IBAN>, BLZ 37040044", masked("Konto-Nr. 532013000, BLZ 37040044"))
        assertEquals("DE12 5001 0517 0648 4898 90", masked("DE12 5001 0517 0648 4898 90"))
    }

    @Test
    fun `addresses with the street spelled three ways, the postcode with its town, not the country`() {
        assertEquals("<HOME>, <HOME>", masked("Musterstraße 12a, 12345 Musterstadt"))
        assertEquals("<HOME>", masked("Musterstr. 12 a"))
        assertEquals("<HOME>", masked("MUSTERSTRASSE 12A"))
        assertEquals("in der <HOME>", masked("in der Musterstraße"))
        assertEquals("Deutschland", masked("Deutschland"))
        assertEquals("Musterstadt, den 3. Mai", masked("Musterstadt, den 3. Mai"))
    }

    @Test
    fun `phone numbers with and without the country code`() {
        assertEquals("Tel. <PHONE>", masked("Tel. 0151 / 234 567 89"))
        assertEquals("<PHONE>", masked("+49 (0)151 23456789"))
        assertEquals("<PHONE>", masked("0049 151 23456789"))
    }

    @Test
    fun `tax ids, e-mail addresses and dates of birth`() {
        assertEquals("Steuer-ID <TAX>", masked("Steuer-ID 12345678903"))
        assertEquals("Mail: <MAIL>", masked("Mail: max.mustermann@example.org"))
        assertEquals("geb. am <BORN>", masked("geb. am 12.03.1985"))
        assertEquals("geboren <BORN> in", masked("geboren 12. März 1985 in"))
        assertEquals("<BORN>", masked("1985-03-12"))
        assertEquals("<BORN>", masked("12.3.85"))
        assertEquals("am 12.03.2026", masked("am 12.03.2026"))
        assertEquals("1.203,85 EUR", masked("1.203,85 EUR"))
    }

    @Test
    fun `a shared last name alone goes to the first person who has it`() {
        val found = all.find("Familie Mustermann")
        assertEquals(listOf("MAX"), found.map { it.secret.id })
        val erikas = all.find("Erika Mustermann").single()
        assertEquals(Triple("ERIKA", 0, 16), Triple(erikas.secret.id, erikas.start, erikas.end))
    }

    @Test
    fun `matching a long document with many entries stays quick`() {
        val many =
            KnownSecrets(
                all.entries +
                    (1..30).map { secret(SecretType.ID_NUMBER, "K-${100000 + it * 7919}", "K$it") },
            )
        val text =
            buildString {
                while (length <
                    40_000
                ) {
                    append("Rechnung Nr. 2026-0413 vom 12.04.2026, Betrag 1.203,85 EUR an Herrn Max Mustermann. ")
                }
            }
        many.find(text)
        val start = System.nanoTime()
        val found = many.find(text)
        val ms = (System.nanoTime() - start) / 1_000_000
        println("known secrets: ${found.size} matches in 40k characters, ${many.entries.size} entries: $ms ms")
        assertTrue(found.all { it.secret.id == "MAX" })
        assertTrue(ms < 2_000, "took $ms ms")
    }

    @Test
    fun `the plain list survives render and parse`() {
        val withNote = KnownSecrets(listOf(max.copy(note = "ich, \"Max\""), iban), "01JREV")
        val back = KnownSecrets.parse(withNote.render())
        assertEquals(withNote.entries, back.entries)
        assertEquals("01JREV", back.revision)
        val minimal = KnownSecrets.parse("secrets:\n  - type: person\n    value: Erika Mustermann\n")
        assertEquals(SecretType.PERSON, minimal.entries.single().type)
        assertTrue(
            minimal.entries
                .single()
                .id.length == 26,
        )
        assertFailsWith<IllegalArgumentException> {
            KnownSecrets.parse(
                "secrets:\n  - type: shoe size\n    value: 44\n",
            )
        }
        assertEquals(emptyList(), KnownSecrets.parse(KnownSecrets.EMPTY.render()).entries)
    }

    @Test
    fun `age files open with their key only`() {
        val identity = Age.generateIdentity()
        assertTrue(identity.startsWith("AGE-SECRET-KEY-1"))
        val recipient = Age.recipientOf(identity)
        assertTrue(recipient.startsWith("age1"))
        val cipher = Age.encrypt("geheim".toByteArray(), recipient)
        assertFalse(String(cipher, Charsets.ISO_8859_1).contains("geheim"))
        assertEquals("geheim", Age.decrypt(cipher, identity).toString(Charsets.UTF_8))
        assertFailsWith<GeneralSecurityException> { Age.decrypt(cipher, Age.generateIdentity()) }
        assertEquals(identity, Age.identityIn("# created: today\n# public key: $recipient\n$identity\n"))
    }

    @Test
    fun `the store writes the list encrypted, owner-only, and reads it back`() {
        val dir = Files.createTempDirectory("chiro-secrets")
        val keyFile = dir.resolve("key.txt").also { it.writeText(Age.generateIdentity() + "\n") }
        val store =
            KnownSecretsStore.fromEnvironment(
                mapOf(
                    "CHIRO_SECRETS_KEY_FILE" to keyFile.toString(),
                    "CHIRO_SECRETS" to dir.resolve("s.age").toString(),
                ),
            )!!
        assertEquals(emptyList(), store.load().entries)
        val saved = store.save(KnownSecrets(listOf(max, iban)))
        assertTrue(saved.revision.isNotEmpty())
        val bytes = store.file.readBytes()
        assertTrue(String(bytes, Charsets.ISO_8859_1).startsWith("age-encryption.org/v1"))
        assertFalse(String(bytes, Charsets.ISO_8859_1).contains("Mustermann"))
        assertEquals(
            setOf(
                java.nio.file.attribute.PosixFilePermission.OWNER_READ,
                java.nio.file.attribute.PosixFilePermission.OWNER_WRITE,
            ),
            Files.getPosixFilePermissions(store.file),
        )
        assertEquals(listOf(max, iban), store.load().entries)

        val source = KnownSecretsSource(store)
        assertEquals(2, source.current().entries.size)
        store.save(source.current().plus(erika))
        assertEquals(3, source.current().entries.size)

        val other = KnownSecretsStore(store.file, Age.generateIdentity())
        assertFailsWith<KnownSecretsUnavailable> { other.load() }
        assertEquals(null, KnownSecretsStore.fromEnvironment(emptyMap()))
        assertFailsWith<KnownSecretsUnavailable> {
            KnownSecretsStore.fromEnvironment(
                mapOf(
                    "CHIRO_SECRETS_KEY" to "not a key",
                ),
            )
        }
    }
}
