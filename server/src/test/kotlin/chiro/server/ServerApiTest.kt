package chiro.server

import chiro.core.config.Environment
import chiro.core.knownsecrets.KnownSecretsSource
import chiro.core.service.VaultService
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import java.nio.file.Path
import kotlin.io.path.createTempDirectory
import kotlin.io.path.writeText
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The Server page: where each setting comes from, which secrets are set, never their values. */
class ServerApiTest {
    private val root = createTempDirectory("chiro-server-page")
    private val vault = root.resolve("vault")

    @AfterTest
    fun cleanUp() {
        root.toFile().deleteRecursively()
    }

    @Test
    fun `the server page names sources and secrets, never a secret's value`() =
        testApplication {
            Path
                .of(
                    System.getProperty("chiro.sampleVault") ?: "../sample-vault",
                ).toFile()
                .copyRecursively(vault.toFile())
            val tokenFile = root.resolve("ntfy-token").also { it.writeText("tk_neverontheserverpage1234567\n") }
            val environment =
                Environment.of(
                    mapOf(
                        "CHIRO_COMPANIONS" to "ollama,pii",
                        "ANTHROPIC_API_KEY" to "sk-ant-never-on-the-page",
                        "CHIRO_NTFY_TOKEN_FILE" to "$tokenFile",
                        "CHIRO_SECRETS_KEY" to "AGE-SECRET-KEY-NEVER-ON-THE-PAGE",
                        "CHIRO_SECRETS_KEY_FILE" to "$tokenFile",
                    ),
                )
            application {
                chiroModule(
                    VaultService(vault).also { it.sync() },
                    ocrTools = null,
                    piiDetector = null,
                    secrets = KnownSecretsSource.NONE,
                    importsRoot = root.resolve("imports"),
                    onSetupLink = {},
                    importFolder = null,
                    environment = environment,
                )
            }
            startApplication()
            assertEquals(HttpStatusCode.Unauthorized, client.get("/api/server").status)

            val owner = signedIn(vault)
            val body = owner.get("/api/server").bodyAsText()
            for (value in listOf("sk-ant-never", "tk_neveron", "AGE-SECRET-KEY-NEVER")) {
                assertFalse(value in body, "a secret's value on the page: $value")
            }
            val page = owner.json("/api/server").obj
            assertEquals(
                mapOf("ollama" to "\"http://ollama:11434\"", "pii" to "\"http://pii:3000\""),
                page["companions"]!!.jsonObject.mapValues { it.value.toString() },
            )
            val secrets = page["secrets"]!!.jsonArray.associate { it.str("name")!! to it.obj }
            assertEquals("ANTHROPIC_API_KEY", secrets["ANTHROPIC_API_KEY"]!!.str("source"))
            assertEquals("CHIRO_NTFY_TOKEN_FILE", secrets["CHIRO_NTFY_TOKEN"]!!.str("source"))
            assertEquals(null, secrets["CHIRO_SECRETS_KEY"]!!.str("source"))
            assertTrue(secrets["CHIRO_SECRETS_KEY"]!!.str("problem")!!.contains("both set"))
            assertEquals(1, page["problems"]!!.jsonArray.size)
            val services = page["services"]!!.jsonArray.associate { it.str("id")!! to it.obj }
            assertEquals("off", services["pii"]!!.str("state"), "no detector was given, whatever the environment says")
        }
}
