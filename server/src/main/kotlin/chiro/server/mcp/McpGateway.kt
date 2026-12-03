package chiro.server.mcp

import chiro.core.BuildInfo
import chiro.core.clients.ApiClient
import chiro.core.clients.ClientRegistry
import chiro.core.gateway.Gateway
import chiro.core.gateway.ToolOutput
import chiro.core.gateway.ToolSpec
import chiro.core.service.VaultService
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.plugins.origin
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import io.modelcontextprotocol.common.McpTransportContext
import io.modelcontextprotocol.json.McpJsonDefaults
import io.modelcontextprotocol.json.schema.JsonSchemaValidator
import io.modelcontextprotocol.modern.McpHttp
import io.modelcontextprotocol.modern.McpSchema
import io.modelcontextprotocol.modern.McpSchema.CallToolResult
import io.modelcontextprotocol.modern.McpSchema.Implementation
import io.modelcontextprotocol.modern.McpSchema.InputRequiredResult
import io.modelcontextprotocol.modern.McpSchema.TextContent
import io.modelcontextprotocol.modern.McpSchema.Tool
import io.modelcontextprotocol.modern.McpSchema.ToolAnnotations
import io.modelcontextprotocol.modern.server.McpRequestContext
import io.modelcontextprotocol.modern.server.McpServer
import io.modelcontextprotocol.modern.server.McpSyncResponse
import io.modelcontextprotocol.modern.server.feature.McpSyncTool
import io.modelcontextprotocol.modern.server.feature.McpSyncToolRepository
import io.modelcontextprotocol.modern.server.feature.ToolsFeature
import io.modelcontextprotocol.modern.server.feature.ToolsPage
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import org.slf4j.LoggerFactory
import java.util.concurrent.atomic.AtomicBoolean

private val JSON = McpJsonDefaults.getMapper()
private const val CLIENT_KEY = "chiro.client"
private const val HANDLED_KEY = "chiro.handled"
private const val OFFERED_KEY = "chiro.offered"
private const val ADDRESS_KEY = "chiro.address"

/** Requests other than tool calls that chiro answers: everything else is logged as failed. */
private val SERVED = setOf("initialize", "ping", "server/discover", "tools/list")

/** The revision the SDK's modern server speaks; earlier ones go to [LegacyMcp]. */
private const val MODERN = "2026-07-28"
private val log = LoggerFactory.getLogger("chiro.mcp")

/**
 * The read-only AI gateway on Ktor: `POST [path]`, MCP 2026-07-28 over stateless
 * Streamable HTTP, and the 2025 revisions for clients that know nothing newer. Every request needs `Authorization:
 * Bearer <token>` for a client in
 * `clients.yaml`, read again on each request, so a revocation counts at once. A browser cannot
 * call it: a request with an `Origin` header is refused. Every request of a signed-in client is
 * one record in the audit log; failed sign-ins go to the server log only.
 */
fun Route.mcpGateway(
    vault: VaultService,
    gateway: Gateway,
    path: String = "/mcp",
) {
    val server =
        McpServer
            .builder()
            .serverInfo(Implementation.builder("chiro", BuildInfo.version).build())
            .instructions(Gateway.INSTRUCTIONS)
            .feature(
                ToolsFeature.ofSync(ChiroTools(gateway), JSON, ChiroChecksArguments, 0, McpSchema.CacheScope.PRIVATE),
            ).build()
    val legacy =
        LegacyMcp(JSON, gateway.tools, { context -> context.offered() }) { context, name, args ->
            runTool(gateway, context, name, args)
        }
    val toolNames = gateway.tools.map { it.name }.toSet()

    route(path) {
        // 2026-07-28 has no sessions and no standalone streams: POST only.
        get { call.respond(HttpStatusCode.MethodNotAllowed) }
        delete { call.respond(HttpStatusCode.MethodNotAllowed) }
        post {
            if (call.request.headers[HttpHeaders.Origin] != null) {
                call.respondText("Browsers may not call the MCP endpoint", status = HttpStatusCode.Forbidden)
                return@post
            }
            val snapshot = vault.snapshot
            if (snapshot == null) {
                call.respondText(
                    "The archive is starting; try again in a minute",
                    status = HttpStatusCode.ServiceUnavailable,
                )
                return@post
            }
            val token =
                call.request.headers[HttpHeaders.Authorization]
                    ?.takeIf { it.startsWith("Bearer ", ignoreCase = true) }
                    ?.substring(7)
                    ?.trim()
            // A clients.yaml chiro cannot read lets nobody in, and says no more than that.
            val registry =
                try {
                    ClientRegistry.of(snapshot)
                } catch (e: Exception) {
                    log.error("MCP: clients.yaml cannot be read, so no client can sign in: {}", e.message)
                    // Who asks has not signed in: the reason is for the owner, in the log.
                    call.respondText(
                        "No client can sign in right now. The owner finds the reason in chiro's log.",
                        status = HttpStatusCode.ServiceUnavailable,
                    )
                    return@post
                }
            val client = token?.let { registry.authenticate(it) }
            if (client == null) {
                log.warn(
                    "MCP: refused a request from {}: {} token",
                    call.request.origin.remoteHost,
                    if (token ==
                        null
                    ) {
                        "no"
                    } else {
                        "unknown"
                    },
                )
                call.response.header(HttpHeaders.WWWAuthenticate, "Bearer realm=\"chiro\"")
                call.respondText(
                    "Missing or unknown bearer token. Tokens come from the Clients page of chiro's web app; a " +
                        "revoked client needs a new one.",
                    status = HttpStatusCode.Unauthorized,
                )
                return@post
            }
            val body = McpTransport.readBody(call) ?: return@post
            val probe = runCatching { Json.parseToJsonElement(body) as? JsonObject }.getOrNull()
            val method = (probe?.get("method") as? JsonPrimitive)?.contentOrNull
            val isRequest = method != null && probe["id"] != null
            // A tool call is audited by the gateway itself; every other request here, a method
            // chiro does not serve as failed.
            if (isRequest && method != McpSchema.METHOD_TOOLS_CALL) {
                if (method in
                    SERVED
                ) {
                    gateway.audit(client, method!!)
                } else {
                    gateway.audit(client, method!!, Gateway.FAILED, "method not served")
                }
            }
            val handled = AtomicBoolean(false)
            val context =
                McpTransportContext.create(
                    mapOf(
                        CLIENT_KEY to client,
                        HANDLED_KEY to handled,
                        OFFERED_KEY to Offered(gateway, client),
                        ADDRESS_KEY to address(call),
                    ),
                )
            if (isModern(call, probe)) {
                val message = McpTransport.parse(call, JSON, body) ?: return@post
                McpTransport.answer(call, server, JSON, message, context)
            } else {
                legacy.answer(call, body, context)
            }
            if (isRequest && method == McpSchema.METHOD_TOOLS_CALL && !handled.get()) {
                // The SDK answered before chiro's tool ran: an unknown tool, or a call it could not read.
                val name = ((probe["params"] as? JsonObject)?.get("name") as? JsonPrimitive)?.contentOrNull ?: method
                val why = if (name in toolNames) "refused by the protocol layer" else "unknown tool"
                gateway.audit(client, name, Gateway.FAILED, why)
            }
        }
    }
}

/** Where [call] reached chiro, as `https://host:port`: the base of an upload link without `CHIRO_PUBLIC_URL`. */
private fun address(call: ApplicationCall): String {
    val origin = call.request.origin
    val port = origin.serverPort
    val default = (origin.scheme == "https" && port == 443) || (origin.scheme == "http" && port == 80)
    return "${origin.scheme}://${origin.serverHost}" + if (default) "" else ":$port"
}

/**
 * Whether a request speaks MCP 2026-07-28: its `MCP-Protocol-Version` header says so, or its
 * `_meta` names a protocol version, which 2026-07-28 puts into every request. Anything else,
 * `initialize` above all, is an earlier revision.
 */
private fun isModern(
    call: ApplicationCall,
    probe: JsonObject?,
): Boolean {
    if (call.request.headers[McpHttp.Headers.MCP_PROTOCOL_VERSION] == MODERN) return true
    val meta = (probe?.get("params") as? JsonObject)?.get("_meta") as? JsonObject
    return meta?.containsKey(McpSchema.MetaKeys.PROTOCOL_VERSION) == true
}

/**
 * The tools one client is offered (the plan tools only when it may propose plans, reveal only
 * where it may reveal), worked out once per request when first asked.
 */
private class Offered(
    gateway: Gateway,
    client: ApiClient,
) {
    val names: Set<String> by lazy { gateway.toolsFor(client).map { it.name }.toSet() }
}

/** The tools [this] request's client is offered; none without a signed-in client. */
private fun McpTransportContext.offered(): Set<String> = (get(OFFERED_KEY) as? Offered)?.names.orEmpty()

/**
 * Lets every tool call's arguments through to chiro, which checks them itself: the SDK's schema
 * check answers in the server's language and behind three prefixes, chiro's in plain English
 * (unknown arguments included, `Gateway`). chiro's tools have no output schema to check.
 */
private object ChiroChecksArguments : JsonSchemaValidator {
    override fun validate(
        schema: Map<String, Any>,
        structuredContent: Any,
    ): JsonSchemaValidator.ValidationResponse = JsonSchemaValidator.ValidationResponse.asValid(null)
}

/** Runs a tool for the client in [context], and marks the request as handled for the audit. */
private fun runTool(
    gateway: Gateway,
    context: McpTransportContext,
    name: String,
    arguments: Map<String, Any?>?,
): ToolOutput {
    (context.get(HANDLED_KEY) as? AtomicBoolean)?.set(true)
    val client = context.get(CLIENT_KEY) as? ApiClient ?: throw IllegalStateException("no signed-in client")
    return gateway.call(client, name, arguments.toJson(), context.get(ADDRESS_KEY) as? String)
}

/** chiro's tools as the repository the SDK asks on every request. */
private class ChiroTools(
    private val gateway: Gateway,
) : McpSyncToolRepository {
    private val definitions = gateway.tools.associate { it.name to definition(it) }

    override fun list(
        ctx: McpRequestContext,
        cursor: String?,
    ): ToolsPage {
        // A client whose write_mode is none is not offered the plan tools.
        val offered = ctx.transportContext().offered()
        return ToolsPage.of(definitions.filterKeys { it in offered }.values.toList())
    }

    override fun find(
        ctx: McpRequestContext,
        name: String,
    ): McpSyncTool? {
        val definition = definitions[name] ?: return null
        return McpSyncTool.of(definition) { c, request ->
            val output = runTool(gateway, c.transportContext(), name, request.arguments())
            val approval = output.approval
            // A client that can open a URL for its user is asked to, once (MCP URL-mode elicitation); asked again,
            // and every other client, gets the pending answer and retries.
            if (approval != null && !c.isRetry && c.clientCapabilities()?.supportsElicitationUrl() == true) {
                McpSyncResponse.result(
                    InputRequiredResult
                        .builder()
                        .elicitUrl("approval", approval.message, approval.url)
                        .requestState(approval.id)
                        .build(),
                )
            } else {
                McpSyncResponse.result(output.toResult())
            }
        }
    }

    private fun definition(spec: ToolSpec): Tool =
        Tool
            .builder(spec.name, JSON, spec.inputSchema.toString())
            .description(spec.description)
            // Reads, get_plan among them: read-only, never destructive, the same answer for the same
            // archive, no world beyond it. A plan changes nothing itself, but proposing one is no read.
            .annotations(
                when (spec.name) {
                    Gateway.PLAN_CHANGES -> ToolAnnotations(spec.title, false, false, false, false)
                    // Adds to the inbox, never changes what is there; each call adds once more.
                    Gateway.ADD_TO_INBOX -> ToolAnnotations(spec.title, false, false, false, false)
                    // Not idempotent: an approval releases one answer.
                    Gateway.REVEAL -> ToolAnnotations(spec.title, true, false, false, false)
                    else -> ToolAnnotations(spec.title, true, false, true, false)
                },
            ).build()
}

private fun Map<String, Any?>?.toJson(): JsonObject =
    if (this == null) JsonObject(emptyMap()) else Json.parseToJsonElement(JSON.writeValueAsString(this)).jsonObject

private fun ToolOutput.toResult(): CallToolResult {
    val builder = CallToolResult.builder().addContent(TextContent.builder(text).build())
    if (isError) builder.isError(true)
    return builder.build()
}
