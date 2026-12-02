package chiro.server

import chiro.core.knownsecrets.KnownSecretsSource
import chiro.core.owner.Passkey
import chiro.core.owner.Passkeys
import chiro.core.service.VaultService
import chiro.core.vault.CacheDir
import io.ktor.client.plugins.DefaultRequest
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.nio.file.Path
import java.time.Instant
import kotlin.io.path.createDirectories
import kotlin.io.path.createTempDirectory
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * A server with a data folder moves what an older chiro kept in `.chiro/` into it at
 * start, signs nobody out doing so, and a deleted cache signs nobody out after.
 */
class DataFolderTest {
    private val root = createTempDirectory("chiro-data-folder")
    private val vault = root.resolve("vault")
    private val data = root.resolve("data").createDirectories()

    @AfterTest
    fun cleanUp() {
        root.toFile().deleteRecursively()
    }

    @Test
    fun `the owner stays signed in through the move and a deleted cache`() =
        testApplication {
            Path
                .of(System.getProperty("chiro.sampleVault") ?: "../sample-vault")
                .toFile()
                .copyRecursively(vault.toFile())
            vault.resolve(CacheDir.NAME).toFile().deleteRecursively()
            // What an older chiro left in the vault's cache.
            val old = Passkeys(vault.resolve(CacheDir.NAME))
            old.userHandle()
            val passkey =
                Passkey("abcdef01-old-laptop", "Old laptop", credential = "", created = Instant.now().toString())
            old.add(passkey)
            val token = old.startSession(passkey, "Old browser")
            vault.resolve(".chiro/setup.json").writeText("""{"confirmed":["phone"]}""")

            application {
                chiroModule(
                    VaultService(vault).also { it.sync() },
                    data = data,
                    mirrorsRoot = null,
                    ocrTools = null,
                    piiDetector = null,
                    secrets = KnownSecretsSource.NONE,
                    importsRoot = root.resolve("imports"),
                    onSetupLink = {},
                    importFolder = null,
                )
            }
            startApplication()
            val browser =
                createClient {
                    install(DefaultRequest) { header(HttpHeaders.Cookie, "chiro_session_80=$token") }
                }

            suspend fun signedIn(): Boolean =
                Json
                    .parseToJsonElement(browser.get("/api/session").bodyAsText())
                    .jsonObject["signedIn"]!!
                    .jsonPrimitive
                    .content == "true"

            assertTrue(signedIn(), "the move signed the browser out")
            assertTrue(data.resolve("passkeys/credentials.json").exists())
            assertEquals("""{"confirmed":["phone"]}""", data.resolve("setup.json").readText())
            for (gone in listOf("passkeys", "sessions", "setup.json")) {
                assertFalse(vault.resolve(".chiro/$gone").exists(), "$gone is still in .chiro/")
            }
            val server = Json.parseToJsonElement(browser.get("/api/server").bodyAsText()).jsonObject
            assertEquals(data.toString(), server["data"]!!.jsonPrimitive.content)

            vault.resolve(CacheDir.NAME).toFile().deleteRecursively()
            assertTrue(signedIn(), "a deleted cache signed the browser out")
        }
}
