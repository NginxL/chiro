package chiro.core.ai

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.io.IOException
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.stream.Stream

/**
 * A chat with tools at an OpenAI-compatible chat-completions API, answered as a stream. Spoken
 * with the JDK's HTTP client, which follows no redirect, so a key only ever goes to the address in
 * the settings.
 */
class OpenAiChat(
    baseUrl: String,
    private val key: String?,
    private val model: String,
    private val http: HttpClient = HttpClient.newBuilder().connectTimeout(CONNECT_TIMEOUT).build(),
    private val timeout: Duration = TIMEOUT,
) : ChatModel {
    private val endpoint = URI("${baseUrl.trimEnd('/')}/chat/completions")

    /** Whether this provider takes `stream_options`, which asks for the call's tokens; false once it refused them. */
    @Volatile
    private var takesUsage = true

    override fun reply(
        request: ChatRequest,
        onText: (String) -> Unit,
        stopped: () -> Boolean,
    ): ChatReply {
        if (takesUsage) {
            try {
                return stream(body(request, usage = true), onText, stopped)
            } catch (e: ModelCallFailed) {
                if (e.status !in REFUSED) throw e
                takesUsage = false
            }
        }
        return stream(body(request, usage = false), onText, stopped)
    }

    private fun body(
        request: ChatRequest,
        usage: Boolean,
    ): JsonObject =
        buildJsonObject {
            put("model", model)
            put("stream", true)
            if (usage) putJsonObject("stream_options") { put("include_usage", true) }
            putJsonArray("messages") {
                add(
                    buildJsonObject {
                        put("role", "system")
                        put("content", request.system)
                    },
                )
                request.messages.forEach { message -> wire(message).forEach { add(it) } }
            }
            if (request.tools.isNotEmpty()) {
                putJsonArray("tools") {
                    request.tools.forEach { tool ->
                        add(
                            buildJsonObject {
                                put("type", "function")
                                putJsonObject("function") {
                                    put("name", tool.name)
                                    put("description", tool.description)
                                    put("parameters", tool.inputSchema)
                                }
                            },
                        )
                    }
                }
            }
        }

    /** [message] as this API takes it: each tool answer is a message of its own. */
    private fun wire(message: ChatMessage): List<JsonObject> =
        when (message.role) {
            ChatMessage.TOOLS ->
                message.results.map { result ->
                    buildJsonObject {
                        put("role", "tool")
                        put("tool_call_id", result.id)
                        put("content", result.text)
                    }
                }
            ChatMessage.ASSISTANT ->
                listOf(
                    buildJsonObject {
                        put("role", "assistant")
                        put("content", message.text)
                        if (message.calls.isNotEmpty()) {
                            put(
                                "tool_calls",
                                buildJsonArray {
                                    message.calls.forEach { call ->
                                        add(
                                            buildJsonObject {
                                                put("id", call.id)
                                                put("type", "function")
                                                putJsonObject("function") {
                                                    put("name", call.name)
                                                    put("arguments", call.input.toString())
                                                }
                                            },
                                        )
                                    }
                                },
                            )
                        }
                    },
                )
            else ->
                listOf(
                    buildJsonObject {
                        put("role", "user")
                        put("content", message.text)
                    },
                )
        }

    /**
     * The message an error's body names, in the forms OpenAI-compatible servers use
     * (`error.message`, a plain `error`, `message`, `detail`); null for any other body.
     */
    private fun told(lines: Stream<String>): String? {
        val body = StringBuilder()
        for (line in lines) {
            // An error that long is no message chiro shows.
            if (body.length + line.length > MAX_ERROR_BODY) return null
            body.append(line).append('\n')
        }
        val json = runCatching { Json.parseToJsonElement(body.toString()) as? JsonObject }.getOrNull() ?: return null
        val error = json["error"]
        return listOf((error as? JsonObject)?.get("message"), error, json["message"], json["detail"])
            .firstNotNullOfOrNull { (it as? JsonPrimitive)?.takeIf { value -> value.isString }?.content }
    }

    private fun stream(
        body: JsonObject,
        onText: (String) -> Unit,
        stopped: () -> Boolean,
    ): ChatReply {
        val request =
            HttpRequest
                .newBuilder(endpoint)
                .timeout(timeout)
                .header("Content-Type", "application/json")
                .header("Accept", "text/event-stream")
                .apply { key?.let { header("Authorization", "Bearer $it") } }
                .POST(HttpRequest.BodyPublishers.ofString(body.toString()))
                .build()
        val text = StringBuilder()
        val calls = sortedMapOf<Int, PartialCall>()
        var finish: String? = null
        var refused = false
        var input: Long? = null
        var output: Long? = null
        try {
            val response = http.send(request, HttpResponse.BodyHandlers.ofLines())
            response.body().use { lines ->
                if (response.statusCode() !in 200..299) {
                    // Never the body as it is: only the message it names, short and without the key.
                    throw ModelCallFailed(
                        "HTTP ${response.statusCode()}",
                        response.statusCode(),
                        said = ModelCallFailed.said(told(lines), listOf(key)),
                    )
                }
                for (line in lines) {
                    if (stopped()) throw ChatStopped()
                    if (!line.startsWith("data:")) continue
                    val data = line.substring(5).trim()
                    if (data == "[DONE]") break
                    val chunk = runCatching { Json.parseToJsonElement(data) as? JsonObject }.getOrNull() ?: continue
                    (chunk["usage"] as? JsonObject)?.let { usage ->
                        input = (usage["prompt_tokens"] as? JsonPrimitive)?.longOrNull ?: input
                        output = (usage["completion_tokens"] as? JsonPrimitive)?.longOrNull ?: output
                    }
                    val choice = (chunk["choices"] as? JsonArray)?.firstOrNull() as? JsonObject ?: continue
                    (choice["finish_reason"] as? JsonPrimitive)?.contentOrNull?.let { finish = it }
                    val delta = choice["delta"] as? JsonObject ?: continue
                    (delta["content"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotEmpty() }?.let {
                        text.append(it)
                        onText(it)
                    }
                    if ((delta["refusal"] as? JsonPrimitive)?.contentOrNull?.isNotBlank() == true) refused = true
                    (delta["tool_calls"] as? JsonArray)?.forEach { part ->
                        val o = part as? JsonObject ?: return@forEach
                        val index = (o["index"] as? JsonPrimitive)?.intOrNull ?: calls.size
                        val call = calls.getOrPut(index) { PartialCall() }
                        (o["id"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotEmpty() }?.let { call.id = it }
                        val function = o["function"] as? JsonObject
                        (function?.get("name") as? JsonPrimitive)?.contentOrNull?.let { call.name.append(it) }
                        (function?.get("arguments") as? JsonPrimitive)?.contentOrNull?.let { call.arguments.append(it) }
                    }
                }
            }
        } catch (e: IOException) {
            throw ModelCallFailed("network error (${e::class.simpleName})", cause = e)
        } catch (e: java.io.UncheckedIOException) {
            throw ModelCallFailed("network error (${e.cause?.let { it::class.simpleName }})", cause = e)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            throw ModelCallFailed("interrupted", cause = e)
        }
        val asked =
            calls.values.mapIndexedNotNull { i, call ->
                val name = call.name.toString().takeIf { it.isNotBlank() } ?: return@mapIndexedNotNull null
                ToolCall(
                    id = call.id ?: "call_$i",
                    name = name,
                    input =
                        runCatching {
                            Json.parseToJsonElement(
                                call.arguments.toString().ifBlank { "{}" },
                            ) as? JsonObject
                        }.getOrNull() ?: JsonObject(emptyMap()),
                )
            }
        if (finish == null && text.isEmpty() && asked.isEmpty()) throw ModelCallFailed("an answer without a choice")
        return ChatReply(
            message = ChatMessage(ChatMessage.ASSISTANT, text = text.toString(), calls = asked),
            stopReason =
                when {
                    refused || finish == "content_filter" -> ChatReply.REFUSAL
                    asked.isNotEmpty() -> ChatReply.TOOL_USE
                    finish == "length" -> ChatReply.MAX_TOKENS
                    finish == "stop" -> "end_turn"
                    else -> finish
                },
            inputTokens = input,
            outputTokens = output,
        )
    }

    private class PartialCall(
        var id: String? = null,
        val name: StringBuilder = StringBuilder(),
        val arguments: StringBuilder = StringBuilder(),
    )

    override fun close() {
        http.close()
    }

    companion object {
        private val CONNECT_TIMEOUT: Duration = Duration.ofSeconds(15)

        /** As long as a long answer on a small local model may take. */
        private val TIMEOUT: Duration = Duration.ofMinutes(10)

        /** The statuses a provider answers a field with that it does not know. */
        private val REFUSED = setOf(400, 422)

        /** The most characters of an error's body that are read for its message. */
        private const val MAX_ERROR_BODY = 16_384
    }
}
