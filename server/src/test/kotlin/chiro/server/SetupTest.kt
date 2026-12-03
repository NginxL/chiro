package chiro.server

import chiro.core.init.NotAVault
import chiro.core.init.StarterScheme
import chiro.core.init.VaultInitializer
import chiro.core.knownsecrets.KnownSecretsSource
import chiro.core.owner.Passkeys
import chiro.core.service.VaultService
import io.ktor.client.HttpClient
import io.ktor.client.plugins.cookies.HttpCookies
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createTempDirectory
import kotlin.io.path.exists
import kotlin.io.path.isRegularFile
import kotlin.io.path.readBytes
import kotlin.io.path.readText
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** First setup in the browser: a code from the log, the first passkey, the vault. */
class SetupTest {
    private val root = createTempDirectory("chiro-setup")

    @AfterTest
    fun cleanUp() {
        root.toFile().deleteRecursively()
    }

    /** A new instance: CHIRO_VAULT names a folder that does not exist yet. */
    private val fresh: Path = root.resolve("vault")

    /** What the server logged at start. */
    private val logged = mutableListOf<String>()

    /** What the server logged at start about a folder that is no vault. */
    private val refused = mutableListOf<String>()

    private suspend fun ApplicationTestBuilder.start(
        vault: Path,
        sync: Boolean = true,
    ): VaultService {
        val service = VaultService(vault).also { if (sync) it.sync() }
        application {
            chiroModule(
                service,
                ocrTools = null,
                piiDetector = null,
                secrets = KnownSecretsSource.NONE,
                importsRoot = root.resolve("imports"),
                onSetupLink = { logged += it },
                onNotAVault = { refused += it },
            )
        }
        // The module runs, and logs, before the first request.
        startApplication()
        return service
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

    private suspend fun HttpClient.setup(): JsonObject = session()["setup"]!!.jsonObject

    private suspend fun HttpClient.check(code: String): HttpResponse =
        postJson("/api/setup/check", buildJsonObject { put("code", code) })

    /** The code from the logged link. */
    private fun code(): String {
        val block = logged.single()
        assertContains(block, "/setup#code=")
        // Without CHIRO_PUBLIC_URL there is no whole link: the block says how to get one.
        assertContains(block, "set CHIRO_PUBLIC_URL")
        return block.substringAfter("#code=").takeWhile { it.isLetterOrDigit() || it == '-' }
    }

    /** The two steps a browser runs to make a passkey with a code; the last step's answer. */
    private suspend fun HttpClient.enroll(
        authenticator: SoftAuthenticator,
        code: String,
        name: String? = null,
    ): HttpResponse {
        val options = postJson("/api/passkeys/enroll/options", buildJsonObject { put("code", code) })
        if (options.status != HttpStatusCode.OK) return options
        val o = options.json()
        val credential = authenticator.create(o["publicKey"]!!.jsonObject)
        return postJson(
            "/api/passkeys/enroll",
            buildJsonObject {
                put("ceremony", o["ceremony"]!!.jsonPrimitive.content)
                put("code", code)
                put("credential", credential)
                name?.let { put("name", it) }
            },
        )
    }

    @Test
    fun `a new instance logs a code that makes the first passkey once, and then the owner makes the vault`() =
        testApplication {
            start(fresh)
            val code = code()
            assertEquals(32, code.length) // 26 base32 characters in groups of four
            val browser = browser()
            assertEquals("true", browser.setup()["open"]!!.jsonPrimitive.content)
            assertEquals("blank", browser.setup()["vault"]!!.jsonPrimitive.content)

            // A wrong code opens nothing; the right one, checked twice, is not spent by it.
            assertEquals(HttpStatusCode.Gone, browser.check("AAAA-BBBB").status)
            assertEquals(HttpStatusCode.OK, browser.check(code).status)
            assertEquals(HttpStatusCode.OK, browser.check(code.lowercase().replace("-", "")).status)
            // Nothing else of the owner API opens with it.
            assertEquals(HttpStatusCode.Unauthorized, browser.get("/api/setup").status)

            val enrolled = browser.enroll(SoftAuthenticator("http://localhost"), code, name = "Laptop")
            assertEquals(HttpStatusCode.OK, enrolled.status, enrolled.bodyAsText())
            assertEquals(
                "Laptop",
                Passkeys
                    .of(fresh)
                    .all()
                    .single()
                    .name,
            )
            val session = browser.session()
            assertEquals("true", session["signedIn"]!!.jsonPrimitive.content)

            // Setup is closed for good: the code opens nothing any more, for anyone.
            assertEquals("false", browser.setup()["open"]!!.jsonPrimitive.content)
            assertEquals(HttpStatusCode.Gone, browser().check(code).status)
            assertEquals(HttpStatusCode.Gone, browser().enroll(SoftAuthenticator("http://localhost"), code).status)
            assertEquals(1, Passkeys.of(fresh).all().size)

            // The owner's session makes the vault, with the CSRF token as every change.
            val csrf = session["csrf"]!!.jsonPrimitive.content
            val view = browser.get("/api/setup").json()
            assertEquals("blank", view["vault"]!!.jsonPrimitive.content)
            assertEquals(
                listOf("de", "en"),
                view["structures"]!!.jsonArray.map {
                    it.jsonObject["language"]!!.jsonPrimitive.content
                },
            )
            val create =
                buildJsonObject {
                    put("structure", "starter")
                    put("language", "en")
                }
            assertEquals(HttpStatusCode.Forbidden, browser.postJson("/api/setup/vault", create).status)
            val made = browser.postJson("/api/setup/vault", create, csrf)
            assertEquals(HttpStatusCode.OK, made.status, made.bodyAsText())
            assertTrue(VaultInitializer.isVault(fresh))
            assertTrue(fresh.resolve("40-49 Health/40-49 Health.md").exists())
            assertEquals("ready", browser.setup()["vault"]!!.jsonPrimitive.content)
            // The app works on it at once, and the passkey and session survived.
            assertEquals(HttpStatusCode.OK, browser.get("/api/overview").status)
            // A second vault is refused.
            assertEquals(HttpStatusCode.Conflict, browser.postJson("/api/setup/vault", create, csrf).status)
        }

    @Test
    fun `only the System area, when the owner wants to make the areas themselves`() =
        testApplication {
            start(fresh)
            val browser = browser()
            assertEquals(HttpStatusCode.OK, browser.enroll(SoftAuthenticator("http://localhost"), code()).status)
            assertEquals(
                "Passkey",
                Passkeys
                    .of(fresh)
                    .all()
                    .single()
                    .name,
            )
            val csrf = browser.session()["csrf"]!!.jsonPrimitive.content
            val made =
                browser.postJson(
                    "/api/setup/vault",
                    buildJsonObject {
                        put("structure", "system")
                        put("language", "de")
                    },
                    csrf,
                )
            assertEquals(HttpStatusCode.OK, made.status, made.bodyAsText())
            assertEquals(listOf("00-09 System"), fresh.toFile().list()!!.filter { !it.startsWith(".") })
            assertEquals(HttpStatusCode.OK, browser.get("/api/overview").status)
        }

    @Test
    fun `the answers to the starter questions choose the folders the preview shows and the vault gets`() =
        testApplication {
            start(fresh)
            val browser = browser()
            assertEquals(HttpStatusCode.OK, browser.enroll(SoftAuthenticator("http://localhost"), code()).status)
            val csrf = browser.session()["csrf"]!!.jsonPrimitive.content
            val questions =
                browser
                    .get("/api/setup")
                    .json()["questions"]!!
                    .jsonArray
                    .map { it.jsonObject }
            assertEquals(listOf("use", "form", "staff", "country"), questions.map { it["id"]!!.jsonPrimitive.content })
            assertEquals(
                listOf("private", "employee"),
                questions.first()["default"]!!.jsonArray.map { it.jsonPrimitive.content },
            )

            val business =
                buildJsonObject {
                    put("use", JsonArray(listOf("private", "business").map { JsonPrimitive(it) }))
                    put("form", "vat")
                    put("staff", true)
                    put("country", "at")
                }
            val shown =
                browser.get(
                    "/api/setup/preview?language=en&use=private,business&form=vat&staff=true&country=at",
                )
            assertEquals(HttpStatusCode.OK, shown.status, shown.bodyAsText())
            val view = shown.json()
            val areas = view["areas"]!!.jsonArray.map { it.jsonObject["folder"]!!.jsonPrimitive.content }
            assertTrue("30-39 Business" in areas, "$areas")
            assertFalse("20-29 Work" in areas, "$areas")
            val categories =
                view["areas"]!!.jsonArray.flatMap { a ->
                    a.jsonObject["categories"]!!.jsonArray.map { it.jsonObject }
                }
            assertEquals(
                "sealed",
                categories
                    .single {
                        it["folder"]!!.jsonPrimitive.content == "39 Staff"
                    }["tier"]!!
                    .jsonPrimitive.content,
            )
            assertTrue(categories.any { it["folder"]!!.jsonPrimitive.content == "54 ORF fee" })
            assertEquals(
                listOf("10", "null", "8"),
                view["rules"]!!.jsonArray.map { it.jsonObject["holdYears"]?.jsonPrimitive?.content ?: "null" },
            )
            // The preview changes nothing: the folder is still empty.
            assertEquals(
                "blank",
                browser
                    .get("/api/setup")
                    .json()["vault"]!!
                    .jsonPrimitive.content,
            )

            // A wrong answer is refused with the reason, and leaves the folder empty.
            val refused = browser.get("/api/setup/preview?language=de&country=fr")
            assertEquals(HttpStatusCode.BadRequest, refused.status)
            assertContains(refused.bodyAsText(), "fr")
            assertEquals(HttpStatusCode.BadRequest, browser.get("/api/setup/preview?language=de&pets=true").status)
            val wrong = buildJsonObject { put("country", "fr") }
            val create =
                buildJsonObject {
                    put("structure", "starter")
                    put("language", "de")
                    put("answers", wrong)
                }
            assertEquals(HttpStatusCode.BadRequest, browser.postJson("/api/setup/vault", create, csrf).status)
            assertFalse(VaultInitializer.isVault(fresh))

            val made =
                browser.postJson(
                    "/api/setup/vault",
                    buildJsonObject {
                        put("structure", "starter")
                        put("language", "de")
                        put("answers", business)
                    },
                    csrf,
                )
            assertEquals(HttpStatusCode.OK, made.status, made.bodyAsText())
            assertTrue(fresh.resolve("30-39 Geschäft/39 Personal/39 Personal.md").exists())
            assertTrue(fresh.resolve("50-59 Zuhause/54 ORF-Beitrag").exists())
            assertFalse(fresh.resolve("20-29 Arbeit").exists())
            val policies = fresh.resolve("00-09 System/01 Chiro/policies.yaml").readText()
            assertContains(policies, "Geschäftsunterlagen, 7 Jahre ab Jahresende")
            assertContains(policies, "hold_years: 8")
        }

    @Test
    fun `two browsers with the code at once make one passkey`() =
        testApplication {
            start(fresh)
            val code = code()
            val first = browser()
            val second = browser()
            val a = SoftAuthenticator("http://localhost")
            val b = SoftAuthenticator("http://localhost")
            val optionsA = first.postJson("/api/passkeys/enroll/options", buildJsonObject { put("code", code) }).json()
            val optionsB = second.postJson("/api/passkeys/enroll/options", buildJsonObject { put("code", code) }).json()

            suspend fun HttpClient.finish(
                o: JsonObject,
                authenticator: SoftAuthenticator,
            ) = postJson(
                "/api/passkeys/enroll",
                buildJsonObject {
                    put("ceremony", o["ceremony"]!!.jsonPrimitive.content)
                    put("code", code)
                    put("credential", authenticator.create(o["publicKey"]!!.jsonObject))
                },
            )
            assertEquals(HttpStatusCode.OK, first.finish(optionsA, a).status)
            assertEquals(HttpStatusCode.Gone, second.finish(optionsB, b).status)
            assertEquals(1, Passkeys.of(fresh).all().size)
            assertEquals("false", second.session()["signedIn"]!!.jsonPrimitive.content)
        }

    @Test
    fun `ten wrong codes in a minute stop that address for a minute, the right code too`() =
        testApplication {
            start(fresh)
            val code = code()
            val browser = browser()
            repeat(10) { assertEquals(HttpStatusCode.Gone, browser.check("WRONG-$it").status) }
            assertEquals(HttpStatusCode.TooManyRequests, browser.check("WRONG-X").status)
            assertEquals(HttpStatusCode.TooManyRequests, browser.check(code).status)
            assertEquals(
                HttpStatusCode.TooManyRequests,
                browser.postJson("/api/passkeys/enroll/options", buildJsonObject { put("code", code) }).status,
            )
        }

    @Test
    fun `a vault made in the shell meanwhile closes setup`() =
        testApplication {
            val service = start(fresh)
            val code = code()
            val browser = browser()
            assertEquals(HttpStatusCode.OK, browser.check(code).status)
            VaultInitializer(StarterScheme.bundled("de")).init(fresh)
            service.sync()
            assertEquals("false", browser.setup()["open"]!!.jsonPrimitive.content)
            assertEquals("ready", browser.setup()["vault"]!!.jsonPrimitive.content)
            assertEquals(HttpStatusCode.Gone, browser.check(code).status)
            assertEquals(HttpStatusCode.Gone, browser.enroll(SoftAuthenticator("http://localhost"), code).status)
        }

    @Test
    fun `an existing vault logs no code, keeps setup closed and is not changed by it`() =
        testApplication {
            val sample = Path.of(System.getProperty("chiro.sampleVault") ?: "../sample-vault")
            val vault = root.resolve("sample").also { sample.toFile().copyRecursively(it.toFile()) }
            val before = files(vault)
            start(vault)
            assertTrue(logged.isEmpty(), logged.toString())
            val browser = browser()
            assertEquals("false", browser.setup()["open"]!!.jsonPrimitive.content)
            assertEquals("ready", browser.setup()["vault"]!!.jsonPrimitive.content)
            assertEquals(HttpStatusCode.Gone, browser.check("AAAA-BBBB-CCCC-DDDD-EEEE-FFFF-GG").status)
            assertEquals(HttpStatusCode.Unauthorized, browser.get("/api/setup").status)

            // Even the owner cannot make a vault over it.
            val owner = signedIn(vault)
            val refused =
                owner.post("/api/setup/vault", """{"structure":"starter","language":"de"}""")
            assertEquals(HttpStatusCode.Conflict, refused.status)
            assertEquals(before, files(vault))
        }

    @Test
    fun `a folder of someone's files gets no setup, no vault and nothing written, and the log says why`() =
        testApplication {
            val id = Files.createDirectories(fresh.resolve("10-19 Finance/11 Bank/11.01 Test Bank"))
            Files.writeString(id.resolve("statement.pdf"), "%PDF-1.4 not really a PDF")
            Files.writeString(fresh.resolve("letter.txt"), "Dear Sir or Madam")
            val before = tree(fresh)
            start(fresh, sync = false)
            // What a watcher would have written by now, it has not: there is none.
            Thread.sleep(300)

            assertTrue(logged.isEmpty(), logged.toString())
            val line = refused.single()
            assertContains(line, "Vault folder: $fresh holds files but is no chiro vault")
            assertContains(line, "(no 00-09 …/01 …/policies.yaml; it holds 10-19 Finance, letter.txt)")
            assertContains(line, "writes nothing into it")
            assertContains(line, "chiro import")

            val browser = browser()
            val session = browser.session()
            assertEquals("false", session["signedIn"]!!.jsonPrimitive.content)
            assertEquals("foreign", session["setup"]!!.jsonObject["vault"]!!.jsonPrimitive.content)
            // Anyone may ask for the session: it names no file.
            assertFalse("letter.txt" in session.toString())
            assertEquals(
                "false",
                browser
                    .get("/api/status")
                    .json()["vault"]!!
                    .jsonPrimitive.content,
            )
            assertEquals(HttpStatusCode.OK, browser.get("/health").status)
            // No owner API and no MCP gateway: nothing there asks for a sign-in, as they would.
            assertNotEquals(HttpStatusCode.Unauthorized, browser.get("/api/setup").status)
            assertNotEquals(HttpStatusCode.Unauthorized, browser.post("/mcp").status)
            // They say why instead: a folder of someone's files, which chiro leaves alone.
            val api = browser.get("/api/plans")
            assertEquals(HttpStatusCode.ServiceUnavailable, api.status)
            assertContains(api.bodyAsText(), "holds files but no chiro vault")
            assertEquals(before, tree(fresh))
            assertFalse(fresh.resolve(".chiro").exists())
        }

    @Test
    fun `a new disk that holds only lost+found and the system's files gets the setup link`() =
        testApplication {
            Files.createDirectories(fresh.resolve("lost+found"))
            Files.writeString(fresh.resolve(".DS_Store"), "x")
            start(fresh)
            assertTrue(refused.isEmpty(), refused.toString())
            code()
            assertEquals("blank", browser().setup()["vault"]!!.jsonPrimitive.content)
        }

    @Test
    fun `files that come into the empty folder before the setup makes a vault are left alone`() =
        testApplication {
            val service = start(fresh)
            Files.writeString(fresh.resolve("letter.txt"), "Dear Sir or Madam")
            val before = tree(fresh)
            assertFailsWith<NotAVault> { service.sync() }
            assertEquals("foreign", browser().setup()["vault"]!!.jsonPrimitive.content)
            assertEquals(before, tree(fresh))
        }

    @Test
    fun `without a vault folder the session says so`() =
        testApplication {
            application { chiroModule(null, ocrTools = null, piiDetector = null, secrets = KnownSecretsSource.NONE) }
            val session = browser().session()
            assertEquals("false", session["signedIn"]!!.jsonPrimitive.content)
            assertEquals("none", session["setup"]!!.jsonObject["vault"]!!.jsonPrimitive.content)
            assertNull(session["passkeys"]?.takeIf { it !is kotlinx.serialization.json.JsonNull })
        }

    /** Every file and folder below [folder], `.chiro/` too, with its bytes and modification time. */
    private fun tree(folder: Path): Map<String, String> =
        Files.walk(folder).use { paths ->
            paths
                .filter { it != folder }
                .toList()
                .associate { p ->
                    folder.relativize(p).toString() to
                        if (Files.isDirectory(
                                p,
                            )
                        ) {
                            "folder"
                        } else {
                            "${p.readBytes().contentHashCode()} ${Files.getLastModifiedTime(p)}"
                        }
                }
        }

    /** Every file of [vault] outside `.chiro/` with its bytes' hash: what must not change. */
    private fun files(vault: Path): Map<String, Int> =
        Files
            .walk(vault)
            .use { paths ->
                paths
                    .filter { it.isRegularFile() && !vault.relativize(it).startsWith(".chiro") }
                    .toList()
                    .associate { vault.relativize(it).toString() to it.readBytes().contentHashCode() }
            }.also { assertNotNull(it) }
            .also { assertFalse(it.isEmpty()) }
}
