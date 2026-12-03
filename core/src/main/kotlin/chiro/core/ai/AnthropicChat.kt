package chiro.core.ai

import chiro.core.config.Environment
import com.anthropic.client.AnthropicClient
import com.anthropic.client.okhttp.AnthropicOkHttpClient
import com.anthropic.core.JsonValue
import com.anthropic.core.jsonMapper
import com.anthropic.errors.AnthropicException
import com.anthropic.errors.AnthropicIoException
import com.anthropic.errors.AnthropicServiceException
import com.anthropic.helpers.MessageAccumulator
import com.anthropic.models.messages.CacheControlEphemeral
import com.anthropic.models.messages.ContentBlock
import com.anthropic.models.messages.ContentBlockParam
import com.anthropic.models.messages.MessageCreateParams
import com.anthropic.models.messages.MessageParam
import com.anthropic.models.messages.TextBlockParam
import com.anthropic.models.messages.Tool
import com.anthropic.models.messages.ToolResultBlockParam
import com.anthropic.models.messages.ToolUseBlockParam
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull

/** Clients for the Anthropic API, as chiro reads their keys. */
internal object AnthropicClients {
    /**
     * A client for Anthropic's own API with the keys chiro read from the environment (a key from a
     * file included), or for an Anthropic API at [baseUrl], which gets only its own [key], never
     * Anthropic's.
     */
    fun of(
        env: Environment,
        baseUrl: String? = null,
        key: String? = null,
    ): AnthropicClient =
        if (baseUrl != null) {
            AnthropicOkHttpClient
                .builder()
                .baseUrl(baseUrl)
                .apply { key?.let { apiKey(it) } }
                .build()
        } else {
            AnthropicOkHttpClient
                .builder()
                .fromEnv()
                .apply {
                    env["ANTHROPIC_API_KEY"]?.let { apiKey(it) }
                    env["ANTHROPIC_AUTH_TOKEN"]?.let { authToken(it) }
                }.build()
        }

    /** [element] as plain maps, lists and values, which the SDK turns into its own JSON. */
    fun plain(element: JsonElement): Any? =
        when (element) {
            is JsonNull -> null
            is JsonObject -> element.mapValues { plain(it.value) }
            is JsonArray -> element.map { plain(it) }
            is JsonPrimitive ->
                if (element.isString) {
                    element.content
                } else {
                    element.booleanOrNull ?: element.longOrNull ?: element.doubleOrNull ?: element.contentOrNull
                }
        }
}

/**
 * A chat with tools at the Anthropic API, answered as a stream. While a question is being answered,
 * the model's own turns go back to it exactly as they came ([ChatMessage.native]): a model that
 * thinks before it answers must get its thinking back unchanged while it works with tools.
 *
 * The turns of earlier questions go back without their thinking. The API ties a thinking block to
 * the conversation as it stood when the model thought: the instructions, the tools and every
 * message before it. Between two questions chiro may change any of them (a new day in the
 * instructions, a tool a changed policy offers), and a block sent back after that is refused. The
 * oldest blocks may be left out, so every question starts without the thinking of the ones before.
 */
class AnthropicChat(
    private val model: String,
    private val env: Environment = Environment.current,
    private val baseUrl: String? = null,
    private val key: String? = null,
) : ChatModel {
    private val lazyClient = lazy { AnthropicClients.of(env, baseUrl, key) }
    private val client: AnthropicClient by lazyClient

    override fun reply(
        request: ChatRequest,
        onText: (String) -> Unit,
        stopped: () -> Boolean,
    ): ChatReply {
        val params =
            MessageCreateParams
                .builder()
                .model(model)
                .maxTokens(MAX_TOKENS)
                .system(request.system)
                .apply {
                    // Anthropic's own API keeps what a conversation sent before, so each further
                    // call of a turn costs less; another address may not know the field.
                    if (baseUrl == null) cacheControl(CacheControlEphemeral.builder().build())
                    request.tools.forEach { addTool(tool(it)) }
                    // The question that is being answered is the last one: what comes after it is its turn.
                    val asked = request.messages.indexOfLast { it.role == ChatMessage.USER }
                    request.messages.forEachIndexed { index, message ->
                        wire(message, thinking = index > asked)?.let { addMessage(it) }
                    }
                }.build()
        val accumulator = MessageAccumulator.create()
        try {
            client.messages().createStreaming(params).use { stream ->
                val events = stream.stream().iterator()
                while (events.hasNext()) {
                    if (stopped()) throw ChatStopped()
                    val event = events.next()
                    accumulator.accumulate(event)
                    event
                        .contentBlockDelta()
                        .flatMap { it.delta().text() }
                        .ifPresent { delta -> if (delta.text().isNotEmpty()) onText(delta.text()) }
                }
            }
        } catch (e: AnthropicServiceException) {
            throw ModelCallFailed(
                "HTTP ${e.statusCode()}",
                e.statusCode(),
                e,
                said =
                    ModelCallFailed.said(
                        runCatching { e.apiMessage().orElse(null) }.getOrNull(),
                        listOf(key, env["ANTHROPIC_API_KEY"], env["ANTHROPIC_AUTH_TOKEN"]),
                    ),
            )
        } catch (e: AnthropicIoException) {
            throw ModelCallFailed("network error (${(e.cause ?: e)::class.simpleName})", cause = e)
        } catch (e: AnthropicException) {
            throw ModelCallFailed("an answer chiro cannot read (${e::class.simpleName})", cause = e)
        }
        val message =
            try {
                accumulator.message()
            } catch (e: IllegalStateException) {
                throw ModelCallFailed("an answer that ended early", cause = e)
            }
        val usage = message.usage()
        val calls =
            message.content().mapNotNull { block ->
                block.toolUse().orElse(null)?.let { use ->
                    ToolCall(
                        id = use.id(),
                        name = use.name(),
                        input =
                            runCatching {
                                Json.parseToJsonElement(
                                    MAPPER.writeValueAsString(use._input()),
                                ) as? JsonObject
                            }.getOrNull() ?: JsonObject(emptyMap()),
                    )
                }
            }
        return ChatReply(
            message =
                ChatMessage(
                    role = ChatMessage.ASSISTANT,
                    text = message.content().mapNotNull { it.text().orElse(null)?.text() }.joinToString(""),
                    calls = calls,
                    native = Json.parseToJsonElement(MAPPER.writeValueAsString(message.content())),
                    nativeOf = Provider.TYPE_ANTHROPIC,
                ),
            stopReason = message.stopReason().orElse(null)?.asString(),
            // What the call read in all: what was new, what it wrote to the cache and what it read from it.
            inputTokens =
                usage.inputTokens() +
                    usage.cacheCreationInputTokens().orElse(0L) +
                    usage.cacheReadInputTokens().orElse(0L),
            outputTokens = usage.outputTokens(),
        )
    }

    private fun tool(tool: ChatTool): Tool =
        Tool
            .builder()
            .name(tool.name)
            .description(tool.description)
            .inputSchema(
                Tool.InputSchema
                    .builder()
                    .apply {
                        tool.inputSchema.forEach { (key, value) ->
                            when (key) {
                                "type" -> {}
                                "properties" ->
                                    properties(
                                        Tool.InputSchema.Properties
                                            .builder()
                                            .apply {
                                                (value as? JsonObject)?.forEach { (name, schema) ->
                                                    putAdditionalProperty(
                                                        name,
                                                        JsonValue.from(AnthropicClients.plain(schema)),
                                                    )
                                                }
                                            }.build(),
                                    )
                                "required" ->
                                    required(
                                        (value as? JsonArray)
                                            ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
                                            .orEmpty(),
                                    )
                                else -> putAdditionalProperty(key, JsonValue.from(AnthropicClients.plain(value)))
                            }
                        }
                    }.build(),
            ).build()

    /**
     * [message] as the API takes it: the model's own turns as they came, when this kind of provider
     * gave them, with their [thinking] or without. Null for a turn that then has nothing to send.
     */
    private fun wire(
        message: ChatMessage,
        thinking: Boolean,
    ): MessageParam? =
        when (message.role) {
            ChatMessage.TOOLS ->
                MessageParam.ofUserOfContentBlockParams(
                    message.results.map { result ->
                        ContentBlockParam.ofToolResult(
                            ToolResultBlockParam
                                .builder()
                                .toolUseId(result.id)
                                .content(result.text)
                                .isError(result.isError)
                                .build(),
                        )
                    },
                )
            ChatMessage.ASSISTANT ->
                (native(message, thinking) ?: rebuilt(message))
                    .takeIf { it.isNotEmpty() }
                    ?.let { MessageParam.ofAssistantOfContentBlockParams(it) }
            else -> MessageParam.ofUser(message.text)
        }

    private fun native(
        message: ChatMessage,
        thinking: Boolean,
    ): List<ContentBlockParam>? {
        val native = message.native?.takeIf { message.nativeOf == Provider.TYPE_ANTHROPIC } ?: return null
        return runCatching {
            val blocks: List<ContentBlock> = MAPPER.readValue(native.toString(), BLOCKS)
            blocks.filter { thinking || !(it.isThinking() || it.isRedactedThinking()) }.map { it.toParam() }
        }.getOrNull()?.takeIf { it.isNotEmpty() }
    }

    /** A turn another kind of provider gave, or one whose own form cannot be read: its text and its tool calls. */
    private fun rebuilt(message: ChatMessage): List<ContentBlockParam> =
        listOfNotNull(
            message.text.takeIf { it.isNotEmpty() }?.let {
                ContentBlockParam.ofText(TextBlockParam.builder().text(it).build())
            },
        ) +
            message.calls.map { call ->
                ContentBlockParam.ofToolUse(
                    ToolUseBlockParam
                        .builder()
                        .id(call.id)
                        .name(call.name)
                        .input(JsonValue.from(AnthropicClients.plain(call.input)))
                        .build(),
                )
            }

    override fun close() {
        if (lazyClient.isInitialized()) client.close()
    }

    companion object {
        /** Room for the model's thinking and a long answer; a stream has no timeout to fear. */
        private const val MAX_TOKENS = 32000L

        private val MAPPER = jsonMapper()
        private val BLOCKS = MAPPER.typeFactory.constructCollectionType(List::class.java, ContentBlock::class.java)
    }
}
