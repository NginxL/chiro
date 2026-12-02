package chiro.core.redaction

import chiro.core.gateway.DocumentText
import chiro.core.service.VaultService
import chiro.core.vault.Location
import java.nio.file.Path
import kotlin.io.path.createTempDirectory
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The known-secrets recall target (≥ 99 % of your own names, IBANs and IDs) on the sample vault:
 * every place the generator wrote one of its invented owner's values, in every text a client can
 * be given, counts as a label.
 */
class RecallEvalTest {
    private val sample = Path.of(System.getProperty("chiro.sampleVault") ?: "../sample-vault")

    /** A copy without `.chiro/`, so the sync never writes into the repository's sample vault. */
    private val temp: Path = createTempDirectory("chiro-recall")
    private val vault: Path =
        temp.resolve("vault").also {
            sample.toFile().copyRecursively(it.toFile())
            it.resolve(".chiro").toFile().deleteRecursively()
        }

    @AfterTest
    fun cleanUp() {
        temp.toFile().deleteRecursively()
    }

    @Test
    fun `the known-secrets list catches the sample owner's data wherever it stands`() {
        val service = VaultService(vault, embedder = null).also { it.sync() }
        val text = DocumentText(vault)
        val values =
            SamplePersona.secrets.entries.map { it.type.placeholder to it.value } +
                listOf("PERSON" to "Hartmann", "ADDRESS" to "Kastanienallee 23")
        val documents =
            service.snapshot!!
                .documents
                .filter { it.location.zone == Location.Zone.VAULT && it.meta.id != null }
                .flatMap { runCatching { text.segments(it) }.getOrDefault(emptyList()) }
                .map { segment ->
                    val labels =
                        values.flatMap { (type, value) ->
                            Regex(Regex.escape(value)).findAll(segment).map {
                                RecallEval.Label(
                                    type,
                                    it.range.first,
                                    it.range.last + 1,
                                )
                            }
                        }
                    segment to labels
                }.filter { it.second.isNotEmpty() }
        val report = RecallEval(SamplePersona.secrets, null).run(documents)
        println("known-secrets recall on the sample vault:\n${report.table()}")
        val total = report.total
        assertTrue(total.gold >= 20, "too few labels: ${total.gold}")
        assertEquals(total.gold, total.list, report.table())
        assertTrue(report.own.gold > 0 && report.own.list == report.own.gold)
    }
}
