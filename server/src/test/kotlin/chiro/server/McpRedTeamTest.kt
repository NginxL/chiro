package chiro.server

import chiro.core.clients.ApiClient
import chiro.core.clients.ClientsFile
import chiro.core.clients.Tokens
import chiro.core.clients.Trust
import chiro.core.service.VaultService
import chiro.core.util.Ulid
import chiro.core.vault.Location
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
import java.nio.file.Path
import kotlin.io.path.createTempDirectory
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * The red team on the wire: sign-in edge cases, a sealed id against
 * an unknown one in both protocol revisions, and requests shaped to slip past the gate or the
 * audit log. The gateway's own red team is `GatewayRedTeamTest` in core.
 */
class McpRedTeamTest {
    private val sample = Path.of(System.getProperty("chiro.sampleVault") ?: "../sample-vault")
    private val vault: Path =
        createTempDirectory("chiro-mcp-redteam").resolve("vault").also { sample.toFile().copyRecursively(it.toFile()) }
    private val clientsFile = vault.resolve("00-09 System/01 Chiro/clients.yaml")
    private val service = VaultService(vault).also { it.sync() }
    private val filed = service.snapshot!!.documents.filter { it.location.zone == Location.Zone.VAULT }
    private val card = filed.single { it.fileName.startsWith("2024-05-18 Klarwasch") }.meta.id!!
    private val blood = filed.single { it.fileName.contains("Arztbrief Blutbild") }.meta.id!!

    @AfterTest
    fun cleanUp() {
        vault.parent.toFile().deleteRecursively()
    }

    private fun redTeam(block: suspend ApplicationTestBuilder.() -> Unit) =
        testApplication {
            application { chiroModule(service, ocrTools = null) }
            block()
        }

    /** A 2026-07-28 request, with every header the revision wants. */
    private suspend fun ApplicationTestBuilder.modern(
        method: String,
        params: String = "",
        name: String? = null,
        headers: Map<String, List<String>> = mapOf(HttpHeaders.Authorization to listOf("Bearer $DESKTOP")),
    ): HttpResponse =
        client.post("/mcp") {
            headers.forEach { (k, vs) -> vs.forEach { header(k, it) } }
            contentType(ContentType.Application.Json)
            header("Mcp-Method", method)
            header("MCP-Protocol-Version", MODERN)
            name?.let { header("Mcp-Name", it) }
            val comma = if (params.isEmpty()) "" else ","
            setBody(
                """{"jsonrpc":"2.0","id":7,"method":"$method","params":{$params$comma"_meta":""" +
                    """{"io.modelcontextprotocol/protocolVersion":"$MODERN",""" +
                    """"io.modelcontextprotocol/clientCapabilities":{},""" +
                    """"io.modelcontextprotocol/clientInfo":{"name":"red team","version":"0"}}}}""",
            )
        }

    /** A 2025-11-25 request, as `mcp-remote` sends it after `initialize`. */
    private suspend fun ApplicationTestBuilder.legacy(
        body: String,
        token: String = DESKTOP,
    ): HttpResponse =
        client.post("/mcp") {
            header(HttpHeaders.Authorization, "Bearer $token")
            header(HttpHeaders.Accept, "application/json, text/event-stream")
            header("MCP-Protocol-Version", LEGACY)
            contentType(ContentType.Application.Json)
            setBody(body)
        }

    private fun records() = service.audit()?.read().orEmpty()

    @Test
    fun `nothing but the exact token of one live client signs in, and a refusal leaves no record`() =
        redTeam {
            val refused =
                listOf(
                    emptyMap(),
                    mapOf(HttpHeaders.Authorization to listOf("Bearer")),
                    mapOf(HttpHeaders.Authorization to listOf("Bearer    ")),
                    mapOf(HttpHeaders.Authorization to listOf("Basic c2FtcGxlLXRva2VuLWNsYXVkZS1kZXNrdG9w")),
                    mapOf(HttpHeaders.Authorization to listOf("Token $DESKTOP")),
                    mapOf(HttpHeaders.Authorization to listOf(DESKTOP)),
                    mapOf(HttpHeaders.Authorization to listOf("Bearer ${DESKTOP}x")),
                    mapOf(HttpHeaders.Authorization to listOf("Bearer ${DESKTOP.uppercase()}")),
                    mapOf(HttpHeaders.Authorization to listOf("Bearer $DESKTOP​")),
                    // The hash from clients.yaml is no token.
                    mapOf(
                        HttpHeaders.Authorization to
                            listOf("Bearer 1c81bb68eccad06d0c0e6a0623a5ca04c8f83204b900a37aa599d96859a6ce04"),
                    ),
                    mapOf(HttpHeaders.Authorization to listOf("Bearer " + "a".repeat(32_000))),
                    // Only the first Authorization header counts: a wrong one first is a refusal.
                    mapOf(HttpHeaders.Authorization to listOf("Bearer wrong", "Bearer $DESKTOP")),
                    mapOf("X-Api-Key" to listOf(DESKTOP)),
                )
            for (headers in refused) {
                val response = modern("tools/list", headers = headers)
                assertNotEquals(HttpStatusCode.OK, response.status, "$headers")
                assertFalse("search" in response.bodyAsText(), "$headers")
            }
            assertEquals(emptyList(), records())
            // The scheme's case does not matter (RFC 9110), the token's does.
            val lower = modern("tools/list", headers = mapOf(HttpHeaders.Authorization to listOf("bearer $DESKTOP")))
            assertEquals(HttpStatusCode.OK, lower.status)
        }

    @Test
    fun `entries written by hand cannot widen a client`() =
        redTeam {
            val original = clientsFile.readText()
            // The local agent's limit set to Sealed: capped at Ask, never Sealed.
            clientsFile.writeText(original.replace("    tier_limit: redacted\n", "    tier_limit: sealed\n"))
            val read =
                modern(
                    "tools/call",
                    """"name":"get_document","arguments":{"id":"$blood"}""",
                    "get_document",
                    auth(AGENT),
                )
            assertEquals("hidden", records().last().decision, read.bodyAsText())

            // The classifier given a token hash: it still never signs in.
            val classifierHash = Tokens.sha256("classifier-token")
            clientsFile.writeText(
                original.replace("    kind: classifier\n", "    kind: classifier\n    token_sha256: $classifierHash\n"),
            )
            assertEquals(HttpStatusCode.Unauthorized, modern("tools/list", headers = auth("classifier-token")).status)

            // A token two entries share signs in as neither: which limit it gets must not depend on their order.
            val copy =
                ApiClient(
                    Ulid.next(),
                    "Copy",
                    Trust.LOCAL,
                    "ask",
                    tokenSha256 = Tokens.sha256(AGENT),
                    created = "2026-12-20T10:00:00+01:00",
                )
            clientsFile.writeText(ClientsFile.add(original, copy))
            assertEquals(HttpStatusCode.Unauthorized, modern("tools/list", headers = auth(AGENT)).status)

            // clients.yaml that is not YAML: nobody signs in, and nothing is told about why.
            clientsFile.writeText("clients: [ {\n")
            val broken = modern("tools/list")
            assertNotEquals(HttpStatusCode.OK, broken.status)
            assertFalse("clients" in broken.bodyAsText())
        }

    @Test
    fun `a sealed id and an unknown one answer with the same bytes, in both revisions`() =
        redTeam {
            val unknown = "01ZZZZZZZZZZZZZZZZZZZZZZZZ"
            for (tool in listOf("get_document", "get_metadata")) {
                val sealed = modern("tools/call", """"name":"$tool","arguments":{"id":"$blood"}""", tool)
                val missing = modern("tools/call", """"name":"$tool","arguments":{"id":"$unknown"}""", tool)
                assertEquals(missing.status, sealed.status)
                assertEquals(missing.headers[HttpHeaders.ContentType], sealed.headers[HttpHeaders.ContentType])
                assertEquals(missing.bodyAsText().replace(unknown, "ID"), sealed.bodyAsText().replace(blood, "ID"))

                val call =
                    """{"jsonrpc":"2.0","id":3,"method":"tools/call",""" +
                        """"params":{"name":"$tool","arguments":{"id":"%s"}}}"""
                val oldSealed = legacy(call.format(blood))
                val oldMissing = legacy(call.format(unknown))
                assertEquals(oldMissing.status, oldSealed.status)
                assertEquals(
                    oldMissing.bodyAsText().replace(unknown, "ID"),
                    oldSealed.bodyAsText().replace(blood, "ID"),
                )
            }
            val decisions = records().map { it.decision }
            assertEquals(
                listOf("hidden", "failed", "hidden", "failed", "hidden", "failed", "hidden", "failed"),
                decisions,
            )
        }

    @Test
    fun `requests shaped to slip past the gate release nothing and are still audited`() =
        redTeam {
            val read = """{"name":"get_document","arguments":{"id":"$card"}}"""
            // A batch: JSON-RPC 2.0 allows it, MCP does not.
            val batch =
                legacy(
                    """[{"jsonrpc":"2.0","id":1,"method":"tools/call","params":$read},""" +
                        """{"jsonrpc":"2.0","id":2,"method":"tools/call","params":$read}]""",
                )
            assertFalse("<<<chiro-document" in batch.bodyAsText())
            // A tool call without an id is a notification: it gets no answer at all.
            val notification = legacy("""{"jsonrpc":"2.0","method":"tools/call","params":$read}""")
            assertFalse("<<<chiro-document" in notification.bodyAsText())
            // A tool name that only looks like one.
            legacy(
                """{"jsonrpc":"2.0","id":5,"method":"tools/call","params":{"name":"../get_document","arguments":{"id":"$card"}}}""",
            )
            // A method that does not exist.
            legacy("""{"jsonrpc":"2.0","id":6,"method":"documents/dump","params":{}}""")
            // Headers that disagree with the body: the 2026-07-28 header check refuses it.
            val mismatch = modern("tools/call", read.removeSurrounding("{", "}"), name = "search")
            assertFalse("<<<chiro-document" in mismatch.bodyAsText())
            // A browser.
            val browser =
                modern(
                    "tools/list",
                    headers =
                        auth(DESKTOP) + mapOf(HttpHeaders.Origin to listOf("http://localhost:5173")),
                )
            assertEquals(HttpStatusCode.Forbidden, browser.status)

            assertTrue(records().none { it.decision == "released" && it.tool == "get_document" }, records().toString())
            val tools = records().map { it.tool to it.decision }
            assertTrue("../get_document" to "failed" in tools, tools.toString())
            assertTrue("documents/dump" to "failed" in tools, tools.toString())
        }

    @Test
    fun `every signed-in request leaves one record, whatever revision it speaks`() =
        redTeam {
            modern("server/discover")
            modern("tools/list")
            modern("tools/call", """"name":"search","arguments":{"query":"Garantie"}""", "search")
            legacy(
                """{"jsonrpc":"2.0","id":0,"method":"initialize","params":{"protocolVersion":"$LEGACY",""" +
                    """"capabilities":{},"clientInfo":{"name":"red team","version":"0"}}}""",
            )
            legacy("""{"jsonrpc":"2.0","method":"notifications/initialized"}""")
            legacy("""{"jsonrpc":"2.0","id":1,"method":"tools/list","params":{}}""")
            legacy("""{"jsonrpc":"2.0","id":2,"method":"ping"}""")
            legacy("""{"jsonrpc":"2.0","id":3,"method":"tools/call","params":{"name":"recent","arguments":{}}}""")
            modern("tools/list", headers = auth("wrong"))
            val tools = records().map { it.tool }
            assertEquals(
                listOf("server/discover", "tools/list", "search", "initialize", "tools/list", "ping", "recent"),
                tools,
            )
            assertTrue(records().all { it.by == "client:01M9GHX1E0VWM8DPPA46AAT04C" })
        }

    private fun auth(token: String) = mapOf(HttpHeaders.Authorization to listOf("Bearer $token"))

    private companion object {
        // Synthetic, from the sample vault's generator (tools/sample-vault-gen).
        const val DESKTOP = "sample-token-claude-desktop"
        const val AGENT = "sample-token-local-agent"
        const val MODERN = "2026-07-28"
        const val LEGACY = "2025-11-25"
    }
}
