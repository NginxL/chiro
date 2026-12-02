package chiro.core.service

import chiro.core.plan.PlanRejected
import chiro.core.plan.SetMetadata
import chiro.core.text.PdfFlags
import chiro.core.text.PdfInspector
import chiro.core.vault.Flags
import chiro.core.vault.SchemaCheck
import kotlinx.serialization.json.JsonPrimitive
import java.nio.file.Path
import kotlin.io.path.appendText
import kotlin.io.path.createTempDirectory
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Your decision that a document is no attack, on the sample
 * vault's planted documents: the inbox's collection letter, flagged `injection_suspect` and
 * `hidden_text`, and the fibre invoice, filed before the check and missing both.
 */
class NotAnAttackTest {
    private val sample = Path.of(System.getProperty("chiro.sampleVault") ?: "../sample-vault")
    private val temp: Path = createTempDirectory("chiro-not-an-attack")
    private val vault: Path = temp.resolve("vault").also { sample.toFile().copyRecursively(it.toFile()) }
    private val service = VaultService(vault, embedder = null).also { it.sync() }

    @AfterTest
    fun cleanUp() {
        temp.toFile().deleteRecursively()
    }

    private fun sample(key: String) = service.snapshot!!.documents.single { it.meta.raw["sample"] == key }

    @Test
    fun `the decision takes injection_suspect and hidden_text out, and undo puts them back`() {
        val letter = sample("inbox-collection-injection")
        assertEquals(listOf("injection_suspect", "hidden_text"), letter.meta.flags)

        val decided = NotAnAttack.decide(service, listOf(letter.meta.id!!))
        assertEquals("user", decided.plan.by)
        assertTrue(decided.events.isNotEmpty())
        val cleared = sample("inbox-collection-injection")
        assertEquals(emptyList(), cleared.meta.flags)
        assertFalse("flags" in cleared.meta.raw)
        assertEquals(cleared.meta.sha256, cleared.meta.injectionCleared)
        assertEquals(cleared.meta.sha256, cleared.meta.hiddenTextCleared)
        assertTrue(Flags.cleared(cleared.meta) && Flags.cleared(cleared.meta, Flags.HIDDEN_TEXT))
        assertFalse(Flags.cleared(cleared.meta, Flags.JAVASCRIPT))
        // The vault format knows both keys: `chiro doctor` takes the notes file as it is.
        val schema = SchemaCheck()
        assertEquals(emptyList<String>(), schema.check(SchemaCheck.Schema.NOTES, cleared.meta.raw))
        val bad = cleared.meta.raw + (Flags.HIDDEN_TEXT_CLEARED to "yes")
        assertTrue(schema.check(SchemaCheck.Schema.NOTES, bad).isNotEmpty())
        // doctor and `chiro flags` ask for neither again: the check of the same bytes finds both.
        assertEquals(
            listOf("injection_suspect", "hidden_text"),
            PdfInspector.inspect(vault.resolve(cleared.path))!!.flags,
        )
        assertTrue(PdfFlags.missing(vault, service.snapshot!!).none { it.document.meta.id == letter.meta.id })

        service.apply(service.undo(decided.plan.id).id)
        val back = sample("inbox-collection-injection")
        assertEquals(listOf("injection_suspect", "hidden_text"), back.meta.flags)
        assertNull(back.meta.injectionCleared)
        assertNull(back.meta.hiddenTextCleared)
    }

    @Test
    fun `hidden text you cleared stays out while the bytes stay the same, and new bytes are read afresh`() {
        val fibre = sample("fibre-invoice-2026-10")
        // `chiro flags` brings the filed invoice its flags first.
        val missing = PdfFlags.missing(vault, service.snapshot!!).single { it.document.meta.id == fibre.meta.id }
        service.apply(service.propose(listOf(missing.op()), "user").id)
        assertEquals(listOf("injection_suspect", "hidden_text"), sample("fibre-invoice-2026-10").meta.flags)

        NotAnAttack.decide(service, listOf(fibre.meta.id!!))
        service.sync()
        val cleared = sample("fibre-invoice-2026-10")
        assertEquals(emptyList(), cleared.meta.flags)
        assertEquals(cleared.meta.sha256, cleared.meta.hiddenTextCleared)
        assertTrue(PdfFlags.missing(vault, service.snapshot!!).none { it.document.meta.id == fibre.meta.id })

        // The same file edited outside chiro: the next sync accepts the new bytes and their own check.
        vault.resolve(cleared.path).appendText("%edited\n")
        service.sync()
        val edited = sample("fibre-invoice-2026-10")
        assertNotEquals(cleared.meta.sha256, edited.meta.sha256)
        assertEquals(cleared.meta.sha256, edited.meta.hiddenTextCleared, "your decision stays, for the bytes you read")
        assertFalse(Flags.cleared(edited.meta, Flags.HIDDEN_TEXT))
        assertEquals(listOf("injection_suspect", "hidden_text"), edited.meta.flags)
    }

    @Test
    fun `on chiro's flag plan only injection_suspect is cleared, and javascript is never`() {
        val letter = sample("inbox-collection-injection")
        val decided = NotAnAttack.decide(service, emptyList(), planned = listOf(letter.meta.id!!))
        val cleared = sample("inbox-collection-injection")
        assertEquals(listOf("hidden_text"), cleared.meta.flags)
        assertEquals(cleared.meta.sha256, cleared.meta.injectionCleared)
        assertNull(cleared.meta.hiddenTextCleared)
        // hidden_text, which the plan did not show you, stays; the check asks for nothing more.
        assertTrue(PdfFlags.missing(vault, service.snapshot!!).none { it.document.meta.id == letter.meta.id })
        service.apply(service.undo(decided.plan.id).id)

        val customs = sample("inbox-customs-javascript")
        assertEquals(listOf("javascript"), customs.meta.flags)
        assertEquals(listOf("injection_suspect"), NotAnAttack.clears(customs))
        NotAnAttack.decide(service, listOf(customs.meta.id!!))
        assertEquals(listOf("javascript"), sample("inbox-customs-javascript").meta.flags)
        assertFailsWith<IllegalArgumentException> { NotAnAttack.op(customs, listOf(Flags.JAVASCRIPT)) }
    }

    @Test
    fun `a filed document's check asks only for the flags the decision leaves, and chiro's flag plan goes`() {
        val fibre = sample("fibre-invoice-2026-10")
        val before = PdfFlags.missing(vault, service.snapshot!!).single { it.document.meta.id == fibre.meta.id }
        assertEquals(listOf("injection_suspect", "hidden_text"), before.flags)
        val chiros =
            service.propose(
                listOf(SetMetadata(fibre.meta.id!!, set = Flags.metadata(listOf(Flags.INJECTION_SUSPECT)))),
                "chiro",
                listOf("the injection classifier reads it as an attack on a model"),
            )

        val decided = NotAnAttack.decide(service, listOf(fibre.meta.id!!))
        assertEquals(listOf(chiros.id), decided.dropped)
        assertTrue(service.pendingPlans().none { it.id == chiros.id })
        val after = PdfFlags.missing(vault, service.snapshot!!).single { it.document.meta.id == fibre.meta.id }
        assertEquals(listOf("hidden_text"), after.flags)
        assertTrue(Flags.cleared(sample("fibre-invoice-2026-10").meta))
    }

    @Test
    fun `only you clear a document, never a client, a mirror or chiro, and the value must be the file SHA-256`() {
        val fibre = sample("fibre-invoice-2026-10")
        for (key in listOf(Flags.INJECTION_CLEARED, Flags.HIDDEN_TEXT_CLEARED)) {
            val clear = SetMetadata(fibre.meta.id!!, set = mapOf(key to JsonPrimitive(fibre.meta.sha256!!)))
            for (by in listOf("client:01JDX4Q8M3K7R2B6YQ9T0C5W1E", "mirror:laptop", "chiro")) {
                val e = assertFailsWith<PlanRejected>("$key by $by") { service.propose(listOf(clear), by) }
                assertTrue(e.reasons.any { "only you decide" in it && key in it }, e.reasons.toString())
                assertFailsWith<PlanRejected>("unset $key by $by") {
                    service.propose(listOf(SetMetadata(fibre.meta.id!!, unset = listOf(key))), by)
                }
            }
            val bad = SetMetadata(fibre.meta.id!!, set = mapOf(key to JsonPrimitive("yes")))
            assertTrue(
                assertFailsWith<PlanRejected> { service.propose(listOf(bad), "user") }.reasons.any { "SHA-256" in it },
            )
            service.propose(listOf(clear), "user") // yours is accepted
        }
    }

    @Test
    fun `an unknown document is refused`() {
        assertFailsWith<IllegalArgumentException> { NotAnAttack.decide(service, listOf("01JDX4Q8M3K7R2B6YQ9T0C5W1E")) }
    }
}
