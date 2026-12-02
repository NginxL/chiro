package chiro.server

import chiro.core.knownsecrets.KnownSecretsSource
import chiro.core.owner.Passkeys
import chiro.core.service.VaultService
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import java.nio.file.Path
import kotlin.io.path.createTempDirectory
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The setup's steps after the vault: what is done, the checklist, services, a phone's link. */
class SetupStepsTest {
    private val root = createTempDirectory("chiro-setup-steps")
    private val vault: Path = root.resolve("vault")

    @AfterTest
    fun cleanUp() {
        root.toFile().deleteRecursively()
    }

    private suspend fun ApplicationTestBuilder.start(folder: Path = vault) {
        val service = VaultService(folder).also { it.sync() }
        application {
            chiroModule(
                service,
                ocrTools = null,
                piiDetector = null,
                secrets = KnownSecretsSource.NONE,
                importsRoot = root.resolve("imports"),
                onSetupLink = {},
                importFolder = null,
            )
        }
        startApplication()
    }

    private suspend fun OwnerBrowser.steps(): Map<String, JsonObject> =
        json("/api/setup").obj["steps"]!!.jsonArray.associate { it.str("id")!! to it.obj }

    private fun Map<String, JsonObject>.done(id: String) = this[id]!!["done"]!!.jsonPrimitive.content == "true"

    @Test
    fun `a vault the setup made shows the checklist until its steps are done or it is hidden`() =
        testApplication {
            start()
            val owner = signedIn(vault)
            owner.postJson("/api/setup/vault", """{"structure":"starter","language":"en"}""")
            assertTrue(vault.resolve(".chiro/setup.json").exists())

            var setup = owner.json("/api/setup").obj
            assertEquals("true", setup["card"]!!.jsonPrimitive.content)
            var steps = owner.steps()
            assertEquals(
                listOf("passkey", "vault", "policies", "services", "phone", "client", "backup"),
                steps.keys.toList(),
            )
            assertTrue(steps.done("passkey") && steps.done("vault"))
            assertFalse(steps.done("policies") || steps.done("services") || steps.done("phone") || steps.done("client"))
            assertFalse(steps.done("backup"))
            assertEquals("not set up", steps["backup"]!!.str("detail"))
            assertEquals("default tier Redacted", steps["policies"]!!.str("detail"))

            // The owner confirms what chiro cannot see; the passkey and the vault are not theirs to mark.
            owner.postJson("/api/setup/steps/policies", """{"done":true}""")
            owner.postJson("/api/setup/steps/services")
            assertEquals(HttpStatusCode.NotFound, owner.post("/api/setup/steps/vault").status)
            assertEquals(HttpStatusCode.NotFound, owner.post("/api/setup/steps/nonsense").status)
            steps = owner.steps()
            assertTrue(steps.done("policies") && steps.done("services"))
            owner.postJson("/api/setup/steps/services", """{"done":false}""")
            assertFalse(owner.steps().done("services"))

            // A client in clients.yaml is the client step, seen in the vault.
            owner.postJson("/api/clients", """{"name":"Claude Desktop (Laptop)","trust":"cloud"}""")
            steps = owner.steps()
            assertTrue(steps.done("client"))
            assertEquals("Claude Desktop (Laptop)", steps["client"]!!.str("detail"))

            // A phone's session shows; the step waits for pushes too, or the owner's word.
            val store = Passkeys.of(vault)
            store.startSession(store.all().first(), "Chrome on Android")
            assertContains(owner.steps()["phone"]!!.str("detail")!!, "signed in on Chrome on Android; no pushes")
            assertFalse(owner.steps().done("phone"))

            owner.postJson("/api/setup/card", """{"hidden":true}""")
            setup = owner.json("/api/setup").obj
            assertEquals("false", setup["card"]!!.jsonPrimitive.content)
            assertEquals("true", setup["hidden"]!!.jsonPrimitive.content)
            // Changes need the CSRF token, as every change.
            val bare =
                owner.client.post("/api/setup/steps/phone") {
                    contentType(ContentType.Application.Json)
                    setBody("{}")
                }
            assertEquals(HttpStatusCode.Forbidden, bare.status)
        }

    @Test
    fun `a vault made in the shell shows no checklist, and its steps still work`() =
        testApplication {
            val sample = Path.of(System.getProperty("chiro.sampleVault") ?: "../sample-vault")
            val existing = root.resolve("sample").also { sample.toFile().copyRecursively(it.toFile()) }
            start(existing)
            val owner = signedIn(existing)
            val setup = owner.json("/api/setup").obj
            assertEquals("ready", setup.str("vault"))
            assertEquals("false", setup["card"]!!.jsonPrimitive.content)
            // The sample vault has clients already.
            assertTrue(owner.steps().done("client"))
        }

    @Test
    fun `the services say what is on and which variables turn the rest on, never a secret`() =
        testApplication {
            start()
            val owner = signedIn(vault)
            owner.postJson("/api/setup/vault", """{"structure":"system","language":"en"}""")
            val services = owner.json("/api/setup/services").jsonArray.associate { it.str("id")!! to it.obj }
            assertEquals(
                setOf("address", "ocr", "pii", "injection", "semantic", "secrets", "pushes", "backup", "classifier"),
                services.keys,
            )
            assertEquals("off", services["pushes"]!!.str("state"))
            assertEquals("off", services["ocr"]!!.str("state"))
            assertEquals("off", services["backup"]!!.str("state"))
            assertEquals(
                listOf(
                    "CHIRO_NTFY_URL",
                    "CHIRO_NTFY_TOKEN",
                ),
                services["pushes"]!!["variables"]!!.jsonArray.map {
                    it.jsonPrimitive.content
                },
            )
            // Without pushes there is nothing to test.
            assertEquals(HttpStatusCode.Conflict, owner.post("/api/setup/test-push").status)
        }

    @Test
    fun `a signed-in browser makes a one-time link that enrolls a passkey on the phone`() =
        testApplication {
            start()
            val owner = signedIn(vault)
            val link = owner.postJson("/api/passkeys/link", """{"name":"  Pixel   phone "}""").obj
            assertEquals("Pixel phone", link.str("name"))
            assertEquals("10", link["minutes"]!!.jsonPrimitive.content)
            val url = link.str("link")!!
            assertTrue(url.startsWith("http://localhost/enroll?code="), url)
            val code = url.substringAfter("code=")
            // The phone opens it: the enrollment knows the name; nothing is spent by asking.
            val phone = createClient { }
            val options =
                phone.post("/api/passkeys/enroll/options") {
                    contentType(ContentType.Application.Json)
                    setBody("""{"code":"$code"}""")
                }
            assertEquals(HttpStatusCode.OK, options.status)
            assertContains(options.bodyAsText(), "Pixel phone")
            // Only the code's hash is kept.
            assertTrue(
                vault
                    .resolve(".chiro/passkeys")
                    .toFile()
                    .listFiles()!!
                    .none { it.isFile && code in it.readText() },
            )
        }
}
