package chiro.server

import chiro.core.knownsecrets.KnownSecretsSource
import chiro.core.owner.Passkeys
import chiro.core.service.VaultService
import chiro.server.web.RelyingParty
import io.ktor.client.HttpClient
import io.ktor.client.plugins.cookies.HttpCookies
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.nio.file.Path
import kotlin.io.path.createTempDirectory
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** The owner's sign-in with passkeys, through the WebAuthn ceremonies a browser runs. */
class PasskeyTest {
    private val sample = Path.of(System.getProperty("chiro.sampleVault") ?: "../sample-vault")
    private val root = createTempDirectory("chiro-passkeys")
    private val vault: Path = root.resolve("vault").also { sample.toFile().copyRecursively(it.toFile()) }
    private val service = VaultService(vault).also { it.sync() }
    private val store = Passkeys.of(vault)

    /** The test engine's address; WebAuthn allows http on localhost. */
    private val origin = "http://localhost"

    @AfterTest
    fun cleanUp() {
        root.toFile().deleteRecursively()
    }

    private fun ApplicationTestBuilder.start() {
        application { chiroModule(service, ocrTools = null, piiDetector = null, secrets = KnownSecretsSource.NONE) }
    }

    private fun ApplicationTestBuilder.browser(): HttpClient =
        createClient {
            install(HttpCookies)
            followRedirects = false
        }

    private suspend fun HttpClient.postJson(
        path: String,
        body: JsonObject,
        csrf: String? = null,
    ): HttpResponse =
        post(path) {
            contentType(ContentType.Application.Json)
            csrf?.let { header("X-Chiro-CSRF", it) }
            setBody(body.toString())
        }

    private suspend fun HttpResponse.json(): JsonObject = Json.parseToJsonElement(bodyAsText()).jsonObject

    private suspend fun HttpClient.session(): JsonObject = get("/api/session").json()

    /** Enrolls [authenticator] through a link from the server's shell; the response of the last step. */
    private suspend fun HttpClient.enroll(
        authenticator: SoftAuthenticator,
        code: String,
    ): HttpResponse {
        val options = postJson("/api/passkeys/enroll/options", buildJsonObject { put("code", code) })
        assertEquals(HttpStatusCode.OK, options.status, options.bodyAsText())
        val o = options.json()
        val credential = authenticator.create(o["publicKey"]!!.jsonObject)
        return postJson(
            "/api/passkeys/enroll",
            buildJsonObject {
                put("ceremony", o["ceremony"]!!.jsonPrimitive.content)
                put("code", code)
                put("credential", credential)
            },
        )
    }

    private suspend fun HttpClient.login(
        authenticator: SoftAuthenticator,
        origin: String = this@PasskeyTest.origin,
    ): HttpResponse {
        val o = postJson("/api/passkeys/login/options", buildJsonObject {}).json()
        val credential = authenticator.get(o["publicKey"]!!.jsonObject, origin)
        return postJson(
            "/api/passkeys/login",
            buildJsonObject {
                put("ceremony", o["ceremony"]!!.jsonPrimitive.content)
                put("credential", credential)
            },
        )
    }

    @Test
    fun `the first passkey comes through a link from the shell, then signs in, and only from the right origin`() =
        testApplication {
            start()
            val laptop = SoftAuthenticator(origin)
            val browser = browser()
            val state = browser.session()["passkeys"]!!.jsonObject
            assertEquals("true", state["ready"]!!.jsonPrimitive.content)
            assertEquals("false", state["enrolled"]!!.jsonPrimitive.content)
            // Nothing to sign in with yet.
            assertEquals(
                HttpStatusCode.Conflict,
                browser.postJson("/api/passkeys/login/options", buildJsonObject {}).status,
            )
            // A wrong code opens nothing.
            assertEquals(
                HttpStatusCode.Gone,
                browser.postJson("/api/passkeys/enroll/options", buildJsonObject { put("code", "wrong") }).status,
            )

            val code = store.enrollCode("MacBook")
            val enrolled = browser.enroll(laptop, code)
            assertEquals(HttpStatusCode.OK, enrolled.status, enrolled.bodyAsText())
            val cookie =
                enrolled.headers
                    .getAll(HttpHeaders.SetCookie)
                    .orEmpty()
                    .joinToString()
            assertContains(cookie, "chiro_session_80=")
            assertContains(cookie, "HttpOnly")
            assertContains(cookie, "SameSite=Strict")
            assertEquals("MacBook", store.all().single().name)
            // Signed in at once, and the link is spent.
            assertEquals("true", browser.session()["signedIn"]!!.jsonPrimitive.content)
            assertEquals(HttpStatusCode.OK, browser.get("/api/overview").status)
            assertEquals(
                HttpStatusCode.Gone,
                browser().postJson("/api/passkeys/enroll/options", buildJsonObject { put("code", code) }).status,
            )

            // A new browser signs in with the passkey.
            val other = browser()
            assertEquals(HttpStatusCode.Unauthorized, other.get("/api/overview").status)
            val signedIn = other.login(laptop)
            assertEquals(HttpStatusCode.OK, signedIn.status, signedIn.bodyAsText())
            assertEquals(HttpStatusCode.OK, other.get("/api/overview").status)

            // A phishing page's assertion (another origin) fails, and so does an unknown passkey.
            val phished = browser().login(laptop, origin = "http://localhost.evil.example")
            assertEquals(HttpStatusCode.Unauthorized, phished.status)
            val stranger = SoftAuthenticator(origin)
            val unknown =
                browser().let { b ->
                    val o = b.postJson("/api/passkeys/login/options", buildJsonObject {}).json()
                    // The options name this chiro's passkeys only (dev and prod share one RP ID on a host).
                    val allowed = o["publicKey"]!!.jsonObject["allowCredentials"]!!.jsonArray
                    assertEquals(1, allowed.size)
                    val credential =
                        stranger.create(
                            buildJsonObject {
                                put("challenge", "x")
                                put("user", buildJsonObject { put("id", "AA") })
                            },
                        )
                    b.postJson(
                        "/api/passkeys/login",
                        buildJsonObject {
                            put("ceremony", o["ceremony"]!!.jsonPrimitive.content)
                            put("credential", credential)
                        },
                    )
                }
            assertTrue(unknown.status.value in setOf(400, 401), unknown.status.toString())

            // A step is used once: replaying a whole sign-in fails.
            val o = browser.postJson("/api/passkeys/login/options", buildJsonObject {}).json()
            val answer =
                buildJsonObject {
                    put("ceremony", o["ceremony"]!!.jsonPrimitive.content)
                    put("credential", laptop.get(o["publicKey"]!!.jsonObject))
                }
            assertEquals(HttpStatusCode.OK, browser().postJson("/api/passkeys/login", answer).status)
            assertEquals(HttpStatusCode.Conflict, browser().postJson("/api/passkeys/login", answer).status)
        }

    @Test
    fun `a signed-in owner adds a passkey, removes one but never the last, and removing it signs its sessions out`() =
        testApplication {
            start()
            val laptop = SoftAuthenticator(origin)
            val phone = SoftAuthenticator(origin)
            val browser = browser()
            assertEquals(HttpStatusCode.OK, browser.enroll(laptop, store.enrollCode("MacBook")).status)
            val csrf = browser.session()["csrf"]!!.jsonPrimitive.content

            // Adding needs the session and the CSRF token, like every change.
            assertEquals(
                HttpStatusCode.Forbidden,
                browser.postJson("/api/passkeys/register/options", buildJsonObject {}).status,
            )
            val o = browser.postJson("/api/passkeys/register/options", buildJsonObject {}, csrf).json()
            // The new one may not be one this chiro has already.
            val excluded = o["publicKey"]!!.jsonObject["excludeCredentials"]!!.jsonArray
            assertEquals(1, excluded.size)
            val added =
                browser.postJson(
                    "/api/passkeys/register",
                    buildJsonObject {
                        put("ceremony", o["ceremony"]!!.jsonPrimitive.content)
                        put("credential", phone.create(o["publicKey"]!!.jsonObject))
                        put("name", "Pixel")
                    },
                    csrf,
                )
            assertEquals(HttpStatusCode.OK, added.status, added.bodyAsText())
            val listed = browser.get("/api/passkeys").bodyAsText()
            assertContains(listed, "Pixel")
            assertContains(listed, "MacBook")

            // The phone signs in elsewhere; removing its passkey ends that session.
            val phoneBrowser = browser()
            assertEquals(HttpStatusCode.OK, phoneBrowser.login(phone).status)
            assertEquals(HttpStatusCode.OK, phoneBrowser.get("/api/overview").status)
            val pixel = store.all().single { it.name == "Pixel" }
            val deleted = browser.delete("/api/passkeys/${pixel.id.take(12)}") { header("X-Chiro-CSRF", csrf) }
            assertEquals(HttpStatusCode.OK, deleted.status, deleted.bodyAsText())
            assertEquals(HttpStatusCode.Unauthorized, phoneBrowser.get("/api/overview").status)
            // The last one stays: without any, only the shell lets the owner in again.
            val last = store.all().single()
            val refused = browser.delete("/api/passkeys/${last.id.take(12)}") { header("X-Chiro-CSRF", csrf) }
            assertEquals(HttpStatusCode.Conflict, refused.status)
            assertEquals(1, store.all().size)
        }

    @Test
    fun `passkeys need https or localhost, the RP ID is the host, instances on one host keep their cookies apart`() {
        val dev = RelyingParty.of("https://tower.example.ts.net:8443", null)
        assertIs<RelyingParty.Ready>(dev)
        assertEquals("tower.example.ts.net", dev.id)
        assertEquals("https://tower.example.ts.net:8443", dev.origin)
        assertEquals("__Host-chiro_session_8443", dev.cookie)
        assertTrue(dev.secure)
        val prod = RelyingParty.of("https://tower.example.ts.net:9443/", null) as RelyingParty.Ready
        assertEquals(dev.id, prod.id)
        assertFalse(dev.cookie == prod.cookie)
        assertEquals(
            "https://chiro.example",
            (RelyingParty.of("https://chiro.example", null) as RelyingParty.Ready).origin,
        )
        assertIs<RelyingParty.Ready>(RelyingParty.of("http://localhost:8085", null))
        val lan = RelyingParty.of("http://192.168.1.5:8090", null)
        assertIs<RelyingParty.Refused>(lan)
        assertContains(lan.message, "https")
        assertIs<RelyingParty.Refused>(RelyingParty.of("http://tower:8090", null))
        val ip = RelyingParty.of("https://192.168.1.5:8443", null)
        assertIs<RelyingParty.Refused>(ip)
        assertContains(ip.message, "a name")
        // No address at all: the cause, in words a stranger can act on; no one's deployment in it.
        val none = RelyingParty.of(null, null)
        assertIs<RelyingParty.Refused>(none)
        assertEquals("CHIRO_PUBLIC_URL is not set, and this is not localhost", none.message)
        assertFalse("tailscale" in none.message.lowercase() || "deploy guide" in none.message)
    }
}
