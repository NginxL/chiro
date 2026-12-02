package chiro.server

import chiro.core.knownsecrets.KnownSecretsSource
import chiro.core.service.VaultService
import chiro.core.vault.Location
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat
import kotlin.io.path.createTempDirectory
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Import from the browser and the client CLI: sessions, uploads by hash, the key. */
class ImportApiTest {
    private val sample = Path.of(System.getProperty("chiro.sampleVault") ?: "../sample-vault")
    private val root = createTempDirectory("chiro-import-api")
    private val vault: Path = root.resolve("vault").also { sample.toFile().copyRecursively(it.toFile()) }
    private val staging = root.resolve("imports")
    private val service = VaultService(vault).also { it.sync() }

    @AfterTest
    fun cleanUp() {
        root.toFile().deleteRecursively()
    }

    private fun ApplicationTestBuilder.start() {
        application {
            chiroModule(
                service,
                ocrTools = null,
                piiDetector = null,
                secrets = KnownSecretsSource.NONE,
                importsRoot = staging,
            )
        }
    }

    private val idFolder: String =
        service.snapshot!!
            .documents
            .first { it.location.zone == Location.Zone.VAULT && it.location.id != null }
            .location.folder

    private fun sha(bytes: ByteArray) = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))

    @Test
    fun `a folder uploads in resumable pieces by hash, previews in seconds and imports as plans for review`() =
        testApplication {
            start()
            val browser = signedIn(vault)
            val letter = "Ein Brief über die Zählerablesung, Kundennummer 4711, vom 5. Januar 2026.".toByteArray()
            val note = "Eine lose Notiz ohne Ordnernummer.".toByteArray()
            // A source folder that names the vault's ID folder, one without a number, a copy, a hidden file.
            val idName = idFolder.substringAfterLast('/')
            val files =
                listOf(
                    Triple("$idName/2026-01-05 Stadtwerke - Zählerablesung.txt", letter, sha(letter)),
                    Triple("Kram/notiz.txt", note, sha(note)),
                    Triple("Kram/notiz kopie.txt", note, sha(note)),
                    Triple(".DS_Store", "x".toByteArray(), sha("x".toByteArray())),
                )
            val session = browser.postJson("/api/imports", """{"name":"Test"}""").obj
            val id = session.str("id")!!
            val manifest =
                files.joinToString(",", """{"files":[""", "]}") { (path, bytes, hash) ->
                    """{"path":${Json.encodeToString(
                        kotlinx.serialization.json.JsonPrimitive(path),
                    )},"size":${bytes.size},"sha256":"$hash"}"""
                }
            val status = OwnerBrowser.parsed(browser.put("/api/imports/$id/manifest", manifest)).obj
            assertEquals("3", status["files"]!!.jsonPrimitive.content)
            assertEquals("hidden", status["ignored"]!!.obj[".DS_Store"]!!.jsonPrimitive.content)
            // The copy's bytes are needed once.
            assertEquals(2, status["missing"]!!.jsonArray.size)

            // Upload the letter in two pieces; a piece at the wrong offset is refused with where it stands.
            val (_, letterBytes, letterSha) = files[0]

            suspend fun put(
                hash: String,
                offset: Int,
                bytes: ByteArray,
            ) = browser.client.put("/api/imports/$id/blobs/$hash?offset=$offset") {
                header("X-Chiro-CSRF", browser.csrf)
                contentType(ContentType.Application.OctetStream)
                setBody(bytes)
            }
            assertEquals(HttpStatusCode.OK, put(letterSha, 0, letterBytes.copyOfRange(0, 20)).status)
            assertEquals(HttpStatusCode.Conflict, put(letterSha, 0, letterBytes.copyOfRange(0, 20)).status)
            assertEquals(HttpStatusCode.OK, put(letterSha, 20, letterBytes.copyOfRange(20, letterBytes.size)).status)
            // Bytes that do not hash to their name are thrown away.
            val noteSha = files[1].third
            assertEquals(
                HttpStatusCode.UnprocessableEntity,
                put(noteSha, 0, ByteArray(note.size) { 'y'.code.toByte() }).status,
            )
            assertEquals(HttpStatusCode.Conflict, browser.post("/api/imports/$id/preview").status)
            assertEquals(HttpStatusCode.OK, put(noteSha, 0, note).status)

            val preview = browser.postJson("/api/imports/$id/preview").obj
            assertEquals("3", preview["files"]!!.jsonPrimitive.content)
            val targets = preview["targets"]!!.jsonArray.map { it.str("folder") }
            assertTrue(idFolder in targets, "$targets")
            // A mapping error shows before anything is written.
            val bad = browser.post("/api/imports/$id/start", """{"folders":{"Nirgendwo":{"tier":"sealed"}}}""")
            assertEquals(HttpStatusCode.BadRequest, bad.status)

            browser.postJson("/api/imports/$id/start", """{"ocr":false,"cloud":false}""")
            var state = ""
            repeat(100) {
                state = browser.json("/api/imports/$id").str("state")!!
                if (state == "proposed" || state == "failed") return@repeat
                Thread.sleep(100)
            }
            val done = browser.json("/api/imports/$id").obj
            assertEquals("proposed", state, done.toString())
            val plans = done["plans"]!!.jsonArray.map { it.jsonPrimitive.content }
            assertTrue(plans.isNotEmpty())
            // The source stays staged while the plans wait: apply reads it again.
            assertTrue(staging.resolve(id).exists())
            plans.forEach { browser.postJson("/api/plans/$it/apply") }
            service.sync()
            val imported =
                service.snapshot!!.documents.filter {
                    it.meta.raw["source"] == "import" &&
                        it.path.endsWith(".txt")
                }
            assertTrue(imported.any { it.location.folder == idFolder }, imported.map { it.path }.toString())
            assertTrue(imported.any { it.location.zone == Location.Zone.INBOX })
            // Once no plan waits, the staging folder goes.
            browser.json("/api/imports")
            assertTrue(!staging.resolve(id).exists())
        }

    @Test
    fun `the CLI's key comes from a code the owner types, and opens imports only`() =
        testApplication {
            start()
            val cli = createClient { }

            suspend fun postOpen(
                path: String,
                body: String,
            ) = cli.post(path) {
                contentType(ContentType.Application.Json)
                setBody(body)
            }
            val connect =
                Json
                    .parseToJsonElement(
                        postOpen("/api/cli/connect", """{"name":"chiro import on laptop"}""").bodyAsText(),
                    ).obj
            val code = connect.str("code")!!
            val poll = connect.str("poll")!!
            assertEquals(HttpStatusCode.Accepted, postOpen("/api/cli/token", """{"poll":"$poll"}""").status)
            // Only a signed-in owner allows it, and only with the code.
            assertEquals(HttpStatusCode.Unauthorized, postOpen("/api/cli/allow", """{"code":"$code"}""").status)
            val browser = signedIn(vault)
            assertEquals(HttpStatusCode.NotFound, browser.post("/api/cli/allow", """{"code":"AAAA-BBBB"}""").status)
            val pending = browser.json("/api/cli/pending").jsonArray
            assertEquals("chiro import on laptop", pending.single().str("name"))
            assertContains(
                browser.postJson("/api/cli/allow", """{"code":"${code.lowercase()}"}""").str("message")!!,
                "Allowed",
            )

            val got = postOpen("/api/cli/token", """{"poll":"$poll"}""")
            assertEquals(HttpStatusCode.OK, got.status)
            val key = Json.parseToJsonElement(got.bodyAsText()).str("key")!!
            assertTrue(key.startsWith("chiro_imp_"))
            // Once only.
            assertEquals(HttpStatusCode.Gone, postOpen("/api/cli/token", """{"poll":"$poll"}""").status)
            // Only its hash is kept.
            assertTrue(
                vault
                    .resolve(".chiro/cli-keys")
                    .toFile()
                    .listFiles()!!
                    .none { key in it.readText() },
            )

            val bearer: io.ktor.client.request.HttpRequestBuilder.() -> Unit = {
                header(
                    HttpHeaders.Authorization,
                    "Bearer $key",
                )
            }
            assertEquals(HttpStatusCode.OK, cli.get("/api/imports", bearer).status)
            val made =
                cli.post("/api/imports") {
                    bearer()
                    contentType(ContentType.Application.Json)
                    setBody("""{"name":"laptop"}""")
                }
            assertEquals(HttpStatusCode.OK, made.status)
            // The server's own import folder is the owner's to read, not a key's.
            val serverFolder =
                cli.post("/api/imports") {
                    bearer()
                    contentType(ContentType.Application.Json)
                    setBody("""{"source":"server"}""")
                }
            assertEquals(HttpStatusCode.Forbidden, serverFolder.status)
            // It sees its own sessions only, not the browser's.
            browser.postJson("/api/imports", """{"name":"from the browser"}""")
            val seen = Json.parseToJsonElement(cli.get("/api/imports", bearer).bodyAsText()).jsonArray
            assertEquals(listOf("laptop"), seen.map { it.str("name") })
            // Nothing else of the owner API.
            for (path in listOf(
                "/api/overview",
                "/api/search?q=Rechnung",
                "/api/plans",
                "/api/passkeys",
                "/api/secrets",
            )) {
                assertEquals(HttpStatusCode.Unauthorized, cli.get(path, bearer).status, path)
            }
            // An MCP client's token opens no import.
            assertEquals(
                HttpStatusCode.Unauthorized,
                cli.get("/api/imports") { header(HttpHeaders.Authorization, "Bearer sample-token-local-agent") }.status,
            )
            // Revoked from the web app, it opens nothing.
            val keyId =
                browser
                    .json("/api/cli/keys")
                    .jsonArray
                    .single()
                    .str("id")!!
            assertEquals(HttpStatusCode.OK, browser.delete("/api/cli/keys/$keyId").status)
            assertEquals(HttpStatusCode.Unauthorized, cli.get("/api/imports", bearer).status)
        }
}
