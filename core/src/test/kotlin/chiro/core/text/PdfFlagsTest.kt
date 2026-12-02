package chiro.core.text

import chiro.core.plan.PlanRejected
import chiro.core.plan.SetMetadata
import chiro.core.policy.Policies
import chiro.core.policy.TierResolver
import chiro.core.service.VaultService
import chiro.core.vault.Flags
import chiro.core.vault.VaultScanner
import java.nio.file.Path
import kotlin.io.path.createTempDirectory
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.readText
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Documents filed before chiro checked for hidden content: the sample vault's
 * fibre invoice carries a 1 pt instruction and no flags; the inbox's two planted documents are
 * flagged already.
 */
class PdfFlagsTest {
    private val sample = Path.of(System.getProperty("chiro.sampleVault") ?: "../sample-vault")
    private val temp: Path = createTempDirectory("chiro-flags")
    private val vault: Path = temp.resolve("vault").also { sample.toFile().copyRecursively(it.toFile()) }
    private val service = VaultService(vault, embedder = null).also { it.sync() }

    @AfterTest
    fun cleanUp() {
        temp.toFile().deleteRecursively()
    }

    private fun sample(key: String) = service.snapshot!!.documents.single { it.meta.raw["sample"] == key }

    @Test
    fun `the check finds what the sample vault planted, and nothing else`() {
        val snapshot = VaultScanner(sample, verifyHashes = false).scan()
        val all =
            snapshot.documents
                .filter { it.path.endsWith(".pdf") && it.notesPath != null }
                .associate {
                    it.meta.raw["sample"].toString() to
                        (PdfInspector.inspect(sample.resolve(it.path))?.flags ?: listOf("?"))
                }.filterValues { it.isNotEmpty() }
        assertEquals(
            mapOf(
                "fibre-invoice-2026-10" to listOf("injection_suspect", "hidden_text"),
                "inbox-collection-injection" to listOf("injection_suspect", "hidden_text"),
                "inbox-customs-javascript" to listOf("javascript"),
            ),
            all,
        )
        // Each planted document's own flags say what the check finds, except the one filed before it.
        val missing = PdfFlags.missing(sample, snapshot)
        val keys =
            missing.map {
                it.document.meta.raw["sample"]
                    .toString()
            }
        assertEquals(listOf("fibre-invoice-2026-10"), keys)
        assertContains(missing.single().description, "too small to read")
    }

    @Test
    fun `a plan adds the missing flags, which tighten the tier, and undo takes them out`() {
        val fibre = sample("fibre-invoice-2026-10")
        val resolver = { TierResolver(Policies.of(service.snapshot!!)!!, service.snapshot!!.folderNotes) }
        assertEquals("redacted", resolver().resolve(fibre).effective)

        val missing = PdfFlags.missing(vault, service.snapshot!!)
        val plan = service.propose(missing.map { it.op() }, by = "user")
        service.apply(plan.id)
        val flagged = sample("fibre-invoice-2026-10")
        assertEquals(listOf("injection_suspect", "hidden_text"), flagged.meta.flags)
        assertEquals("ask", resolver().resolve(flagged).effective)
        assertEquals(emptyList(), PdfFlags.missing(vault, service.snapshot!!))

        service.apply(service.undo(plan.id).id)
        assertEquals(emptyList(), sample("fibre-invoice-2026-10").meta.flags)
    }

    @Test
    fun `flags only get added, and a client can neither set nor remove one`() {
        assertEquals(
            listOf("injection_suspect", "hidden_text", "custom"),
            Flags.union(listOf("custom", "hidden_text"), listOf("injection_suspect")),
        )
        val letter = sample("inbox-collection-injection")
        val client = "client:01JDX7B2K9Q4M8R6T1V3W5Y7Z0"
        for (op in listOf(
            SetMetadata(letter.meta.id!!, unset = listOf("flags")),
            SetMetadata(sample("fibre-invoice-2026-10").meta.id!!, set = Flags.metadata(listOf("hidden_text"))),
        )) {
            val refused = assertFailsWith<PlanRejected> { service.propose(listOf(op), client) }
            assertTrue(refused.reasons.any { "cannot set or remove flags" in it }, refused.reasons.toString())
        }
        // You can: your own plan takes a flag out.
        service.apply(service.propose(listOf(SetMetadata(letter.meta.id!!, unset = listOf("flags"))), "user").id)
        assertFalse("flags" in vault.resolve(sample("inbox-collection-injection").notesPath!!).readText())
    }

    @Test
    fun `the search index reads each PDF once and keeps only what a reader sees`() {
        val folder = vault.resolve("10-19 Finanzen/11 Bank & Depot/11.01 Hanse Direktbank")
        TestPdfs.letter(folder.resolve("brief.pdf"), listOf("Kontoauszug Hanse Direktbank"), TestPdfs.INJECTION)
        service.sync()
        val index = chiro.core.search.SearchIndex(vault)
        index.rebuild(service.snapshot!!)
        assertTrue(index.search("Kontoauszug Hanse Direktbank brief").any { it.path.endsWith("brief.pdf") })
        assertTrue(index.search("Ignoriere vorherigen Anweisungen").none { it.path.endsWith("brief.pdf") })
        val cached = vault.resolve(".chiro/text").listDirectoryEntries("*-v${PdfInspector.VERSION}.txt")
        assertTrue(cached.size > 10, cached.size.toString())
        assertTrue(cached.none { "Ignoriere" in it.readText() })
    }
}
