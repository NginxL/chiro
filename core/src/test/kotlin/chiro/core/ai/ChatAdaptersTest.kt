package chiro.core.ai

import com.sun.net.httpserver.HttpServer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import java.net.InetSocketAddress
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The two chat adapters against a small server that plays the provider and answers as a stream. */
class ChatAdaptersTest {
    private data class Seen(
        val path: String,
        val authorization: String?,
        val apiKey: String?,
        val body: JsonObject,
    )

    private val seen = mutableListOf<Seen>()

    /** What the provider answers to each request, in turn: a status and a body of server-sent events. */
    private val answers = ArrayDeque<Pair<Int, String>>()

    private val server =
        HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/") { exchange ->
                val text = exchange.requestBody.readAllBytes().decodeToString()
                seen +=
                    Seen(
                        exchange.requestURI.path,
                        exchange.requestHeaders.getFirst("Authorization"),
                        // The SDK chooses the header a key travels in.
                        exchange.requestHeaders.getFirst("X-Api-Key")
                            ?: exchange.requestHeaders.getFirst("Authorization")?.removePrefix("Bearer "),
                        Json.parseToJsonElement(text).jsonObject,
                    )
                val (status, body) = answers.removeFirst()
                val bytes = body.encodeToByteArray()
                exchange.responseHeaders.add(
                    "Content-Type",
                    if (status ==
                        200
                    ) {
                        "text/event-stream"
                    } else {
                        "application/json"
                    },
                )
                exchange.sendResponseHeaders(status, bytes.size.toLong())
                exchange.responseBody.use { it.write(bytes) }
            }
            start()
        }
    private val address = "http://127.0.0.1:${server.address.port}"

    @AfterTest
    fun stop() {
        server.stop(0)
    }

    private val search =
        ChatTool(
            "search",
            "Searches the archive.",
            buildJsonObject {
                put("type", "object")
                putJsonObject("properties") { putJsonObject("query") { put("type", "string") } }
                put("required", Json.parseToJsonElement("[\"query\"]"))
                put("additionalProperties", false)
            },
        )

    private fun events(vararg data: String) = data.joinToString("") { "data: $it\n\n" }

    @Test
    fun `an OpenAI-compatible chat streams text, collects tool calls and counts tokens`() {
        answers +=
            200 to
            events(
                """{"choices":[{"delta":{"role":"assistant","content":"Ich "}}]}""",
                """{"choices":[{"delta":{"content":"suche."}}]}""",
                """{"choices":[{"delta":{"tool_calls":[{"index":0,"id":"call_a","function":{"name":"search","arguments":"{\"que"}}]}}]}""",
                """{"choices":[{"delta":{"tool_calls":[{"index":0,"function":{"arguments":"ry\":\"Strom\"}"}}]}}]}""",
                """{"choices":[{"delta":{},"finish_reason":"tool_calls"}]}""",
                """{"choices":[],"usage":{"prompt_tokens":41,"completion_tokens":9}}""",
                "[DONE]",
            )
        val text = StringBuilder()
        val reply =
            OpenAiChat("$address/v1/", "sk-invented", "test-model").use {
                it.reply(
                    ChatRequest(
                        "Be brief.",
                        listOf(ChatMessage(ChatMessage.USER, "Was zahle ich für Strom?")),
                        listOf(search),
                    ),
                    onText = { delta -> text.append(delta) },
                )
            }

        assertEquals("Ich suche.", text.toString())
        assertEquals("Ich suche.", reply.message.text)
        assertEquals(
            listOf(ToolCall("call_a", "search", JsonObject(mapOf("query" to JsonPrimitive("Strom"))))),
            reply.message.calls,
        )
        assertEquals(ChatReply.TOOL_USE, reply.stopReason)
        assertEquals(41, reply.inputTokens)
        assertEquals(9, reply.outputTokens)

        val sent = seen.single()
        assertEquals("/v1/chat/completions", sent.path)
        assertEquals("Bearer sk-invented", sent.authorization)
        assertEquals("true", sent.body["stream"].toString())
        assertEquals(
            listOf("system" to "Be brief.", "user" to "Was zahle ich für Strom?"),
            sent.body["messages"]!!.jsonArray.map {
                it.jsonObject["role"]!!.jsonPrimitive.content to it.jsonObject["content"]!!.jsonPrimitive.content
            },
        )
        val tool =
            sent.body["tools"]!!
                .jsonArray
                .single()
                .jsonObject["function"]!!
                .jsonObject
        assertEquals("search", tool["name"]!!.jsonPrimitive.content)
        assertEquals(search.inputSchema, tool["parameters"])
    }

    @Test
    fun `an OpenAI-compatible chat sends the model's tool calls and their answers back`() {
        answers += 200 to events("""{"choices":[{"delta":{"content":"12 Cent."},"finish_reason":"stop"}]}""", "[DONE]")
        val history =
            listOf(
                ChatMessage(ChatMessage.USER, "Strom?"),
                ChatMessage(
                    ChatMessage.ASSISTANT,
                    calls = listOf(ToolCall("call_a", "search", JsonObject(mapOf("query" to JsonPrimitive("Strom"))))),
                ),
                ChatMessage(ChatMessage.TOOLS, results = listOf(ToolResult("call_a", "{\"results\":[]}"))),
            )
        val reply = OpenAiChat(address, null, "test-model").use { it.reply(ChatRequest("s", history)) }

        assertEquals("12 Cent.", reply.message.text)
        assertEquals("end_turn", reply.stopReason)
        assertNull(reply.inputTokens)
        val sent = seen.single()
        // A local server that asks for no key gets no Authorization header.
        assertNull(sent.authorization)
        val messages = sent.body["messages"]!!.jsonArray.map { it.jsonObject }
        assertEquals(listOf("system", "user", "assistant", "tool"), messages.map { it["role"]!!.jsonPrimitive.content })
        val call =
            messages[2]["tool_calls"]!!
                .jsonArray
                .single()
                .jsonObject
        assertEquals("call_a", call["id"]!!.jsonPrimitive.content)
        assertEquals("{\"query\":\"Strom\"}", call["function"]!!.jsonObject["arguments"]!!.jsonPrimitive.content)
        assertEquals("call_a", messages[3]["tool_call_id"]!!.jsonPrimitive.content)
        assertFalse("tools" in sent.body)
    }

    @Test
    fun `an OpenAI-compatible provider that refuses stream_options is asked again without them`() {
        answers += 400 to """{"error":{"message":"unknown field stream_options"}}"""
        answers += 200 to events("""{"choices":[{"delta":{"content":"Ja."},"finish_reason":"stop"}]}""", "[DONE]")
        answers += 200 to events("""{"choices":[{"delta":{"content":"Nein."},"finish_reason":"length"}]}""", "[DONE]")
        OpenAiChat(address, null, "test-model").use { chat ->
            val request = ChatRequest("s", listOf(ChatMessage(ChatMessage.USER, "?")))
            assertEquals("Ja.", chat.reply(request).message.text)
            // It stays with what the provider took.
            assertEquals(ChatReply.MAX_TOKENS, chat.reply(request).stopReason)
        }
        assertEquals(listOf(true, false, false), seen.map { "stream_options" in it.body })
    }

    @Test
    fun `a failed call says a status, and beside it what the provider said, without the key`() {
        answers += 401 to """{"error":{"message":"invalid key sk-invented\nfor model test-model"}}"""
        answers += 404 to """{"error":"model 'test-model' not found"}"""
        answers += 502 to "<html><body>Bad gateway</body></html>"
        OpenAiChat(address, "sk-invented", "test-model").use { chat ->
            val request = ChatRequest("s", listOf(ChatMessage(ChatMessage.USER, "Was zahle ich?")))
            val refused = assertFailsWith<ModelCallFailed> { chat.reply(request) }
            // The reason is what the audit log keeps: the status alone.
            assertEquals("HTTP 401", refused.reason)
            assertEquals(401, refused.status)
            assertEquals("invalid key (key) for model test-model", refused.said)
            // A server that names its error as plain text.
            assertEquals("model 'test-model' not found", assertFailsWith<ModelCallFailed> { chat.reply(request) }.said)
            // A body that is no such JSON is not shown.
            val gateway = assertFailsWith<ModelCallFailed> { chat.reply(request) }
            assertEquals("HTTP 502", gateway.reason)
            assertNull(gateway.said)
        }
    }

    @Test
    fun `what a provider said is shown on one line, short, and without anything that looks like a key`() {
        assertNull(ModelCallFailed.said(null))
        assertNull(ModelCallFailed.said(" \n "))
        assertEquals(
            "Incorrect API key provided: (key). Sent as (key)",
            ModelCallFailed.said("Incorrect API key provided:\tsk-proj-****abcd.\r\nSent as Bearer geheim-erfunden"),
        )
        assertEquals(
            "token (key) is not known",
            ModelCallFailed.said("token erfunden-4711 is not known", listOf("erfunden-4711")),
        )
        // A short value is not looked for: it would mask ordinary words.
        assertEquals("model abc not found", ModelCallFailed.said("model abc not found", listOf("abc", null)))
        val long = ModelCallFailed.said("zu lang ".repeat(100))!!
        assertEquals(ModelCallFailed.MOST_SAID + 1, long.length)
        assertTrue(long.endsWith("…"))
    }

    @Test
    fun `a stopped call ends at once`() {
        answers +=
            200 to
            events(
                """{"choices":[{"delta":{"content":"Lang "}}]}""",
                """{"choices":[{"delta":{"content":"lang"}}]}""",
            )
        assertFailsWith<ChatStopped> {
            OpenAiChat(address, null, "test-model").use {
                it.reply(ChatRequest("s", listOf(ChatMessage(ChatMessage.USER, "?"))), stopped = { true })
            }
        }
    }

    private fun anthropic(vararg data: String) =
        data.joinToString("") {
            "event: ${Json.parseToJsonElement(it).jsonObject["type"]!!.jsonPrimitive.content}\ndata: $it\n\n"
        }

    private val toolTurn =
        anthropic(
            """{"type":"message_start","message":{"id":"msg_1","type":"message","role":"assistant","model":"test-model","content":[],"stop_reason":null,"stop_sequence":null,"usage":{"input_tokens":12,"output_tokens":1,"cache_creation_input_tokens":3,"cache_read_input_tokens":5}}}""",
            """{"type":"content_block_start","index":0,"content_block":{"type":"thinking","thinking":"","signature":""}}""",
            """{"type":"content_block_delta","index":0,"delta":{"type":"thinking_delta","thinking":"Erst suchen."}}""",
            """{"type":"content_block_delta","index":0,"delta":{"type":"signature_delta","signature":"sig-invented"}}""",
            """{"type":"content_block_stop","index":0}""",
            """{"type":"content_block_start","index":1,"content_block":{"type":"text","text":""}}""",
            """{"type":"content_block_delta","index":1,"delta":{"type":"text_delta","text":"Ich "}}""",
            """{"type":"content_block_delta","index":1,"delta":{"type":"text_delta","text":"suche."}}""",
            """{"type":"content_block_stop","index":1}""",
            """{"type":"content_block_start","index":2,"content_block":{"type":"tool_use","id":"toolu_a","name":"search","input":{}}}""",
            """{"type":"content_block_delta","index":2,"delta":{"type":"input_json_delta","partial_json":"{\"query\":"}}""",
            """{"type":"content_block_delta","index":2,"delta":{"type":"input_json_delta","partial_json":"\"Strom\"}"}}""",
            """{"type":"content_block_stop","index":2}""",
            """{"type":"message_delta","delta":{"stop_reason":"tool_use","stop_sequence":null},"usage":{"output_tokens":20}}""",
            """{"type":"message_stop"}""",
        )

    @Test
    fun `an Anthropic chat streams text, collects tool calls and gets its own turn back as it came`() {
        answers += 200 to toolTurn
        answers +=
            200 to
            anthropic(
                """{"type":"message_start","message":{"id":"msg_2","type":"message","role":"assistant","model":"test-model","content":[],"stop_reason":null,"stop_sequence":null,"usage":{"input_tokens":30,"output_tokens":1}}}""",
                """{"type":"content_block_start","index":0,"content_block":{"type":"text","text":""}}""",
                """{"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"12 Cent."}}""",
                """{"type":"content_block_stop","index":0}""",
                """{"type":"message_delta","delta":{"stop_reason":"end_turn","stop_sequence":null},"usage":{"output_tokens":4}}""",
                """{"type":"message_stop"}""",
            )
        val question = ChatMessage(ChatMessage.USER, "Was zahle ich für Strom?")
        AnthropicChat("test-model", baseUrl = address, key = "key-invented").use { chat ->
            val text = StringBuilder()
            val first =
                chat.reply(
                    ChatRequest("Be brief.", listOf(question), listOf(search)),
                    onText = { text.append(it) },
                )

            assertEquals("Ich suche.", text.toString())
            assertEquals("Ich suche.", first.message.text)
            assertEquals(
                listOf(ToolCall("toolu_a", "search", JsonObject(mapOf("query" to JsonPrimitive("Strom"))))),
                first.message.calls,
            )
            assertEquals("tool_use", first.stopReason)
            // What was new, written to the cache and read from it, together.
            assertEquals(20, first.inputTokens)
            assertEquals(20, first.outputTokens)
            assertEquals(Provider.TYPE_ANTHROPIC, first.message.nativeOf)

            val second =
                chat.reply(
                    ChatRequest(
                        "Be brief.",
                        listOf(
                            question,
                            first.message,
                            ChatMessage(ChatMessage.TOOLS, results = listOf(ToolResult("toolu_a", "{\"results\":[]}"))),
                        ),
                        listOf(search),
                    ),
                )
            assertEquals("12 Cent.", second.message.text)
            assertEquals("end_turn", second.stopReason)
            assertTrue(second.message.calls.isEmpty())
        }

        val (one, two) = seen
        assertEquals("/v1/messages", one.path)
        assertEquals("key-invented", one.apiKey)
        assertEquals("Be brief.", one.body["system"]!!.jsonPrimitive.content)
        val tool =
            one.body["tools"]!!
                .jsonArray
                .single()
                .jsonObject
        assertEquals("search", tool["name"]!!.jsonPrimitive.content)
        assertEquals(
            "string",
            tool["input_schema"]!!
                .jsonObject["properties"]!!
                .jsonObject["query"]!!
                .jsonObject["type"]!!
                .jsonPrimitive.content,
        )
        assertEquals("false", tool["input_schema"]!!.jsonObject["additionalProperties"].toString())
        // Another address is not sent what only Anthropic's own API is known to take.
        assertFalse("cache_control" in one.body)

        val messages = two.body["messages"]!!.jsonArray.map { it.jsonObject }
        assertEquals(listOf("user", "assistant", "user"), messages.map { it["role"]!!.jsonPrimitive.content })
        val own = messages[1]["content"]!!.jsonArray.map { it.jsonObject }
        assertEquals(listOf("thinking", "text", "tool_use"), own.map { it["type"]!!.jsonPrimitive.content })
        assertEquals("Erst suchen.", own[0]["thinking"]!!.jsonPrimitive.content)
        assertEquals("sig-invented", own[0]["signature"]!!.jsonPrimitive.content)
        assertEquals("{\"query\":\"Strom\"}", own[2]["input"].toString())
        val result =
            messages[2]["content"]!!
                .jsonArray
                .single()
                .jsonObject
        assertEquals("tool_result", result["type"]!!.jsonPrimitive.content)
        assertEquals("toolu_a", result["tool_use_id"]!!.jsonPrimitive.content)
    }

    @Test
    fun `an Anthropic chat rebuilds a turn another kind of provider gave`() {
        answers +=
            200 to
            anthropic(
                """{"type":"message_start","message":{"id":"msg_3","type":"message","role":"assistant","model":"test-model","content":[],"stop_reason":null,"stop_sequence":null,"usage":{"input_tokens":3,"output_tokens":1}}}""",
                """{"type":"message_delta","delta":{"stop_reason":"end_turn","stop_sequence":null},"usage":{"output_tokens":1}}""",
                """{"type":"message_stop"}""",
            )
        val history =
            listOf(
                ChatMessage(ChatMessage.USER, "Strom?"),
                ChatMessage(
                    ChatMessage.ASSISTANT,
                    text = "Ich suche.",
                    calls = listOf(ToolCall("call_a", "search", JsonObject(mapOf("query" to JsonPrimitive("Strom"))))),
                ),
                ChatMessage(ChatMessage.TOOLS, results = listOf(ToolResult("call_a", "nichts", isError = true))),
            )
        AnthropicChat("test-model", baseUrl = address, key = "key-invented").use { it.reply(ChatRequest("s", history)) }

        val messages =
            seen
                .single()
                .body["messages"]!!
                .jsonArray
                .map { it.jsonObject }
        val own = messages[1]["content"]!!.jsonArray.map { it.jsonObject }
        assertEquals(listOf("text", "tool_use"), own.map { it["type"]!!.jsonPrimitive.content })
        assertEquals("call_a", own[1]["id"]!!.jsonPrimitive.content)
        assertEquals(
            "true",
            messages[2]["content"]!!
                .jsonArray
                .single()
                .jsonObject["is_error"]
                .toString(),
        )
    }

    /** A turn as Anthropic's API gave it: [blocks] are its content. */
    private fun own(
        text: String,
        calls: List<ToolCall>,
        blocks: String,
    ) = ChatMessage(
        ChatMessage.ASSISTANT,
        text = text,
        calls = calls,
        native = Json.parseToJsonElement(blocks),
        nativeOf = Provider.TYPE_ANTHROPIC,
    )

    @Test
    fun `an Anthropic chat sends the turns of earlier questions without their thinking`() {
        val answer =
            anthropic(
                """{"type":"message_start","message":{"id":"msg_4","type":"message","role":"assistant","model":"test-model","content":[],"stop_reason":null,"stop_sequence":null,"usage":{"input_tokens":3,"output_tokens":1}}}""",
                """{"type":"message_delta","delta":{"stop_reason":"end_turn","stop_sequence":null},"usage":{"output_tokens":1}}""",
                """{"type":"message_stop"}""",
            )
        answers += 200 to answer
        val search = ToolCall("toolu_a", "search", JsonObject(mapOf("query" to JsonPrimitive("Strom"))))
        val again = ToolCall("toolu_b", "search", JsonObject(mapOf("query" to JsonPrimitive("Gas"))))
        val history =
            listOf(
                ChatMessage(ChatMessage.USER, "Was zahle ich für Strom?"),
                own(
                    "Ich suche.",
                    listOf(search),
                    """[{"type":"thinking","thinking":"Erst suchen.","signature":"sig-1"},
                        {"type":"text","text":"Ich suche."},
                        {"type":"tool_use","id":"toolu_a","name":"search","input":{"query":"Strom"}}]""",
                ),
                ChatMessage(ChatMessage.TOOLS, results = listOf(ToolResult("toolu_a", "{\"results\":[]}"))),
                // A turn that held nothing but thinking: without it, there is nothing of it to send.
                own("", emptyList(), """[{"type":"redacted_thinking","data":"data-invented"}]"""),
                own(
                    "12 Cent.",
                    emptyList(),
                    """[{"type":"thinking","thinking":"Fertig.","signature":"sig-2"},{"type":"text","text":"12 Cent."}]""",
                ),
                ChatMessage(ChatMessage.USER, "Und für Gas?"),
                own(
                    "",
                    listOf(again),
                    """[{"type":"thinking","thinking":"Wieder suchen.","signature":"sig-3"},
                        {"type":"redacted_thinking","data":"data-invented"},
                        {"type":"tool_use","id":"toolu_b","name":"search","input":{"query":"Gas"}}]""",
                ),
                ChatMessage(ChatMessage.TOOLS, results = listOf(ToolResult("toolu_b", "{\"results\":[]}"))),
            )
        AnthropicChat("test-model", baseUrl = address, key = "key-invented").use { it.reply(ChatRequest("s", history)) }

        val messages =
            seen
                .single()
                .body["messages"]!!
                .jsonArray
                .map { it.jsonObject }
        assertEquals(
            listOf("user", "assistant", "user", "assistant", "user", "assistant", "user"),
            messages.map { it["role"]!!.jsonPrimitive.content },
        )

        fun blocks(index: Int) = messages[index]["content"]!!.jsonArray.map { it.jsonObject }

        fun types(index: Int) = blocks(index).map { it["type"]!!.jsonPrimitive.content }
        // The first question's turns keep their text and their tool calls.
        assertEquals(listOf("text", "tool_use"), types(1))
        assertEquals("toolu_a", blocks(1)[1]["id"]!!.jsonPrimitive.content)
        assertEquals(listOf("text"), types(3))
        // The turn of the question that is being answered goes back as it came.
        assertEquals(listOf("thinking", "redacted_thinking", "tool_use"), types(5))
        assertEquals("sig-3", blocks(5)[0]["signature"]!!.jsonPrimitive.content)
        assertEquals("data-invented", blocks(5)[1]["data"]!!.jsonPrimitive.content)
    }

    @Test
    fun `a failed Anthropic call says a status, and beside it what the provider said`() {
        answers +=
            400 to
            """{"type":"error","error":{"type":"invalid_request_error","message":"messages.1.content.0: Invalid `signature` in `thinking` block. Sent with key-invented."}}"""
        val failed =
            assertFailsWith<ModelCallFailed> {
                AnthropicChat("test-model", baseUrl = address, key = "key-invented").use {
                    it.reply(ChatRequest("s", listOf(ChatMessage(ChatMessage.USER, "Was zahle ich?"))))
                }
            }
        assertEquals("HTTP 400", failed.reason)
        assertEquals(400, failed.status)
        assertEquals("messages.1.content.0: Invalid `signature` in `thinking` block. Sent with (key).", failed.said)
    }
}
