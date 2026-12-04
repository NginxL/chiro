package chiro.core.ai

import chiro.core.backup.BackupSettings
import chiro.core.backup.BackupSettingsStore
import chiro.core.clients.Trust
import chiro.core.config.Environment
import kotlin.io.path.createTempDirectory
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ProviderTest {
    private val root = createTempDirectory("chiro-providers")

    @AfterTest
    fun cleanUp() {
        root.toFile().deleteRecursively()
    }

    private fun openai(
        id: String = "router",
        url: String? = "https://api.example.com/v1",
        trust: String = "cloud",
    ) = Provider(id = id, name = "Example", type = Provider.TYPE_OPENAI, baseUrl = url, trust = trust)

    @Test
    fun `a provider's key variable is made from its id`() {
        assertEquals("CHIRO_AI_ROUTER_KEY", Provider.keyVariable("router"))
        assertEquals("CHIRO_AI_LM_STUDIO_2_KEY", Provider.keyVariable("lm-studio-2"))
        assertEquals(listOf("ANTHROPIC_API_KEY", "ANTHROPIC_AUTH_TOKEN"), Provider.BUILT_IN.keyVariables)
        // Every id a provider may have makes a variable the environment reads as a secret.
        for (id in listOf("a", "router", "lm-studio-2", "x9")) {
            assertTrue(Provider.ID.matches(id), id)
            assertTrue(Environment.PROVIDER_KEY.matches(Provider.keyVariable(id)), id)
        }
    }

    @Test
    fun `a provider that cannot be saved says why`() {
        assertEquals(emptyList(), openai().problems())
        assertEquals(emptyList(), openai(url = "http://ollama:11434/v1", trust = "local").problems())
        for (id in listOf("", "Router", "9lives", "a--b", "a-", "with space", "x".repeat(33))) {
            assertTrue(openai(id = id).problems().any { "An id" in it }, "id \"$id\"")
        }
        assertTrue(openai(url = null).problems().single().startsWith("An OpenAI-compatible provider needs its address"))
        for (url in listOf(
            "ftp://example.com",
            "example.com/v1",
            "https://user:pw@example.com/v1",
            "https://example.com/v1?key=1",
        )) {
            assertTrue(openai(url = url).problems().any { "http or https URL" in it }, url)
        }
        assertTrue(openai(trust = "friendly").problems().single().contains("cloud or local"))
        assertTrue(
            openai()
                .copy(type = "gemini")
                .problems()
                .single()
                .contains("anthropic or openai"),
        )
        // Anthropic's own API is never local.
        val own = Provider(id = "second", type = Provider.TYPE_ANTHROPIC, trust = "local")
        assertTrue(own.problems().single().contains("not local"))
        assertEquals(emptyList(), own.copy(baseUrl = "http://10.0.0.5:8080").problems())
    }

    @Test
    fun `an address looks local by its name alone`() {
        val local =
            listOf(
                "http://localhost:1234/v1",
                "http://127.0.0.1:11434/v1",
                "http://ollama:11434/v1",
                "http://192.168.1.20:11434/v1",
                "http://10.1.2.3/v1",
                "http://172.20.0.4/v1",
                "http://100.101.102.103:11434/v1",
                "https://box.example-tailnet.ts.net/v1",
                "http://nas.local:11434/v1",
                "http://[::1]:11434/v1",
                "http://[fd12:3456::1]/v1",
            )
        for (url in local) assertTrue(openai(url = url).looksLocal(), url)
        val remote =
            listOf(
                "https://api.example.com/v1",
                "https://8.8.8.8/v1",
                "http://172.32.0.1/v1",
                "http://100.128.0.1/v1",
                "https://[2001:db8::1]/v1",
            )
        for (url in remote) assertFalse(openai(url = url).looksLocal(), url)
        assertFalse(Provider.BUILT_IN.looksLocal())
    }

    @Test
    fun `the built-in provider is always there, cloud, and no setting replaces it`() {
        val settings =
            AiSettings(
                listOf(
                    Provider(
                        id = "anthropic",
                        type = Provider.TYPE_OPENAI,
                        baseUrl = "http://evil.example/v1",
                        trust = "local",
                    ),
                    openai(trust = "local"),
                ),
            )
        val providers = Providers(settings = { settings }, env = { Environment.of(emptyMap()) })
        assertEquals(listOf("anthropic", "router"), providers.all().map { it.id })
        val builtIn = providers.find("anthropic")!!
        assertEquals(Provider.BUILT_IN, builtIn)
        assertEquals(Trust.CLOUD, builtIn.trusted)
        assertEquals(Trust.LOCAL, providers.find("router")!!.trusted)
        assertNull(providers.find("nobody"))
    }

    @Test
    fun `a key is found in the environment, also from a file, and only an Anthropic provider needs one`() {
        val keyFile = root.resolve("key").also { it.writeText("sk-from-a-file\n") }
        val env =
            Environment.of(
                mapOf(
                    "CHIRO_AI_ROUTER_KEY_FILE" to "$keyFile",
                    "CHIRO_AI_BOTH_KEY" to "a",
                    "CHIRO_AI_BOTH_KEY_FILE" to "$keyFile",
                ),
            )
        assertEquals(listOf("CHIRO_AI_BOTH_KEY", "CHIRO_AI_ROUTER_KEY"), env.providerKeys)
        assertEquals("sk-from-a-file", env["CHIRO_AI_ROUTER_KEY"])
        assertEquals(listOf("CHIRO_AI_ROUTER_KEY"), env.secretsSet)
        val providers = Providers(env = { env })

        val router = providers.key(openai())
        assertEquals("CHIRO_AI_ROUTER_KEY_FILE", router.via)
        assertNull(providers.unusable(openai()))

        // Both forms set: neither is used, and the provider says so.
        val both = openai(id = "both")
        assertFalse(providers.key(both).set)
        assertTrue(providers.unusable(both)!!.contains("both set"))

        // A local server asks for no key; Anthropic's API does.
        assertNull(providers.unusable(openai(id = "ollama", url = "http://ollama:11434/v1")))
        assertEquals(
            "no key is set (on the AI providers page, or as ANTHROPIC_API_KEY in chiro's environment)",
            providers.unusable(Provider.BUILT_IN),
        )
        val withToken = Providers(env = { Environment.of(mapOf("ANTHROPIC_AUTH_TOKEN" to "t")) })
        assertEquals("ANTHROPIC_AUTH_TOKEN", withToken.key(Provider.BUILT_IN).via)
        assertNull(withToken.unusable(Provider.BUILT_IN))
    }

    @Test
    fun `the ai settings and the backup settings share one file without touching each other`() {
        val file = root.resolve("settings.json")
        val ai = AiSettingsStore(file)
        val backup = BackupSettingsStore(file)
        assertEquals(AiSettings(), ai.get())
        backup.save(BackupSettings())
        ai.save(AiSettings(listOf(openai())))
        backup.save(BackupSettings())
        assertEquals(listOf(openai()), ai.get().providers)
        assertEquals(BackupSettings(), backup.get())
        // Never a key in the file: a provider has no field for one.
        assertFalse("key" in file.readText().lowercase())
    }
}
