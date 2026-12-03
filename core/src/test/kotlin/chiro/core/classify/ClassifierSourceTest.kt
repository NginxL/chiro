package chiro.core.classify

import chiro.core.ai.AiSettings
import chiro.core.ai.Provider
import chiro.core.ai.Providers
import chiro.core.clients.ClientsFile
import chiro.core.config.Environment
import chiro.core.service.VaultService
import java.nio.file.Path
import kotlin.io.path.createTempDirectory
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The classifier on the server's AI providers: which one its entry names, and when it can be called. */
class ClassifierSourceTest {
    private val sample = Path.of(System.getProperty("chiro.sampleVault") ?: "../sample-vault")
    private val temp: Path = createTempDirectory("chiro-classifier-source")
    private val vault = temp.resolve("vault").also { sample.toFile().copyRecursively(it.toFile()) }
    private val clients = vault.resolve("00-09 System/01 Chiro/clients.yaml")
    private val id = "01M9TVFXE0MQ7TSVE7TGHZHX62"

    @AfterTest
    fun cleanUp() {
        temp.toFile().deleteRecursively()
    }

    private val ollama =
        Provider(
            id = "ollama",
            name = "Ollama",
            type = Provider.TYPE_OPENAI,
            baseUrl = "http://ollama:11434/v1",
            trust = "local",
        )

    @Test
    fun `an entry without a provider is Anthropic's, as before`() {
        val classifier = ClassifierClient.parse(clients.readText())!!
        assertEquals(Provider.ANTHROPIC, classifier.provider)
        assertEquals("claude-haiku-5-5", classifier.model)
    }

    @Test
    fun `the model and its provider are set in the entry, every other line as it was`() {
        val before = clients.readText()
        val after = ClientsFile.setClassifierModel(before, id, "ollama", "qwen3:8b")
        val classifier = ClassifierClient.parse(after)!!
        assertEquals("ollama", classifier.provider)
        assertEquals("qwen3:8b", classifier.model)
        // One line changed (the model) and one came (the provider).
        assertEquals(before.lines().size + 1, after.lines().size)
        assertEquals(before.lines().size - 1, before.lines().count { it in after.lines() })
        assertTrue("    provider: ollama" in after.lines(), after)
        // And back again: the provider line stays, naming Anthropic.
        val back = ClientsFile.setClassifierModel(after, id, "anthropic", "claude-haiku-5-5")
        assertEquals(Provider.ANTHROPIC, ClassifierClient.parse(back)!!.provider)
        assertEquals("claude-haiku-5-5", ClassifierClient.parse(back)!!.model)
    }

    @Test
    fun `the classifier runs at the provider its entry names, or says why it cannot`() {
        val service = VaultService(vault, embedder = null).also { it.sync() }
        val said = mutableListOf<String>()
        var settings = AiSettings()
        val asked = mutableListOf<Pair<String, String>>()
        val providers = Providers(settings = { settings }, env = { Environment.of(emptyMap()) })
        val source =
            ClassifierSource(
                service,
                say = { said += it },
                providers = providers,
                model = { provider, model ->
                    asked += provider.id to model
                    ClassifierModel { _, _, _ -> ModelReply("{}") }
                },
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
        // The entry names a provider this server does not have.
        assertNull(source.current())
        assertTrue("its provider \"ollama\" is not set up" in said.single(), said.toString())

        // Once it is set up, the classifier runs there; a local server needs no key.
        settings = AiSettings(listOf(ollama))
        assertNotNull(source.current())
        assertEquals(listOf("ollama" to "qwen3:8b"), asked)
        assertTrue(said.last().startsWith("Cloud classifier: qwen3:8b at Ollama on the classifier view"), said.last())

        // Its address changes: the classifier is built again, for the new one.
        settings = AiSettings(listOf(ollama.copy(baseUrl = "http://192.168.1.20:11434/v1")))
        assertNotNull(source.current())
        assertEquals(2, asked.size)
        assertEquals(3, said.size)

        // And taken away again, nothing is sent.
        settings = AiSettings()
        assertNull(source.current())
        assertTrue("is not set up" in said.last())
    }
}
