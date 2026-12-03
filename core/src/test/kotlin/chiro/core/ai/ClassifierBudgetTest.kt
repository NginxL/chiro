package chiro.core.ai

import chiro.core.classify.ClassifierModel
import chiro.core.classify.ClassifierSource
import chiro.core.classify.ModelReply
import chiro.core.clients.ClientsFile
import chiro.core.config.Environment
import chiro.core.service.VaultService
import java.nio.file.Path
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import kotlin.io.path.createTempDirectory
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The classifier and its provider's monthly budget: used up, the rules' suggestions stay, said once. */
class ClassifierBudgetTest {
    private val sample = Path.of(System.getProperty("chiro.sampleVault") ?: "../sample-vault")
    private val temp: Path = createTempDirectory("chiro-classifier-budget")
    private val vault = temp.resolve("vault").also { sample.toFile().copyRecursively(it.toFile()) }
    private val clients = vault.resolve("00-09 System/01 Chiro/clients.yaml")
    private val id = "01M9TVFXE0MQ7TSVE7TGHZHX62"

    @AfterTest
    fun cleanUp() {
        temp.toFile().deleteRecursively()
    }

    @Test
    fun `a classifier whose provider's budget is used up leaves the rules' suggestions, and says so once`() {
        var now = Instant.parse("2031-05-20T08:00:00Z")
        val clock =
            object : Clock() {
                override fun instant(): Instant = now

                override fun getZone(): ZoneId = ZoneId.of("UTC")

                override fun withZone(zone: ZoneId): Clock = this
            }
        val usage = AiUsage(temp.resolve("ai-usage.json"), clock)
        val ollama =
            Provider(
                id = "ollama",
                name = "Ollama",
                type = Provider.TYPE_OPENAI,
                baseUrl = "http://ollama:11434/v1",
                trust = "local",
                budgetTokens = 50_000,
            )
        var settings = AiSettings(listOf(ollama))
        val providers = Providers(settings = { settings }, env = { Environment.of(emptyMap()) }, usage = usage)
        val service = VaultService(vault, embedder = null).also { it.sync() }
        val said = mutableListOf<String>()
        val source =
            ClassifierSource(
                service,
                say = { said += it },
                providers = providers,
                model = { _, _ -> ClassifierModel { _, _, _ -> ModelReply("{}") } },
            )
        clients.writeText(
            ClientsFile.setClassifierModel(
                clients.readText().replace("active: false", "active: true"),
                id,
                "ollama",
                "qwen3:8b",
            ),
        )
        service.sync()

        assertNotNull(source.current())
        assertEquals(1, said.size)
        usage.add("ollama", 30_000, 4_000)
        assertNotNull(source.current())

        // The month's budget is reached: no classifier, and one line that says why and until when.
        usage.add("ollama", 15_000, 1_000)
        assertNull(source.current())
        assertEquals(
            "Cloud classifier: active, but its monthly budget is used up (50.0k of 50.0k tokens); it starts again " +
                "on 1 June, or raise it under AI providers; suggestions are the rules' alone.",
            said.last(),
        )
        repeat(3) { assertNull(source.current()) }
        assertEquals(2, said.size)

        // A higher budget, or the next month, and it runs again.
        settings = AiSettings(listOf(ollama.copy(budgetTokens = 80_000)))
        assertNotNull(source.current())
        assertTrue(said.last().startsWith("Cloud classifier: qwen3:8b at Ollama"), said.last())
        settings = AiSettings(listOf(ollama))
        assertNull(source.current())
        now = Instant.parse("2031-06-01T00:00:01Z")
        assertNotNull(source.current())
        assertEquals(5, said.size)
    }
}
