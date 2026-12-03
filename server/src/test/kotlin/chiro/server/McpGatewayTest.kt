package chiro.server

import chiro.core.clients.ClientAdmin
import chiro.core.gateway.Gateway
import chiro.core.service.VaultService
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
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.nio.file.Path
import java.util.Locale
import kotlin.io.path.createTempDirectory
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The MCP endpoint end to end, over the Ktor test engine, with the sample vault's synthetic tokens. */
class McpGatewayTest {
    private val sample = Path.of(System.getProperty("chiro.sampleVault") ?: "../sample-vault")
    private val vault: Path =
        createTempDirectory("chiro-mcp").resolve("vault").also { sample.toFile().copyRecursively(it.toFile()) }
    private val service = VaultService(vault).also { it.sync() }
    private val filed = service.snapshot!!.documents.filter { it.location.zone == Location.Zone.VAULT }
    private val card = filed.single { it.fileName.startsWith("2024-05-18 Klarwasch") }.meta.id!!
    private val blood = filed.single { it.fileName.contains("Arztbrief Blutbild") }.meta.id!!

    @AfterTest
    fun cleanUp() {
        vault.parent.toFile().deleteRecursively()
    }

    private fun mcpTest(block: suspend ApplicationTestBuilder.() -> Unit) =
        testApplication {
            application { chiroModule(service, ocrTools = null) }
            block()
        }

    private suspend fun ApplicationTestBuilder.mcp(
        method: String,
        params: String = "",
        token: String? = DESKTOP,
        name: String? = null,
        origin: String? = null,
    ): HttpResponse =
        client.post("/mcp") {
            token?.let { header(HttpHeaders.Authorization, "Bearer $it") }
            origin?.let { header(HttpHeaders.Origin, it) }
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

    private suspend fun ApplicationTestBuilder.callTool(
        tool: String,
        arguments: String,
        token: String = DESKTOP,
    ): JsonObject {
        val response = mcp("tools/call", """"name":"$tool","arguments":$arguments""", token, name = tool)
        val body = response.bodyAsText()
        assertEquals(HttpStatusCode.OK, response.status, body)
        return Json.parseToJsonElement(body).jsonObject["result"]!!.jsonObject
    }

    private fun JsonObject.text() =
        this["content"]!!
            .jsonArray[0]
            .jsonObject["text"]!!
            .jsonPrimitive.content

    private fun JsonObject.isError() = this["isError"]?.jsonPrimitive?.boolean == true

    @Test
    fun `without a known token, or from a browser, nothing is answered and nothing is audited`() =
        mcpTest {
            assertEquals(HttpStatusCode.Unauthorized, mcp("tools/list", token = null).status)
            assertEquals(HttpStatusCode.Unauthorized, mcp("tools/list", token = "sample-token-wrong").status)
            assertEquals(HttpStatusCode.Unauthorized, mcp("tools/list", token = "").status)
            assertEquals(HttpStatusCode.Forbidden, mcp("tools/list", origin = "http://evil.example").status)
            assertEquals(emptyList(), service.audit()!!.read())
        }

    @Test
    fun `a client lists six read-only tools and reads what its limit allows`() =
        mcpTest {
            val listed = mcp("tools/list")
            assertEquals(HttpStatusCode.OK, listed.status, listed.bodyAsText())
            val tools =
                Json
                    .parseToJsonElement(
                        listed.bodyAsText(),
                    ).jsonObject["result"]!!
                    .jsonObject["tools"]!!
                    .jsonArray
            assertEquals(
                listOf("search", "browse", "recent", "vault_info", "get_metadata", "get_document"),
                tools.map { it.jsonObject["name"]!!.jsonPrimitive.content },
            )
            assertTrue(
                tools.all {
                    it.jsonObject["annotations"]!!
                        .jsonObject["readOnlyHint"]!!
                        .jsonPrimitive.boolean
                },
            )

            val read = callTool("get_document", """{"id":"$card"}""")
            assertTrue(!read.isError())
            assertContains(read.text(), "<<<chiro-document ")
            assertContains(read.text(), "tier=open>>>")

            val sealed = callTool("get_document", """{"id":"$blood"}""")
            assertTrue(sealed.isError())
            assertEquals("No document with id \"$blood\" among those you may see.", sealed.text())

            val found = callTool("search", """{"query":"Garantie"}""")
            assertContains(found.text(), card)

            val records = service.audit()!!.read()
            assertEquals(listOf("tools/list", "get_document", "get_document", "search"), records.map { it.tool })
            assertEquals(listOf("released", "released", "hidden", "released"), records.map { it.decision })
            assertTrue(records.all { it.by == "client:01M9GHX1E0VWM8DPPA46AAT04C" })
        }

    @Test
    fun `a client learns at discovery that what is above its limit is absent, not missing`() =
        mcpTest {
            val discovered = mcp("server/discover")
            assertEquals(HttpStatusCode.OK, discovered.status, discovered.bodyAsText())
            val result = Json.parseToJsonElement(discovered.bodyAsText()).jsonObject["result"]!!.jsonObject
            assertEquals(Gateway.INSTRUCTIONS, result["instructions"]!!.jsonPrimitive.content)
            assertContains(Gateway.INSTRUCTIONS, Gateway.ABSENT_NOTE)
        }

    @Test
    fun `an unknown tool is refused by the protocol and still audited`() =
        mcpTest {
            val response = mcp("tools/call", """"name":"apply_plan","arguments":{}""", name = "apply_plan")
            assertTrue(response.status != HttpStatusCode.Unauthorized, response.bodyAsText())
            val record = service.audit()!!.read().single()
            assertEquals(
                listOf("apply_plan", "failed", "unknown tool"),
                listOf(record.tool, record.decision, record.error),
            )
        }

    @Test
    fun `a revoked client is refused with its next request`() =
        mcpTest {
            assertEquals(HttpStatusCode.OK, mcp("tools/list").status)
            ClientAdmin(service).revoke("AT04C")
            assertEquals(HttpStatusCode.Unauthorized, mcp("tools/list").status)
        }

    /** A request as a 2025-11-25 client sends it: no `_meta` version, a version header once initialized. */
    private suspend fun ApplicationTestBuilder.legacy(
        method: String,
        params: String = "{}",
        id: Int? = 1,
        initialized: Boolean = true,
        token: String = DESKTOP,
    ): HttpResponse =
        client.post("/mcp") {
            header(HttpHeaders.Authorization, "Bearer $token")
            header(HttpHeaders.Accept, "application/json, text/event-stream")
            contentType(ContentType.Application.Json)
            if (initialized) header("MCP-Protocol-Version", LEGACY)
            val idPart = id?.let { "\"id\":$it," } ?: ""
            setBody("""{"jsonrpc":"2.0",$idPart"method":"$method","params":$params}""")
        }

    @Test
    fun `a 2025-11-25 client initializes, lists the tools and reads through the same gate`() =
        mcpTest {
            val init =
                legacy(
                    "initialize",
                    """{"protocolVersion":"$LEGACY","capabilities":{},"clientInfo":{"name":"mcp-remote","version":"0"}}""",
                    initialized = false,
                )
            assertEquals(HttpStatusCode.OK, init.status, init.bodyAsText())
            val result = Json.parseToJsonElement(init.bodyAsText()).jsonObject["result"]!!.jsonObject
            assertEquals(LEGACY, result["protocolVersion"]!!.jsonPrimitive.content)
            assertEquals("chiro", result["serverInfo"]!!.jsonObject["name"]!!.jsonPrimitive.content)
            assertEquals(Gateway.INSTRUCTIONS, result["instructions"]!!.jsonPrimitive.content)
            assertEquals(HttpStatusCode.Accepted, legacy("notifications/initialized", id = null).status)

            val tools =
                Json
                    .parseToJsonElement(
                        legacy("tools/list").bodyAsText(),
                    ).jsonObject["result"]!!
                    .jsonObject["tools"]!!
                    .jsonArray
            // The six reads, as in 2026-07-28: no plan tools for a client whose write_mode is none, and no
            // reveal for one that may not reveal.
            assertEquals(
                listOf("search", "browse", "recent", "vault_info", "get_metadata", "get_document"),
                tools.map { it.jsonObject["name"]!!.jsonPrimitive.content },
            )
            assertTrue(
                tools.all {
                    it.jsonObject["annotations"]!!
                        .jsonObject["readOnlyHint"]!!
                        .jsonPrimitive.boolean
                },
            )

            fun result(response: String) = Json.parseToJsonElement(response).jsonObject["result"]!!.jsonObject
            val read =
                result(legacy("tools/call", """{"name":"get_document","arguments":{"id":"$card"}}""").bodyAsText())
            assertContains(read.text(), "tier=open>>>")
            val sealed =
                result(legacy("tools/call", """{"name":"get_document","arguments":{"id":"$blood"}}""").bodyAsText())
            assertTrue(sealed.isError())
            assertEquals("No document with id \"$blood\" among those you may see.", sealed.text())

            val records = service.audit()!!.read()
            assertEquals(listOf("initialize", "tools/list", "get_document", "get_document"), records.map { it.tool })
            assertEquals(listOf("released", "released", "released", "hidden"), records.map { it.decision })
        }

    private fun tools(body: String) =
        Json
            .parseToJsonElement(body)
            .jsonObject["result"]!!
            .jsonObject["tools"]!!
            .jsonArray
            .map { it.jsonObject }

    @Test
    fun `both revisions list each client exactly the tools it is offered, and refuse the others alike`() =
        mcpTest {
            val listed =
                listOf(DESKTOP, AGENT).associateWith { token ->
                    val modern = tools(mcp("tools/list", token = token).bodyAsText()).map { it.name() }
                    assertEquals(modern, tools(legacy("tools/list", token = token).bodyAsText()).map { it.name() })
                    modern
                }
            val reads = listOf("search", "browse", "recent", "vault_info", "get_metadata", "get_document")
            assertEquals(reads, listed[DESKTOP])
            assertEquals(reads + listOf("plan_changes", "get_plan", "add_to_inbox"), listed[AGENT]!! - "reveal")
            // The local agent may propose plans and add to the inbox; get_plan only reads.
            val plans = tools(legacy("tools/list", token = AGENT).bodyAsText()).associateBy { it.name() }
            assertEquals(false, plans.getValue("plan_changes").readOnly())
            assertEquals(true, plans.getValue("get_plan").readOnly())
            assertEquals(false, plans.getValue("add_to_inbox").readOnly())
            val modern = tools(mcp("tools/list", token = AGENT).bodyAsText()).associateBy { it.name() }
            assertEquals(true, modern.getValue("get_plan").readOnly())
            assertEquals(false, modern.getValue("add_to_inbox").readOnly())

            // A tool the client is not offered is still chiro's to refuse, in both revisions.
            val propose = """{"operations":[{"op":"trash","id":"$card"}]}"""
            val modernRefusal = callTool("plan_changes", propose)
            val legacyRefusal =
                Json
                    .parseToJsonElement(
                        legacy("tools/call", """{"name":"plan_changes","arguments":$propose}""").bodyAsText(),
                    ).jsonObject["result"]!!
                    .jsonObject
            for (refusal in listOf(modernRefusal, legacyRefusal)) {
                assertTrue(refusal.isError())
                assertContains(refusal.text(), "may not propose changes")
            }
            val note = """{"title":"Notiz","text":"Ein Satz."}"""
            val inboxRefusals =
                listOf(
                    callTool("add_to_inbox", note),
                    Json
                        .parseToJsonElement(
                            legacy("tools/call", """{"name":"add_to_inbox","arguments":$note}""").bodyAsText(),
                        ).jsonObject["result"]!!
                        .jsonObject,
                )
            for (refusal in inboxRefusals) {
                assertTrue(refusal.isError())
                assertContains(refusal.text(), "may not add documents to the inbox")
            }
            assertTrue(service.pendingPlans().isEmpty())
            val refused = service.audit()!!.read().filter { it.tool == "plan_changes" }
            assertEquals(listOf("write_mode none", "write_mode none"), refused.map { it.error })
        }

    @Test
    fun `argument errors come from chiro, in English, whatever the server's language`() {
        val before = Locale.getDefault()
        Locale.setDefault(Locale.GERMANY)
        try {
            mcpTest {
                val missing = callTool("search", "{}")
                assertTrue(missing.isError())
                assertEquals("query is required", missing.text())
                val bogus = callTool("get_document", """{"id":"$card","bogus":1}""")
                assertEquals("get_document takes id, pages, not bogus", bogus.text())
                val old =
                    Json
                        .parseToJsonElement(
                            legacy("tools/call", """{"name":"search","arguments":{"query":7}}""").bodyAsText(),
                        ).jsonObject["result"]!!
                        .jsonObject
                assertEquals("query must be a string", old.text())
            }
        } finally {
            Locale.setDefault(before)
        }
    }

    private fun JsonObject.name() = this["name"]!!.jsonPrimitive.content

    private fun JsonObject.readOnly() = this["annotations"]!!.jsonObject["readOnlyHint"]!!.jsonPrimitive.boolean

    @Test
    fun `a 2025-11-25 client needs a token like any other`() =
        mcpTest {
            assertEquals(
                HttpStatusCode.Unauthorized,
                legacy("initialize", initialized = false, token = "sample-token-wrong").status,
            )
            assertEquals(emptyList(), service.audit()!!.read())
        }

    private companion object {
        // Synthetic, from the sample vault's generator (tools/sample-vault-gen).
        const val DESKTOP = "sample-token-claude-desktop"
        const val AGENT = "sample-token-local-agent"
        const val VERSION = "2026-07-28"
        const val LEGACY = "2025-11-25"
    }
}
