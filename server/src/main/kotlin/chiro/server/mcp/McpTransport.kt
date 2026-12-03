package chiro.server.mcp

import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.contentLength
import io.ktor.server.request.contentType
import io.ktor.server.request.receiveText
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytesWriter
import io.ktor.server.response.respondText
import io.ktor.utils.io.writeStringUtf8
import io.modelcontextprotocol.common.McpTransportContext
import io.modelcontextprotocol.json.McpJsonMapper
import io.modelcontextprotocol.modern.JsonRpc
import io.modelcontextprotocol.modern.JsonRpc.JSONRPCNotification
import io.modelcontextprotocol.modern.JsonRpc.JSONRPCRequest
import io.modelcontextprotocol.modern.JsonRpc.JSONRPCResponse
import io.modelcontextprotocol.modern.JsonRpc.JSONRPCResponse.JSONRPCError
import io.modelcontextprotocol.modern.McpHttp
import io.modelcontextprotocol.modern.McpSchema
import io.modelcontextprotocol.modern.McpSchema.ErrorCodes
import io.modelcontextprotocol.modern.server.McpHeaders
import io.modelcontextprotocol.modern.server.McpRequestManager
import io.modelcontextprotocol.modern.server.McpTransportResponse
import io.modelcontextprotocol.modern.server.transport.McpHeaderDecoder
import io.modelcontextprotocol.server.transport.HeaderAccessor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.reactive.asFlow
import kotlinx.coroutines.withContext
import java.io.IOException

/**
 * Stateless MCP 2026-07-28 Streamable HTTP for the Java SDK's [McpRequestManager] on one Ktor
 * call: the counterpart of the SDK's servlet-only transport.
 * Everything protocol-level stays in the SDK; [context] is what chiro puts into the SDK's
 * transport context for the request (the signed-in client).
 */
internal object McpTransport {
    /**
     * chiro's requests are small, but for a text `add_to_inbox` adds: up to 1 MB, which JSON's
     * escapes can make twice as long. Anything bigger is not a client chiro knows.
     */
    private const val MAX_REQUEST_BYTES = 2 * 1024 * 1024

    /** The body of [call], or null after answering it: not JSON, or too big. */
    suspend fun readBody(call: ApplicationCall): String? {
        if (!call.request.contentType().match(ContentType.Application.Json)) {
            call.respondText("Content-Type must be application/json", status = HttpStatusCode.UnsupportedMediaType)
            return null
        }
        if ((call.request.contentLength() ?: 0) > MAX_REQUEST_BYTES) {
            call.respond(HttpStatusCode.PayloadTooLarge)
            return null
        }
        val body = call.receiveText()
        if (body.length > MAX_REQUEST_BYTES) {
            call.respond(HttpStatusCode.PayloadTooLarge)
            return null
        }
        return body
    }

    /** The 2026-07-28 JSON-RPC message in [body], or null after answering the call with an error. */
    suspend fun parse(
        call: ApplicationCall,
        mapper: McpJsonMapper,
        body: String,
    ): JsonRpc.JSONRPCMessage? =
        try {
            JsonRpc.deserializeMessage(mapper, body)
        } catch (e: JsonRpc.InvalidMessageException) {
            call.respondError(
                mapper,
                JSONRPCResponse.error(e.id(), JSONRPCError(ErrorCodes.INVALID_REQUEST, "Invalid JSON-RPC message")),
            )
            null
        } catch (e: IOException) {
            call.respondError(mapper, JSONRPCResponse.error(null, JSONRPCError(ErrorCodes.PARSE_ERROR, "Parse error")))
            null
        }

    /** Answers [message] through the SDK, with [context] in its transport context. */
    suspend fun answer(
        call: ApplicationCall,
        manager: McpRequestManager,
        mapper: McpJsonMapper,
        message: JsonRpc.JSONRPCMessage,
        context: McpTransportContext,
    ) {
        when (message) {
            is JSONRPCNotification -> {
                withContext(Dispatchers.IO) { manager.handleNotification(context, message).block() }
                call.respond(HttpStatusCode.Accepted)
            }
            is JSONRPCRequest -> {
                headerMismatch(call, message)?.let { mismatch ->
                    call.respondError(
                        mapper,
                        JSONRPCResponse.error(message.id(), JSONRPCError(ErrorCodes.HEADER_MISMATCH, mismatch)),
                    )
                    return
                }
                val full =
                    context.putAll(
                        mapOf(
                            McpHeaders.TRANSPORT_CONTEXT_KEY to McpHeaderDecoder.headers(call.headerAccessor()),
                        ),
                    )
                // chiro's tools are blocking code: keep them off Ktor's event loop.
                val response = withContext(Dispatchers.IO) { manager.handleBlocking(full, message).block() }
                when (response) {
                    is McpTransportResponse.Result -> call.respondJson(mapper, HttpStatusCode.OK, response.response())
                    is McpTransportResponse.Error -> call.respondError(mapper, response.response())
                    is McpTransportResponse.Streaming -> {
                        call.response.header(HttpHeaders.CacheControl, "no-cache, no-transform")
                        call.response.header("X-Accel-Buffering", "no")
                        call.respondBytesWriter(ContentType.Text.EventStream, HttpStatusCode.OK) {
                            flush()
                            withContext(Dispatchers.IO) {
                                response.messages().asFlow().collect { msg ->
                                    writeStringUtf8(
                                        "event: ${McpHttp.MESSAGE_EVENT}\ndata: ${mapper.writeValueAsString(msg)}\n\n",
                                    )
                                    flush()
                                }
                            }
                        }
                    }
                    else -> call.respond(HttpStatusCode.InternalServerError)
                }
            }
            else ->
                call.respondError(
                    mapper,
                    JSONRPCResponse.error(
                        null,
                        JSONRPCError(ErrorCodes.INVALID_REQUEST, "The server accepts either requests or notifications"),
                    ),
                )
        }
    }

    /** The statuses the specification gives its error codes; any other code is answered with 200. */
    private val ERROR_STATUSES =
        mapOf(
            ErrorCodes.PARSE_ERROR to HttpStatusCode.BadRequest,
            ErrorCodes.INVALID_REQUEST to HttpStatusCode.BadRequest,
            ErrorCodes.INVALID_PARAMS to HttpStatusCode.BadRequest,
            ErrorCodes.HEADER_MISMATCH to HttpStatusCode.BadRequest,
            ErrorCodes.MISSING_REQUIRED_CLIENT_CAPABILITY to HttpStatusCode.BadRequest,
            ErrorCodes.UNSUPPORTED_PROTOCOL_VERSION to HttpStatusCode.BadRequest,
            ErrorCodes.METHOD_NOT_FOUND to HttpStatusCode.NotFound,
        )

    private suspend fun ApplicationCall.respondError(
        mapper: McpJsonMapper,
        response: JSONRPCResponse,
    ) = respondJson(mapper, ERROR_STATUSES[response.error().code()] ?: HttpStatusCode.OK, response)

    private suspend fun ApplicationCall.respondJson(
        mapper: McpJsonMapper,
        status: HttpStatusCode,
        response: JSONRPCResponse,
    ) = respond(TextContent(mapper.writeValueAsString(response), ContentType.Application.Json, status))

    private fun ApplicationCall.headerAccessor() =
        object : HeaderAccessor {
            override fun getHeader(name: String): List<String> = request.headers.getAll(name).orEmpty()

            override fun getHeaderNames(): List<String> = request.headers.names().toList()
        }

    /**
     * `Mcp-Method`, `MCP-Protocol-Version` and `Mcp-Name` must match the body, each on exactly one
     * header line (a port of the servlet transport's private check, which the SDK does not expose).
     */
    private fun headerMismatch(
        call: ApplicationCall,
        request: JSONRPCRequest,
    ): String? {
        val params = request.params() as? Map<*, *>
        val metaVersion = (params?.get("_meta") as? Map<*, *>)?.get(McpSchema.MetaKeys.PROTOCOL_VERSION) as? String
        // A legacy client opens with initialize and none of these headers; the SDK answers it with the versions it speaks.
        if (request.method() == McpSchema.METHOD_INITIALIZE && metaVersion.isNullOrBlank()) return null

        fun single(name: String): Pair<String?, String?> {
            val values =
                call.request.headers
                    .getAll(name)
                    .orEmpty()
            return when {
                values.isEmpty() -> null to "Missing required header: $name"
                values.size > 1 -> null to "$name header has more than one value"
                else -> values[0] to null
            }
        }

        val (method, methodError) = single(McpHttp.Headers.MCP_METHOD)
        if (methodError != null) return methodError
        if (method != request.method()) return "Mcp-Method header does not match request method"

        if (metaVersion != null) {
            val (version, versionError) = single(McpHttp.Headers.MCP_PROTOCOL_VERSION)
            if (versionError != null) return versionError
            if (version != metaVersion) return "MCP-Protocol-Version header does not match _meta protocol version"
        }

        val nameKey =
            when (request.method()) {
                McpSchema.METHOD_TOOLS_CALL, McpSchema.METHOD_PROMPTS_GET -> "name"
                McpSchema.METHOD_RESOURCES_READ -> "uri"
                else -> return null
            }
        val expected = params?.get(nameKey) as? String ?: return null
        val (name, nameError) = single(McpHttp.Headers.MCP_NAME)
        if (nameError != null) return nameError
        val decoded = McpHeaderDecoder.decodeValue(name!!) ?: return "Mcp-Name header has a malformed value"
        return if (decoded != expected) "Mcp-Name header does not match request name/uri" else null
    }
}
