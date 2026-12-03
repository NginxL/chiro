package chiro.core.ai

import chiro.core.classify.ModelReply
import com.sun.net.httpserver.HttpServer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.net.InetSocketAddress
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The OpenAI-compatible adapter against a small server that plays the provider. */
class OpenAiModelTest {
    private data class Seen(
        val method: String,
        val path: String,
        val authorization: String?,
        val body: JsonObject?,
    )

    private val seen = mutableListOf<Seen>()

    /** What the provider answers to each request, in turn: a status and a body. */
    private val answers = ArrayDeque<Pair<Int, String>>()

    private val server =
        HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/") { exchange ->
                val text = exchange.requestBody.readAllBytes().decodeToString()
                seen +=
                    Seen(
                        exchange.requestMethod,
                        exchange.requestURI.path,
                        exchange.requestHeaders.getFirst("Authorization"),
                        text.takeIf { it.isNotEmpty() }?.let { Json.parseToJsonElement(it).jsonObject },
                    )
                val (status, body) = answers.removeFirst()
                val bytes = body.encodeToByteArray()
                exchange.sendResponseHeaders(status, bytes.size.toLong())
                exchange.responseBody.use { it.write(bytes) }
            }
            start()
        }
    private val base = "http://127.0.0.1:${server.address.port}/v1/"

    @AfterTest
    fun stop() {
        server.stop(0)
    }

    private val schema =
        buildJsonObject {
            put("type", "object")
            putJsonObject("properties") {
                putJsonObject("n") { put("type", "integer") }
                putJsonObject("id") {
                    put("type", "string")
                    putJsonArray("enum") {
                        add(Json.parseToJsonElement("\"a\""))
                        add(Json.parseToJsonElement("\"new\""))
                    }
                }
                putJsonObject("name") { put("type", "string") }
            }
            putJsonArray("required") {
                add(Json.parseToJsonElement("\"n\""))
                add(Json.parseToJsonElement("\"id\""))
            }
        }

    private fun completion(
        content: String?,
        finish: String = "stop",
        refusal: String? = null,
    ): String =
        buildJsonObject {
            putJsonArray("choices") {
                add(
                    buildJsonObject {
                        put("finish_reason", finish)
                        putJsonObject("message") {
                            put("role", "assistant")
                            put("content", content)
                            refusal?.let { put("refusal", it) }
                        }
                    },
                )
            }
            putJsonObject("usage") {
                put("prompt_tokens", 120)
                put("completion_tokens", 7)
            }
        }.toString()

    @Test
    fun `a call asks for the schema, sends the key as a bearer, and brings the reply as it came`() {
        answers += 200 to completion("""{"n":1,"id":"a"}""")
        val reply = OpenAiModel(base, "sk-test-key", "small-model").use { it.answer("the system", "the user", schema) }

        assertEquals(ModelReply("""{"n":1,"id":"a"}""", "end_turn", 120, 7), reply)
        val call = seen.single()
        assertEquals("POST", call.method)
        assertEquals("/v1/chat/completions", call.path)
        assertEquals("Bearer sk-test-key", call.authorization)
        val body = call.body!!
        assertEquals("small-model", body["model"]!!.jsonPrimitive.content)
        assertEquals(
            listOf("system" to "the system", "user" to "the user"),
            body["messages"]!!.jsonArray.map {
                it.jsonObject["role"]!!.jsonPrimitive.content to it.jsonObject["content"]!!.jsonPrimitive.content
            },
        )
        val format = body["response_format"]!!.jsonObject
        assertEquals("json_schema", format["type"]!!.jsonPrimitive.content)
        val sent = format["json_schema"]!!.jsonObject
        assertEquals("true", sent["strict"]!!.jsonPrimitive.content)
        // Strict output: every property required, the optional one nullable, nothing else allowed.
        val strict = sent["schema"]!!.jsonObject
        assertEquals(listOf("n", "id", "name"), strict["required"]!!.jsonArray.map { it.jsonPrimitive.content })
        assertEquals("false", strict["additionalProperties"]!!.jsonPrimitive.content)
        val properties = strict["properties"]!!.jsonObject
        assertEquals("""{"type":["string","null"]}""", properties["name"].toString())
        assertEquals("""{"type":"integer"}""", properties["n"].toString())
        assertEquals("""{"type":"string","enum":["a","new"]}""", properties["id"].toString())
    }

    @Test
    fun `a server without a key gets no authorization header`() {
        answers += 200 to completion("{}")
        OpenAiModel(base, null, "local-model").use { it.answer("s", "u", schema) }
        assertNull(seen.single().authorization)
    }

    @Test
    fun `a provider that refuses a schema is asked for a JSON object, and stays with it`() {
        answers += 400 to """{"error":{"message":"response_format json_schema is not supported"}}"""
        answers += 200 to completion("""{"n":1,"id":"a"}""")
        answers += 200 to completion("""{"n":2,"id":"a"}""")
        OpenAiModel(base, null, "old-model").use { model ->
            assertEquals("""{"n":1,"id":"a"}""", model.answer("the system", "u", schema).text)
            assertEquals("""{"n":2,"id":"a"}""", model.answer("the system", "u", schema).text)
        }
        assertEquals(3, seen.size)
        val types =
            seen.map {
                it.body!!["response_format"]!!
                    .jsonObject["type"]!!
                    .jsonPrimitive.content
            }
        assertEquals(listOf("json_schema", "json_object", "json_object"), types)
        // The schema travels in the prompt instead.
        val system =
            seen[1]
                .body!!["messages"]!!
                .jsonArray
                .first()
                .jsonObject["content"]!!
                .jsonPrimitive.content
        assertTrue(system.startsWith("the system\n\nAnswer with one JSON object"), system)
        assertTrue(schema.toString() in system)
    }

    @Test
    fun `a provider that refuses both fails the call and says so`() {
        answers += 422 to "{}"
        answers += 400 to "{}"
        val failed =
            assertFailsWith<ModelCallFailed> {
                OpenAiModel(base, null, "plain-model").use { it.answer("s", "u", schema) }
            }
        assertEquals("the provider takes neither json_schema nor json_object (HTTP 400)", failed.reason)
    }

    @Test
    fun `a failed call names its status and never the provider's words`() {
        answers += 401 to """{"error":{"message":"Incorrect API key provided: sk-test-key"}}"""
        val failed =
            assertFailsWith<ModelCallFailed> {
                OpenAiModel(base, "sk-test-key", "m").use { it.answer("s", "u", schema) }
            }
        assertEquals("HTTP 401", failed.reason)
        assertEquals(401, failed.status)
        assertFalse("sk-test-key" in failed.toString())
        // One call: a status that is no refusal of the format is not tried again.
        assertEquals(1, seen.size)
    }

    @Test
    fun `nothing listening is a network error`() {
        server.stop(0)
        val failed =
            assertFailsWith<ModelCallFailed> {
                OpenAiModel(base, null, "m").use { it.answer("s", "u", schema) }
            }
        assertTrue(failed.reason.startsWith("network error ("), failed.reason)
    }

    @Test
    fun `why the model stopped is told in chiro's words`() {
        answers += 200 to completion("""{"n":1""", finish = "length")
        answers += 200 to completion(null, finish = "stop", refusal = "I cannot help with that.")
        answers += 200 to completion("", finish = "content_filter")
        OpenAiModel(base, null, "m").use { model ->
            assertEquals(ModelReply.MAX_TOKENS, model.answer("s", "u", schema).stopReason)
            val refused = model.answer("s", "u", schema)
            assertEquals(ModelReply.REFUSAL, refused.stopReason)
            assertEquals("", refused.text)
            assertEquals(ModelReply.REFUSAL, model.answer("s", "u", schema).stopReason)
        }
    }

    @Test
    fun `the model list is a GET that sends nothing but the key`() {
        answers += 200 to """{"object":"list","data":[{"id":"model-b"},{"id":"model-a"}]}"""
        val models = OpenAiModel(base, "sk-test-key", "").use { it.models() }
        assertEquals(listOf("model-b", "model-a"), models)
        val call = seen.single()
        assertEquals("GET", call.method)
        assertEquals("/v1/models", call.path)
        assertEquals("Bearer sk-test-key", call.authorization)
        assertNull(call.body)
    }

    @Test
    fun `a reply in a code fence still reads as JSON`() {
        val fenced = ModelReply("```json\n{\"answers\": []}\n```")
        assertEquals("""{"answers":[]}""", fenced.json().toString())
        assertNull(ModelReply("Sure! Here you go.").json())
    }
}
