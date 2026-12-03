package chiro.server

import chiro.core.clients.ClientRegistry
import chiro.core.gateway.ClientInbox
import chiro.core.gateway.Gateway
import chiro.core.knownsecrets.KnownSecretsSource
import chiro.core.service.VaultService
import chiro.core.vault.Location
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.put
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
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.net.URI
import java.nio.file.Path
import kotlin.io.path.createTempDirectory
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** `add_to_inbox` end to end: the owner's switch, the MCP tool, the upload link, and what the owner sees. */
class InboxUploadTest {
    private val sample = Path.of(System.getProperty("chiro.sampleVault") ?: "../sample-vault")
    private val vault: Path =
        createTempDirectory("chiro-upload").resolve("vault").also { sample.toFile().copyRecursively(it.toFile()) }
    private val service = VaultService(vault).also { it.sync() }
    private val agent = ClientRegistry.of(service.snapshot!!).clients.single { it.name.startsWith("Lokaler Agent") }

    @AfterTest
    fun cleanUp() {
        vault.parent.toFile().deleteRecursively()
    }

    private fun ApplicationTestBuilder.start() {
        application { chiroModule(service, ocrTools = null, piiDetector = null, secrets = KnownSecretsSource.NONE) }
    }

    private suspend fun ApplicationTestBuilder.mcp(
        method: String,
        params: String = "",
        name: String? = null,
    ): JsonObject {
        val response =
            client.post("/mcp") {
                header(HttpHeaders.Authorization, "Bearer $AGENT")
                contentType(ContentType.Application.Json)
                header("Mcp-Method", method)
                header("MCP-Protocol-Version", VERSION)
                name?.let { header("Mcp-Name", it) }
                val comma = if (params.isEmpty()) "" else ","
                setBody(
                    """{"jsonrpc":"2.0","id":1,"method":"$method","params":{$params$comma"_meta":""" +
                        """{"io.modelcontextprotocol/protocolVersion":"$VERSION",""" +
                        """"io.modelcontextprotocol/clientCapabilities":{},""" +
                        """"io.modelcontextprotocol/clientInfo":{"name":"test","version":"0"}}}}""",
                )
            }
        val body = response.bodyAsText()
        assertEquals(HttpStatusCode.OK, response.status, body)
        return Json.parseToJsonElement(body).jsonObject["result"]!!.jsonObject
    }

    private suspend fun ApplicationTestBuilder.tools(): List<String> =
        mcp("tools/list")["tools"]!!.jsonArray.map { it.jsonObject["name"]!!.jsonPrimitive.content }

    private suspend fun ApplicationTestBuilder.add(arguments: String): JsonObject =
        mcp("tools/call", """"name":"add_to_inbox","arguments":$arguments""", name = "add_to_inbox")

    private fun JsonObject.text() =
        this["content"]!!
            .jsonArray[0]
            .jsonObject["text"]!!
            .jsonPrimitive.content

    private fun JsonObject.isError() = this["isError"]?.jsonPrimitive?.boolean == true

    private suspend fun ApplicationTestBuilder.upload(
        path: String,
        bytes: ByteArray,
        origin: String? = null,
    ): HttpResponse =
        client.put(path) {
            origin?.let { header(HttpHeaders.Origin, it) }
            setBody(bytes)
        }

    @Test
    fun `the owner turns the switch on, and a client sends a file through its one-time link`() =
        testApplication {
            start()
            val browser = signedIn(vault)
            // The sample vault's agent has it on; turned off, it is not offered, and refused when called all the same.
            browser.postJson("/api/clients/${agent.id}/inbox", """{"on":false}""")
            assertFalse("add_to_inbox" in tools())
            val refused = add("""{"title":"Notiz","text":"Ein Satz."}""")
            assertTrue(refused.isError())
            assertContains(refused.text(), "may not add documents to the inbox")

            val entry =
                browser
                    .json("/api/clients")
                    .obj["clients"]!!
                    .jsonArray
                    .single { it.str("id") == agent.id }
            assertEquals("false", entry.str("addToInbox"))
            browser.postJson("/api/clients/${agent.id}/inbox", """{"on":true}""")
            assertTrue("add_to_inbox" in tools())

            // The file form: a link and the command, to the address the request came to.
            val link =
                Json
                    .parseToJsonElement(
                        add("""{"name":"Kündigung Fitnessstudio.txt","size":64}""").text(),
                    ).jsonObject
            val url = link["upload_url"]!!.jsonPrimitive.content
            assertTrue(url.startsWith("http://localhost/upload/"), url)
            assertEquals("PUT", link["method"]!!.jsonPrimitive.content)
            val path = URI(url).path

            // Never from a browser, and an unknown link is no link.
            assertEquals(
                HttpStatusCode.Forbidden,
                upload(path, "x".toByteArray(), origin = "https://evil.example").status,
            )
            assertEquals(
                HttpStatusCode.NotFound,
                upload("/upload/AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA", "x".toByteArray()).status,
            )
            // A GET is not the web app's page either, and uses nothing up.
            assertEquals(HttpStatusCode.MethodNotAllowed, client.get(path).status)

            val letter = "Hiermit kündige ich meinen Vertrag Nr. 4711 zum nächstmöglichen Termin.".toByteArray()
            val sent = upload(path, letter)
            assertEquals(HttpStatusCode.OK, sent.status, sent.bodyAsText())
            assertContains(sent.bodyAsText(), "In the inbox as Kündigung Fitnessstudio.txt")
            // Once only.
            val again = upload(path, "noch einmal".toByteArray())
            assertEquals(HttpStatusCode.Gone, again.status)
            assertContains(again.bodyAsText(), "used already")

            service.sync()
            val doc =
                service.snapshot!!.documents.single {
                    it.location.zone == Location.Zone.INBOX &&
                        it.meta.source == agent.by &&
                        it.fileName.endsWith(".txt")
                }
            assertEquals("inbox", doc.meta.status)

            // The inbox says who added it; the client's activity has the link, the upload and the second try.
            val listed =
                browser.json("/api/inbox").obj["documents"]!!.jsonArray.single {
                    it.obj["doc"]!!.str("id") ==
                        doc.meta.id
                }
            assertEquals(agent.by, listed.str("source"))
            assertEquals(agent.name, listed.str("addedBy"))
            val activity = browser.json("/api/clients/${agent.id}/activity").jsonArray.map { it.obj }
            assertTrue(activity.any { it.str("tool") == Gateway.ADD_TO_INBOX && it.str("decision") == Gateway.LINK })
            assertTrue(
                activity.any {
                    it.str("tool") == ClientInbox.UPLOAD &&
                        it.str("decision") == Gateway.ADDED &&
                        it.str("doc") == doc.meta.id
                },
            )
            assertTrue(activity.any { it.str("tool") == ClientInbox.UPLOAD && it.str("error") == "link used" })
            assertTrue(activity.any { it.str("tool") == Gateway.ADD_TO_INBOX && it.str("error") == "inbox off" })

            // A type chiro does not take gets no link; the same bytes again are refused at the link.
            val exe = add("""{"name":"setup.exe"}""")
            assertTrue(exe.isError())
            assertContains(exe.text(), "not .exe files")
            val second = Json.parseToJsonElement(add("""{"name":"Kopie.txt"}""").text()).jsonObject
            val copy = upload(URI(second["upload_url"]!!.jsonPrimitive.content).path, letter)
            assertEquals(HttpStatusCode.Conflict, copy.status)

            // Turned off: its open links stop working.
            val third = Json.parseToJsonElement(add("""{"name":"Später.txt"}""").text()).jsonObject
            browser.postJson("/api/clients/${agent.id}/inbox", """{"on":false}""")
            val late = upload(URI(third["upload_url"]!!.jsonPrimitive.content).path, "später".toByteArray())
            assertEquals(HttpStatusCode.Forbidden, late.status)
            assertFalse("add_to_inbox" in tools())
        }

    @Test
    fun `a text through MCP lands in the inbox, filterable by who added it`() =
        testApplication {
            start()
            val browser = signedIn(vault)
            browser.postJson("/api/clients/${agent.id}/inbox", """{"on":true}""")
            val text = "Kurz notiert: der Handwerker kommt am Dienstag zwischen 8 und 12 Uhr."
            val added = add("""{"title":"Termin Handwerker","text":"$text"}""")
            assertFalse(added.isError(), added.text())
            val id =
                Json
                    .parseToJsonElement(added.text())
                    .jsonObject["id"]!!
                    .jsonPrimitive.content
            service.sync()
            val doc = service.snapshot!!.document(id)!!
            assertEquals(Location.Zone.INBOX, doc.location.zone)
            assertEquals(agent.by, doc.meta.source)
            val listed =
                browser.json("/api/inbox").obj["documents"]!!.jsonArray.single {
                    it.obj["doc"]!!.str("id") ==
                        id
                }
            assertEquals(agent.name, listed.str("addedBy"))
            // The owner's own uploads carry no client.
            val own =
                browser.client.post("/api/inbox/upload?name=eigene.txt") {
                    header("X-Chiro-CSRF", browser.csrf)
                    contentType(ContentType.Application.OctetStream)
                    setBody("Eine eigene Notiz.".toByteArray())
                }
            assertEquals(HttpStatusCode.OK, own.status, own.bodyAsText())
            val ownId = Json.parseToJsonElement(own.bodyAsText()).str("id")
            val mine =
                browser.json("/api/inbox").obj["documents"]!!.jsonArray.single {
                    it.obj["doc"]!!.str("id") ==
                        ownId
                }
            assertEquals(null, mine.str("addedBy"))
            assertEquals("import", mine.str("source"))
        }

    private companion object {
        const val AGENT = "sample-token-local-agent"
        const val VERSION = "2026-07-28"
    }
}
