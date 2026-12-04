package chiro.server

import chiro.core.classify.ClassifierClient
import chiro.core.config.Environment
import chiro.core.knownsecrets.KnownSecretsSource
import chiro.core.service.VaultService
import com.sun.net.httpserver.HttpServer
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import java.net.InetSocketAddress
import java.nio.file.Path
import kotlin.io.path.createTempDirectory
import kotlin.io.path.readText
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The AI providers page: providers are added and changed in the app, a key only ever named. */
class AiApiTest {
    private val root = createTempDirectory("chiro-ai-page")
    private val vault = root.resolve("vault")
    private val settings = root.resolve("settings.json")
    private lateinit var service: VaultService

    @AfterTest
    fun cleanUp() {
        root.toFile().deleteRecursively()
    }

    private fun ApplicationTestBuilder.chiro(env: Map<String, String> = emptyMap()) {
        Path.of(System.getProperty("chiro.sampleVault") ?: "../sample-vault").toFile().copyRecursively(vault.toFile())
        service = VaultService(vault).also { it.sync() }
        application {
            chiroModule(
                service,
                backupSettings = settings,
                ocrTools = null,
                piiDetector = null,
                secrets = KnownSecretsSource.NONE,
                importsRoot = root.resolve("imports"),
                onSetupLink = {},
                importFolder = null,
                environment = Environment.of(env),
            )
        }
    }

    private suspend fun OwnerBrowser.providers() =
        json("/api/ai").obj["providers"]!!.jsonArray.associate {
            it.str("id")!! to
                it.obj
        }

    @Test
    fun `providers are added, changed and removed in the app, and a key is only ever named`() =
        testApplication {
            chiro(mapOf("CHIRO_AI_ROUTER_KEY" to "sk-never-on-the-page-0123456789"))
            startApplication()
            assertEquals(HttpStatusCode.Unauthorized, client.get("/api/ai").status)
            val owner = signedIn(vault)

            // Anthropic's API is there without any setting, and says which variable it lacks.
            val builtIn = owner.providers().values.single()
            assertEquals("anthropic", builtIn.str("id"))
            assertEquals("true", builtIn["builtIn"]!!.jsonPrimitive.content)
            assertEquals("cloud", builtIn.str("trust"))
            assertEquals(null, builtIn.str("keyFrom"))
            assertEquals(
                "No key is set (on the AI providers page, or as ANTHROPIC_API_KEY in chiro's environment).",
                builtIn.str("unusable"),
            )
            assertEquals(
                listOf("Cloud classifier (Claude Haiku)", "Claude (Chat)"),
                builtIn["usedBy"]!!.jsonArray.map { it.jsonPrimitive.content },
            )

            val added =
                owner.postJson(
                    "/api/ai/providers",
                    """{"id":"router","name":"  Example   Router ","type":"openai","baseUrl":"https://api.example.com/v1/","trust":"cloud"}""",
                )
            assertEquals("Added Example Router.", added.str("message"))
            val router = owner.providers().getValue("router")
            assertEquals("Example Router", router.str("name"))
            assertEquals("https://api.example.com/v1", router.str("baseUrl"))
            assertEquals("CHIRO_AI_ROUTER_KEY", router.str("keyFrom"))
            assertEquals(null, router.str("unusable"))
            assertEquals(0, router["warnings"]!!.jsonArray.size)

            // A local server: no key, and the page says where one would be set.
            val local =
                owner.postJson(
                    "/api/ai/providers",
                    """{"id":"ollama","name":"Ollama","type":"openai","baseUrl":"http://ollama:11434/v1","trust":"local"}""",
                )
            assertTrue(
                local.str("message")!!.contains("set it on this page (or as CHIRO_AI_OLLAMA_KEY"),
                local.toString(),
            )
            val ollama = owner.providers().getValue("ollama")
            assertEquals("local", ollama.str("trust"))
            assertEquals(null, ollama.str("unusable"))
            assertEquals(0, ollama["warnings"]!!.jsonArray.size)

            // What cannot be saved says why, and changes nothing.
            for ((body, why) in listOf(
                """{"id":"Bad Id","name":"x","baseUrl":"https://api.example.com/v1"}""" to "An id is",
                """{"id":"nourl","name":"x"}""" to "needs its address",
                """{"id":"odd","name":"x","baseUrl":"https://api.example.com/v1","trust":"friendly"}""" to
                    "cloud or local",
                """{"id":"odd","name":"x","type":"gemini","baseUrl":"https://api.example.com/v1"}""" to
                    "anthropic or openai",
            )) {
                val refused = owner.post("/api/ai/providers", body)
                assertEquals(HttpStatusCode.BadRequest, refused.status, body)
                assertTrue(why in refused.bodyAsText(), refused.bodyAsText())
            }
            assertEquals(
                HttpStatusCode.Conflict,
                owner
                    .post(
                        "/api/ai/providers",
                        """{"id":"router","name":"again","baseUrl":"https://b.example.com/v1"}""",
                    ).status,
            )
            assertEquals(
                HttpStatusCode.Conflict,
                owner
                    .post(
                        "/api/ai/providers",
                        """{"id":"anthropic","name":"mine","baseUrl":"https://b.example.com/v1"}""",
                    ).status,
            )
            assertEquals(
                HttpStatusCode.Conflict,
                owner.post("/api/ai/providers/anthropic", """{"name":"mine","trust":"local"}""").status,
            )
            assertEquals(HttpStatusCode.Conflict, owner.post("/api/ai/providers/anthropic/remove").status)
            assertEquals(HttpStatusCode.NotFound, owner.post("/api/ai/providers/nobody", """{"name":"x"}""").status)
            assertEquals(setOf("anthropic", "router", "ollama"), owner.providers().keys)

            // Trusting an address outside your network as local is allowed, and warned about.
            owner.postJson(
                "/api/ai/providers/router",
                """{"name":"Example Router","baseUrl":"http://api.example.com/v1","trust":"local"}""",
            )
            val warned = owner.providers().getValue("router")
            assertEquals("local", warned.str("trust"))
            assertEquals("openai", warned.str("type"))
            val warnings = warned["warnings"]!!.jsonArray.map { it.jsonPrimitive.content }
            assertEquals(2, warnings.size, warnings.toString())
            assertTrue(warnings[0].contains("does not look like your own network"))
            assertTrue(warnings[1].contains("plain http"))

            // The key's value is nowhere: not in an answer, not in the settings file.
            assertFalse("sk-never" in owner.get("/api/ai").bodyAsText())
            assertFalse("sk-never" in owner.get("/api/server").bodyAsText())
            assertFalse("sk-never" in settings.readText())
            // The Server page lists the key's variable among the secrets that are set.
            val secrets =
                owner.json("/api/server").obj["secrets"]!!.jsonArray.associate {
                    it.str("name")!! to
                        it.str("source")
                }
            assertEquals("CHIRO_AI_ROUTER_KEY", secrets["CHIRO_AI_ROUTER_KEY"])

            assertEquals("Removed Ollama.", owner.postJson("/api/ai/providers/ollama/remove").str("message"))
            assertEquals(setOf("anthropic", "router"), owner.providers().keys)
        }

    @Test
    fun `a provider takes a monthly budget and prices, Anthropic's API too, and keeps them when it changes`() =
        testApplication {
            chiro()
            startApplication()
            val owner = signedIn(vault)
            owner.postJson(
                "/api/ai/providers",
                """{"id":"router","name":"Example Router","baseUrl":"https://api.example.com/v1"}""",
            )
            val fresh = owner.providers().getValue("router")
            assertEquals(null, fresh.str("budgetTokens"))
            assertEquals(null, fresh.str("inputPrice"))
            assertEquals(null, fresh.str("cost"))
            assertEquals(null, fresh.str("exhausted"))
            assertEquals("0", fresh.str("inputTokens"))
            assertEquals("0", fresh.str("calls"))
            // The count starts again on the first day of the next month.
            assertEquals(
                java.time.YearMonth
                    .now()
                    .plusMonths(1)
                    .atDay(1)
                    .toString(),
                fresh.str("resets"),
            )

            val set =
                owner.postJson(
                    "/api/ai/providers/router/budget",
                    """{"budgetTokens":2000000,"inputPrice":0.8,"outputPrice":4}""",
                )
            assertEquals("Example Router may use 2.0M tokens a month; 0 are used.", set.str("message"))
            val router = owner.providers().getValue("router")
            assertEquals("2000000", router.str("budgetTokens"))
            assertEquals("0.8", router.str("inputPrice"))
            assertEquals("4.0", router.str("outputPrice"))
            // Prices and no tokens yet: an estimate of nothing.
            assertEquals("0.0", router.str("cost"))

            // Its name and address change; its budget and prices stay.
            owner.postJson(
                "/api/ai/providers/router",
                """{"name":"Router","baseUrl":"https://api.example.com/v2","trust":"cloud"}""",
            )
            val renamed = owner.providers().getValue("router")
            assertEquals("Router", renamed.str("name"))
            assertEquals("2000000", renamed.str("budgetTokens"))
            assertEquals("4.0", renamed.str("outputPrice"))

            // Anthropic's own API takes a budget and prices, and stays what it is.
            owner.postJson("/api/ai/providers/anthropic/budget", """{"budgetTokens":500000}""")
            val builtIn = owner.providers().getValue("anthropic")
            assertEquals("500000", builtIn.str("budgetTokens"))
            assertEquals("true", builtIn.str("builtIn"))
            assertEquals("cloud", builtIn.str("trust"))
            assertEquals(null, builtIn.str("baseUrl"))
            assertEquals(setOf("anthropic", "router"), owner.providers().keys)
            assertEquals(
                HttpStatusCode.Conflict,
                owner.post("/api/ai/providers/anthropic", """{"name":"mine","trust":"local"}""").status,
            )

            // What is no budget and no price says so, and changes nothing.
            for ((body, why) in listOf(
                """{"budgetTokens":0}""" to "A monthly budget",
                """{"budgetTokens":-1}""" to "A monthly budget",
                """{"inputPrice":-0.5}""" to "A price per million tokens",
            )) {
                val refused = owner.post("/api/ai/providers/router/budget", body)
                assertEquals(HttpStatusCode.BadRequest, refused.status, body)
                assertTrue(why in refused.bodyAsText(), refused.bodyAsText())
            }
            assertEquals(HttpStatusCode.NotFound, owner.post("/api/ai/providers/nobody/budget", "{}").status)
            assertEquals("2000000", owner.providers().getValue("router").str("budgetTokens"))

            // Taken away again: no limit, and Anthropic's API leaves no setting behind.
            assertEquals(
                "Router has no monthly budget.",
                owner.postJson("/api/ai/providers/router/budget", "{}").str("message"),
            )
            assertEquals(null, owner.providers().getValue("router").str("budgetTokens"))
            owner.postJson("/api/ai/providers/anthropic/budget", "{}")
            assertEquals(null, owner.providers().getValue("anthropic").str("budgetTokens"))
            assertFalse("\"anthropic\"" in settings.readText(), settings.readText())
        }

    @Test
    fun `the classifier is given a model at a provider, and that provider cannot be removed`() =
        testApplication {
            chiro()
            startApplication()
            val owner = signedIn(vault)
            owner.postJson(
                "/api/ai/providers",
                """{"id":"ollama","name":"Ollama","baseUrl":"http://ollama:11434/v1","trust":"local"}""",
            )
            val classifier =
                owner.json("/api/clients").obj["clients"]!!.jsonArray.first {
                    it.str("kind") ==
                        "classifier"
                }
            val id = classifier.str("id")!!
            assertEquals("anthropic", classifier.str("provider"))
            assertEquals("Anthropic", classifier.str("providerName"))
            assertEquals("false", classifier.obj["apiKey"]!!.jsonPrimitive.content)
            assertEquals(
                "Anthropic cannot be called: no key is set (on the AI providers page, or as ANTHROPIC_API_KEY in chiro's environment).",
                classifier.str("providerProblem"),
            )

            assertEquals(
                HttpStatusCode.BadRequest,
                owner.post("/api/clients/$id/model", """{"provider":"nobody","model":"m"}""").status,
            )
            assertEquals(
                HttpStatusCode.BadRequest,
                owner.post("/api/clients/$id/model", """{"provider":"ollama","model":"two words"}""").status,
            )
            val done = owner.postJson("/api/clients/$id/model", """{"provider":"ollama","model":"qwen3:8b"}""")
            assertEquals("Cloud classifier (Claude Haiku) now asks qwen3:8b at Ollama.", done.str("message"))
            service.sync()
            val now = ClassifierClient.of(service.snapshot!!)!!
            assertEquals("ollama" to "qwen3:8b", now.provider to now.model)
            val shown =
                owner
                    .json("/api/clients")
                    .obj["clients"]!!
                    .jsonArray
                    .first { it.str("kind") == "classifier" }
            assertEquals("Ollama", shown.str("providerName"))
            assertEquals("true", shown.obj["apiKey"]!!.jsonPrimitive.content, "a local server needs no key")
            assertEquals(null, shown.str("providerProblem"))

            // In use: it stays until the classifier has another provider.
            val refused = owner.post("/api/ai/providers/ollama/remove")
            assertEquals(HttpStatusCode.Conflict, refused.status)
            assertTrue("used by Cloud classifier" in refused.bodyAsText(), refused.bodyAsText())
            owner.postJson("/api/clients/$id/model", """{"provider":"anthropic","model":"claude-haiku-5-5"}""")
            service.sync()
            owner.postJson("/api/ai/providers/ollama/remove")
        }

    @Test
    fun `the check asks a provider for its models and says when it does not answer`() =
        testApplication {
            val provider =
                HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
                    createContext("/v1/models") { exchange ->
                        val ok = exchange.requestHeaders.getFirst("Authorization") == "Bearer sk-check-0123456789"
                        val bytes = """{"data":[{"id":"model-b"},{"id":"model-a"}]}""".encodeToByteArray()
                        exchange.sendResponseHeaders(if (ok) 200 else 401, bytes.size.toLong())
                        exchange.responseBody.use { it.write(bytes) }
                    }
                    start()
                }
            try {
                val address = "http://127.0.0.1:${provider.address.port}/v1"
                chiro(
                    mapOf("CHIRO_AI_GOOD_KEY" to "sk-check-0123456789", "CHIRO_AI_WRONG_KEY" to "sk-wrong-0123456789"),
                )
                startApplication()
                val owner = signedIn(vault)
                owner.postJson("/api/ai/providers", """{"id":"good","name":"Good","baseUrl":"$address"}""")
                owner.postJson("/api/ai/providers", """{"id":"wrong","name":"Wrong","baseUrl":"$address"}""")

                val good = owner.postJson("/api/ai/providers/good/check")
                assertEquals("true", good.obj["ok"]!!.jsonPrimitive.content)
                assertEquals("Good answers and offers 2 model(s).", good.str("message"))
                assertEquals(
                    listOf("model-a", "model-b"),
                    good.obj["models"]!!.jsonArray.map { it.jsonPrimitive.content },
                )

                val wrong = owner.postJson("/api/ai/providers/wrong/check")
                assertEquals("false", wrong.obj["ok"]!!.jsonPrimitive.content)
                assertEquals("Wrong did not answer the check: HTTP 401.", wrong.str("message"))

                // Anthropic's API without a key: nothing is called.
                val builtIn = owner.postJson("/api/ai/providers/anthropic/check")
                assertEquals(
                    "Anthropic did not answer the check: no key is set (on the AI providers page, or as ANTHROPIC_API_KEY in chiro's environment).",
                    builtIn.str("message"),
                )
                assertEquals(HttpStatusCode.NotFound, owner.post("/api/ai/providers/nobody/check").status)
            } finally {
                provider.stop(0)
            }
        }
}
