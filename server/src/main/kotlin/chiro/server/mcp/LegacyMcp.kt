package chiro.server.mcp

import chiro.core.BuildInfo
import chiro.core.gateway.Gateway
import chiro.core.gateway.ToolOutput
import chiro.core.gateway.ToolSpec
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.respond
import io.modelcontextprotocol.common.McpTransportContext
import io.modelcontextprotocol.json.McpJsonMapper
import io.modelcontextprotocol.server.McpServer
import io.modelcontextprotocol.server.McpStatelessServerFeatures.SyncToolSpecification
import io.modelcontextprotocol.server.McpStatelessServerHandler
import io.modelcontextprotocol.server.McpStatelessSyncServer
import io.modelcontextprotocol.spec.McpSchema
import io.modelcontextprotocol.spec.McpSchema.CallToolResult
import io.modelcontextprotocol.spec.McpSchema.JSONRPCNotification
import io.modelcontextprotocol.spec.McpSchema.JSONRPCRequest
import io.modelcontextprotocol.spec.McpSchema.JSONRPCResponse
import io.modelcontextprotocol.spec.McpSchema.JSONRPCResponse.JSONRPCError
import io.modelcontextprotocol.spec.McpSchema.ServerCapabilities
import io.modelcontextprotocol.spec.McpSchema.Tool
import io.modelcontextprotocol.spec.McpSchema.ToolAnnotations
import io.modelcontextprotocol.spec.McpStatelessServerTransport
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import reactor.core.publisher.Mono

/**
 * MCP 2025-11-25 (and the 2025 revisions before it) for clients that know nothing newer, such as
 * Claude Desktop through `mcp-remote`: the Java SDK's stateless server, so `initialize`
 * needs no session, on the same `/mcp` and behind the same sign-in, tools, gate and audit as
 * 2026-07-28. Only requests and responses: no streams, no server-to-client requests.
 */
internal class LegacyMcp(
    private val mapper: McpJsonMapper,
    tools: List<ToolSpec>,
    /**
     * The tools the client in a request's transport context is offered: `tools/list` shows only
     * these, as in 2026-07-28. Every tool stays callable, so one a client is not offered answers
     * with chiro's refusal, the same in both revisions.
     */
    offered: (McpTransportContext) -> Set<String>,
    /** Runs a tool for the client in the request's transport context. */
    run: (McpTransportContext, String, Map<String, Any?>?) -> ToolOutput,
) {
    /** The SDK hands its request handler to the transport when the server is built. */
    private class Handle : McpStatelessServerTransport {
        lateinit var handler: McpStatelessServerHandler

        override fun setMcpHandler(handler: McpStatelessServerHandler) {
            this.handler = handler
        }

        override fun closeGracefully(): Mono<Void> = Mono.empty()
    }

    private val handle = Handle()

    @Suppress("unused") // keeps the server, which the handle's handler belongs to
    private val server: McpStatelessSyncServer =
        McpServer
            .sync(handle)
            .serverInfo("chiro", BuildInfo.version)
            .instructions(Gateway.INSTRUCTIONS)
            .capabilities(ServerCapabilities.builder().tools(false).build())
            // chiro checks the arguments itself, in English (see ChiroChecksArguments).
            .validateToolInputs(false)
            .addToolFilter { context, tool -> tool.name() in offered(context) }
            .tools(
                tools.map { spec ->
                    SyncToolSpecification(definition(spec)) { context, request ->
                        run(context, spec.name, request.arguments()).toResult()
                    }
                },
            ).build()

    suspend fun answer(
        call: ApplicationCall,
        body: String,
        context: McpTransportContext,
    ) {
        val message =
            try {
                McpSchema.deserializeJsonRpcMessage(mapper, body)
            } catch (e: Exception) {
                call.respondJson(
                    HttpStatusCode.BadRequest,
                    JSONRPCResponse.error(null, JSONRPCError(McpSchema.ErrorCodes.PARSE_ERROR, "Parse error")),
                )
                return
            }
        when (message) {
            is JSONRPCRequest -> {
                // chiro's tools are blocking code: keep them off Ktor's event loop.
                val response = withContext(Dispatchers.IO) { handle.handler.handleRequest(context, message).block() }
                if (response ==
                    null
                ) {
                    call.respond(HttpStatusCode.InternalServerError)
                } else {
                    call.respondJson(HttpStatusCode.OK, response)
                }
            }
            is JSONRPCNotification -> {
                withContext(Dispatchers.IO) { handle.handler.handleNotification(context, message).block() }
                call.respond(HttpStatusCode.Accepted)
            }
            else ->
                call.respondJson(
                    HttpStatusCode.BadRequest,
                    JSONRPCResponse.error(
                        null,
                        JSONRPCError(
                            McpSchema.ErrorCodes.INVALID_REQUEST,
                            "The server accepts either requests or notifications",
                        ),
                    ),
                )
        }
    }

    private suspend fun ApplicationCall.respondJson(
        status: HttpStatusCode,
        response: JSONRPCResponse,
    ) = respond(TextContent(mapper.writeValueAsString(response), ContentType.Application.Json, status))

    private fun definition(spec: ToolSpec): Tool =
        Tool
            .builder()
            .name(spec.name)
            .title(spec.title)
            .description(spec.description)
            .inputSchema(mapper, spec.inputSchema.toString())
            // As in 2026-07-28: reads, get_plan among them, read-only and idempotent; plan_changes no read.
            .annotations(
                when (spec.name) {
                    Gateway.PLAN_CHANGES -> ToolAnnotations(spec.title, false, false, false, false, null)
                    Gateway.ADD_TO_INBOX -> ToolAnnotations(spec.title, false, false, false, false, null)
                    // Not idempotent: an approval releases one answer.
                    Gateway.REVEAL -> ToolAnnotations(spec.title, true, false, false, false, null)
                    else -> ToolAnnotations(spec.title, true, false, true, false, null)
                },
            ).build()

    private fun ToolOutput.toResult(): CallToolResult =
        CallToolResult
            .builder()
            .addTextContent(text)
            .isError(isError)
            .build()
}
