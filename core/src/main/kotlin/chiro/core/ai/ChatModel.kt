package chiro.core.ai

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

/** A tool a chat model may call: one of the gateway's, by its name and JSON schema. */
data class ChatTool(
    val name: String,
    val description: String,
    val inputSchema: JsonObject,
)

/** One tool call a model asked for. */
@Serializable
data class ToolCall(
    /** The provider's id for the call, which its result answers. */
    val id: String,
    val name: String,
    /** The arguments as the model gave them; empty when they were not a JSON object. */
    val input: JsonObject = JsonObject(emptyMap()),
)

/** What a tool call answered, as the model gets it. */
@Serializable
data class ToolResult(
    val id: String,
    val text: String,
    val isError: Boolean = false,
)

/**
 * One message of a conversation as chiro keeps it and as a provider gets it: what you wrote, what
 * the model answered (text and the tool calls it asked for), or the answers to those calls.
 */
@Serializable
data class ChatMessage(
    /** [USER], [ASSISTANT] or [TOOLS]. */
    val role: String,
    val text: String = "",
    /** For [ASSISTANT]: the tool calls it asked for. */
    val calls: List<ToolCall> = emptyList(),
    /** For [TOOLS]: the answers to the calls of the message before. */
    val results: List<ToolResult> = emptyList(),
    /**
     * For [ASSISTANT]: the message as its provider gave it, which only the same kind of provider
     * reads again ([nativeOf]). Some models must get their own turns back exactly, with parts chiro
     * does not show.
     */
    val native: JsonElement? = null,
    /** The provider type [native] came from. */
    val nativeOf: String? = null,
) {
    companion object {
        const val USER = "user"
        const val ASSISTANT = "assistant"
        const val TOOLS = "tools"
    }
}

/** One call to a chat model: everything it gets. */
data class ChatRequest(
    val system: String,
    val messages: List<ChatMessage>,
    val tools: List<ChatTool> = emptyList(),
)

/** What one call brought back. */
data class ChatReply(
    /** The message to keep and to send again with the next call. */
    val message: ChatMessage,
    /** `end_turn`, `tool_use`, `max_tokens`, `refusal`, or what the provider said. */
    val stopReason: String? = null,
    val inputTokens: Long? = null,
    val outputTokens: Long? = null,
) {
    companion object {
        const val TOOL_USE = "tool_use"
        const val MAX_TOKENS = "max_tokens"
        const val REFUSAL = "refusal"
    }
}

/** A call that was stopped while its answer came in. */
class ChatStopped : RuntimeException("stopped")

/**
 * A model that answers a conversation and may ask for tool calls. One call per [reply]; the loop
 * that runs the tools and calls again is chiro's.
 */
interface ChatModel : AutoCloseable {
    /**
     * Why no call starts now, as sentences for the owner: its provider's monthly budget is used
     * up. Null when a call may start. Asked before a call, so that nothing is recorded as sent.
     */
    fun refusal(): String? = null

    /**
     * Answers [request]. [onText] gets the answer's text as it comes in; [stopped] is asked while
     * it does, and a true ends the call with [ChatStopped]. Throws [ModelCallFailed] when the
     * provider brought nothing back.
     */
    fun reply(
        request: ChatRequest,
        onText: (String) -> Unit = {},
        stopped: () -> Boolean = { false },
    ): ChatReply

    override fun close() {}
}
