package chiro.core.service

import chiro.core.vault.Location
import java.nio.file.Path
import kotlin.io.path.createTempDirectory
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The vault's facts for its owner, over a copy of the sample vault. */
class VaultFactsTest {
    private val sample = Path.of(System.getProperty("chiro.sampleVault") ?: "../sample-vault")
    private val vault: Path =
        createTempDirectory("chiro-facts").resolve("vault").also {
            sample.toFile().copyRecursively(it.toFile())
            it.resolve(".chiro").toFile().deleteRecursively()
        }
    private val service = VaultService(vault).also { it.sync() }

    @AfterTest
    fun cleanUp() {
        vault.parent.toFile().deleteRecursively()
    }

    @Test
    fun `counts, sizes and kinds come from the snapshot`() {
        val snapshot = service.snapshot!!
        val facts = VaultFacts.of(snapshot)
        assertEquals(service.filedDocuments, facts.filed)
        assertEquals(service.inboxDocuments, facts.inbox)
        assertEquals(snapshot.documents.count { it.location.zone == Location.Zone.TRASH }, facts.trash)
        assertEquals(9, facts.areas)
        assertTrue(facts.categories > facts.areas && facts.ids > facts.categories, facts.toString())
        assertEquals(facts.filed, facts.kinds.values.sum())
        assertTrue(facts.kinds.getValue("pdf") > 0)
        assertTrue(facts.filedBytes > 0 && facts.totalBytes > facts.filedBytes + facts.inboxBytes)
        assertTrue(facts.types > 0)
        assertTrue(facts.oldest!! <= facts.newest!!)
        assertEquals("v0", facts.format)
        assertEquals(setOf("0"), facts.notesVersions.keys)
        // Without the OCR page's cache nothing is known about text layers, beyond what chiro's OCR wrote.
        val text = facts.text
        assertEquals(text.files, text.withText + text.ocr + text.noText + text.needOcr + text.unchecked)
        assertEquals(0, text.withText + text.needOcr)
    }
}
