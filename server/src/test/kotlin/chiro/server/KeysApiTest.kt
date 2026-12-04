package chiro.server

import chiro.core.config.Environment
import chiro.core.config.SecretResolver
import chiro.core.config.SecretStore
import chiro.core.knownsecrets.Age
import chiro.core.knownsecrets.KnownSecretsSource
import chiro.core.service.VaultService
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.jsonArray
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.createTempDirectory
import kotlin.io.path.isRegularFile
import kotlin.io.path.readBytes
import kotlin.io.path.readText
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** Keys and passwords set in the web app: written, never read back, audited, and the environment first. */
class KeysApiTest {
    private val root = createTempDirectory("chiro-keys")
    private val vault = root.resolve("vault")
    private val data = root.resolve("data").createDirectories()
    private val key = Age.generateIdentity()

    // Invented values only.
    private val anthropic = "sk-ant-invented-never-shown-0123456789"
    private val router = "sk-or-invented-never-shown-9876543210"

    @AfterTest
    fun cleanUp() {
        root.toFile().deleteRecursively()
    }

    private fun ApplicationTestBuilder.chiro(env: Map<String, String>) {
        Path.of(System.getProperty("chiro.sampleVault") ?: "../sample-vault").toFile().copyRecursively(vault.toFile())
        application {
            chiroModule(
                VaultService(vault).also { it.sync() },
                data = data,
                ocrTools = null,
                piiDetector = null,
                secrets = KnownSecretsSource.NONE,
                importsRoot = root.resolve("imports"),
                onSetupLink = {},
                importFolder = null,
                mirrorsRoot = null,
                environment = Environment.of(env),
            )
        }
    }

    private suspend fun OwnerBrowser.keys() =
        json("/api/keys").obj["secrets"]!!.jsonArray.associate { it.str("name")!! to it.obj }

    /** Everything chiro wrote that a value must never be in: the audit log and the vault's other files. */
    private fun written(): String =
        Files.walk(vault).use { s -> s.filter { it.isRegularFile() }.toList() }.joinToString("\n") {
            runCatching { it.readText() }.getOrDefault("")
        }

    private fun audit(): List<String> =
        Files
            .walk(vault)
            .use { s ->
                s
                    .filter { it.isRegularFile() && it.toString().endsWith(".jsonl") && "audit" in it.toString() }
                    .toList()
            }.flatMap { it.readText().lines() }
            .filter { "\"tool\":\"secret\"" in it }

    @Test
    fun `a key is set, replaced and cleared, never read back, and each change is audited`() =
        testApplication {
            chiro(mapOf("CHIRO_SECRETS_KEY" to key))
            startApplication()
            assertEquals(HttpStatusCode.Unauthorized, client.get("/api/keys").status)
            assertEquals(HttpStatusCode.Unauthorized, client.post("/api/keys/ANTHROPIC_API_KEY").status)
            val owner = signedIn(vault, data)

            val page = owner.json("/api/keys").obj
            assertEquals("ready", page["store"]!!.str("state"))
            assertEquals("environment", page["masterKey"]!!.str("source"))
            assertFalse("ANTHROPIC_API_KEY" in owner.keys(), "an unset key is not listed")

            val set = owner.postJson("/api/keys/ANTHROPIC_API_KEY", """{"value":"$anthropic\n"}""")
            assertEquals("ANTHROPIC_API_KEY is set.", set.str("message"))
            val after = owner.keys().getValue("ANTHROPIC_API_KEY")
            assertEquals("app", after.str("source"))
            assertNotNull(after.str("changed"))
            assertEquals(null, after.str("via"))
            assertEquals(
                "ANTHROPIC_API_KEY is replaced.",
                owner.postJson("/api/keys/ANTHROPIC_API_KEY", """{"value":"$anthropic-2"}""").str("message"),
            )

            // The provider has its key now, from the app.
            val anthropicProvider =
                owner
                    .json("/api/ai")
                    .obj["providers"]!!
                    .jsonArray
                    .single { it.str("id") == "anthropic" }
            assertEquals(null, anthropicProvider.str("unusable"))
            assertEquals("app", anthropicProvider.obj["key"]!!.str("source"))

            // No answer, page or file holds a value.
            for (path in listOf("/api/keys", "/api/server", "/api/ai", "/api/backup")) {
                assertFalse(anthropic in owner.get(path).bodyAsText(), "a value in $path")
            }
            assertEquals("ANTHROPIC_API_KEY is cleared.", owner.parsedDelete("/api/keys/ANTHROPIC_API_KEY"))
            assertFalse("ANTHROPIC_API_KEY" in owner.keys())
            assertEquals(
                "Nothing was set for ANTHROPIC_API_KEY in the web app.",
                owner.parsedDelete("/api/keys/ANTHROPIC_API_KEY"),
            )

            val records = audit()
            assertEquals(3, records.size, records.toString())
            assertTrue(records[0].contains("\"decision\":\"set\"") && records[0].contains("\"by\":\"user\""))
            assertTrue(records[1].contains("\"decision\":\"replaced\""))
            assertTrue(records[2].contains("\"decision\":\"cleared\""))
            assertTrue(records.all { "\"target\":\"ANTHROPIC_API_KEY\"" in it })
            assertFalse(anthropic in written(), "a value in the vault")
            assertFalse(anthropic in data.resolve("secrets.age").readText(Charsets.ISO_8859_1))
        }

    @Test
    fun `only secrets are taken, the master key never, and the environment's value comes first`() =
        testApplication {
            chiro(mapOf("CHIRO_SECRETS_KEY" to key, "CHIRO_NTFY_TOKEN" to "tk_inventedfromtheenvironment01"))
            startApplication()
            val owner = signedIn(vault, data)
            for (name in listOf("CHIRO_SECRETS_KEY", "CHIRO_PUBLIC_URL", "PATH")) {
                val refused = owner.post("/api/keys/$name", """{"value":"invented"}""")
                assertEquals(HttpStatusCode.BadRequest, refused.status, name)
                assertContains(refused.bodyAsText(), "is not a secret chiro keeps in the web app")
            }
            assertEquals(
                HttpStatusCode.BadRequest,
                owner.post("/api/keys/CHIRO_NTFY_TOKEN", """{"value":" "}""").status,
            )

            val waits = owner.postJson("/api/keys/CHIRO_NTFY_TOKEN", """{"value":"tk_inventedfromthewebapp0000001"}""")
            assertContains(waits.str("message")!!, "The environment sets it too")
            val token = owner.keys().getValue("CHIRO_NTFY_TOKEN")
            assertEquals("environment", token.str("source"))
            assertEquals("CHIRO_NTFY_TOKEN", token.str("via"))
            assertEquals("true", token.str("shadowed"))
            assertEquals(
                "CHIRO_NTFY_TOKEN is cleared here; the environment's value is used.",
                owner.parsedDelete("/api/keys/CHIRO_NTFY_TOKEN"),
            )
            // An rclone remote's type is one of rclone's backends.
            assertEquals(
                HttpStatusCode.BadRequest,
                owner.post("/api/keys/RCLONE_CONFIG_BOX_TYPE", """{"value":"pcloud; rm -rf"}""").status,
            )
        }

    @Test
    fun `the list holds those set, in the environment or the app, and those with a problem`() =
        testApplication {
            val missing = root.resolve("no-such-file").toString()
            chiro(
                mapOf(
                    "CHIRO_SECRETS_KEY" to key,
                    "RESTIC_REST_PASSWORD" to "invented-rest-password-1",
                    "AWS_ACCESS_KEY_ID_FILE" to missing,
                ),
            )
            startApplication()
            val owner = signedIn(vault, data)
            owner.postJson(
                "/api/ai/providers",
                """{"id":"router","name":"Router","type":"openai","baseUrl":"https://api.example.com/v1","trust":"cloud"}""",
            )
            assertEquals(listOf("RESTIC_REST_PASSWORD", "AWS_ACCESS_KEY_ID"), owner.keys().keys.toList())
            val broken = owner.keys().getValue("AWS_ACCESS_KEY_ID")
            assertContains(broken.str("problem")!!, "cannot be read")

            owner.postJson("/api/keys/CHIRO_AI_ROUTER_KEY", """{"value":"$router"}""")
            val listed = owner.keys()
            assertEquals("app", listed.getValue("CHIRO_AI_ROUTER_KEY").str("source"))
            assertEquals("environment", listed.getValue("RESTIC_REST_PASSWORD").str("source"))
            for (unset in listOf(
                "ANTHROPIC_API_KEY",
                "ANTHROPIC_AUTH_TOKEN",
                "RESTIC_REST_USERNAME",
                "CHIRO_NTFY_TOKEN",
            )) {
                assertFalse(unset in listed, "$unset is not set")
            }
            assertFalse("CHIRO_SECRETS_KEY" in listed, "the master key has its own line")
        }

    @Test
    fun `a provider pointed at another address loses its key from the app`() =
        testApplication {
            chiro(mapOf("CHIRO_SECRETS_KEY" to key))
            startApplication()
            val owner = signedIn(vault, data)
            owner.postJson(
                "/api/ai/providers",
                """{"id":"router","name":"Router","type":"openai","baseUrl":"https://api.example.com/v1","trust":"cloud"}""",
            )
            owner.postJson("/api/keys/CHIRO_AI_ROUTER_KEY", """{"value":"$router"}""")
            // The same address: the key stays.
            assertEquals(
                "Saved Router.",
                owner
                    .postJson(
                        "/api/ai/providers/router",
                        """{"name":"Router","baseUrl":"https://api.example.com/v1","trust":"cloud"}""",
                    ).str("message"),
            )
            val moved =
                owner.postJson(
                    "/api/ai/providers/router",
                    """{"name":"Router","baseUrl":"https://elsewhere.example/v1","trust":"cloud"}""",
                )
            assertContains(moved.str("message")!!, "is cleared: set it again for the new one")
            assertFalse("CHIRO_AI_ROUTER_KEY" in owner.keys())
            assertTrue(audit().last().contains("\"decision\":\"cleared\""))
        }

    @Test
    fun `without a master key nothing can be set, and the answer says how to make one`() =
        testApplication {
            chiro(emptyMap())
            startApplication()
            val owner = signedIn(vault, data)
            assertEquals("no_key", owner.json("/api/keys").obj["store"]!!.str("state"))
            val refused = owner.post("/api/keys/ANTHROPIC_API_KEY", """{"value":"$anthropic"}""")
            assertEquals(HttpStatusCode.Conflict, refused.status)
            assertContains(refused.bodyAsText(), "chiro keygen")
            assertFalse(data.resolve("secrets.age").isRegularFile())
        }

    @Test
    fun `a store the master key does not open is left alone, and every page says what to do`() =
        testApplication {
            // Made with another key: one chiro had before, say.
            SecretResolver(
                Environment.of(mapOf("CHIRO_SECRETS_KEY" to Age.generateIdentity())),
                SecretStore(data.resolve("secrets.age")),
            ).set("ANTHROPIC_API_KEY", anthropic)
            val before = data.resolve("secrets.age").readBytes()
            chiro(mapOf("CHIRO_SECRETS_KEY" to key))
            startApplication()
            val owner = signedIn(vault, data)

            assertEquals("locked", owner.json("/api/keys").obj["store"]!!.str("state"))
            assertContains(owner.json("/api/counts").obj.str("keysLocked")!!, "made with another key")
            val services = owner.json("/api/setup/services").jsonArray.associate { it.str("id")!! to it.obj }
            assertEquals("problem", services.getValue("secrets").str("state"))
            assertFalse("ANTHROPIC_API_KEY" in owner.keys())

            val refused = owner.post("/api/keys/ANTHROPIC_API_KEY", """{"value":"$anthropic-new"}""")
            assertEquals(HttpStatusCode.Conflict, refused.status)
            assertTrue(data.resolve("secrets.age").readBytes().contentEquals(before), "the file is untouched")
            assertTrue(audit().isEmpty())
        }

    @Test
    fun `the backups' password set in the app counts at once`() =
        testApplication {
            chiro(mapOf("CHIRO_SECRETS_KEY" to key))
            startApplication()
            val owner = signedIn(vault, data)
            assertEquals("unset", owner.json("/api/backup").obj["password"]!!.str("state"))
            owner.postJson("/api/keys/CHIRO_BACKUP_PASSWORD", """{"value":"invented-backup-password-1"}""")
            val password = owner.json("/api/backup").obj["password"]!!
            assertEquals("set", password.str("state"))
            assertEquals("app", password.obj["secret"]!!.str("source"))
            assertFalse("invented-backup-password-1" in owner.get("/api/backup").bodyAsText())
        }

    private suspend fun OwnerBrowser.parsedDelete(path: String): String? =
        OwnerBrowser.parsed(delete(path)).str("message")
}
