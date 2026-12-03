package chiro.core.ai

import chiro.core.classify.ClassifierModel
import chiro.core.classify.ModelReply
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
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

/**
 * A model behind an OpenAI-compatible chat-completions API: OpenAI, OpenRouter, Mistral, Groq,
 * Ollama, LM Studio and the like. Spoken with the JDK's HTTP client, which follows no redirect, so
 * a key only ever goes to the address in the settings.
 *
 * Structured output is asked for as `response_format: json_schema`. A provider that refuses that
 * (HTTP 400 or 422) is asked once more for a `json_object`, with the schema in the prompt, and
 * this model then stays with it. One that refuses both fails the call, saying so.
 */
class OpenAiModel(
    baseUrl: String,
    private val key: String?,
    private val model: String,
    private val http: HttpClient = HttpClient.newBuilder().connectTimeout(CONNECT_TIMEOUT).build(),
    private val timeout: Duration = TIMEOUT,
) : ClassifierModel,
    AutoCloseable {
    private val endpoint = URI("${baseUrl.trimEnd('/')}/chat/completions")
    private val models = URI("${baseUrl.trimEnd('/')}/models")

    /** Whether this provider and model take a JSON schema; false once they refused one. */
    @Volatile
    private var takesSchema = true

    override fun answer(
        system: String,
        user: String,
        schema: JsonObject,
    ): ModelReply {
        if (takesSchema) {
            try {
                return reply(post(body(system, user, schemaFormat(schema))))
            } catch (e: ModelCallFailed) {
                if (e.status !in REFUSED) throw e
                takesSchema = false
            }
        }
        val prompted = "$system\n\n$JSON_OBJECT_PROMPT\n$schema"
        try {
            return reply(post(body(prompted, user, JSON_OBJECT)))
        } catch (e: ModelCallFailed) {
            if (e.status !in REFUSED) throw e
            throw ModelCallFailed("the provider takes neither json_schema nor json_object (HTTP ${e.status})", e.status)
        }
    }

    private fun body(
        system: String,
        user: String,
        format: JsonObject,
    ): JsonObject =
        buildJsonObject {
            put("model", model)
            putJsonArray("messages") {
                add(
                    buildJsonObject {
                        put("role", "system")
                        put("content", system)
                    },
                )
                add(
                    buildJsonObject {
                        put("role", "user")
                        put("content", user)
                    },
                )
            }
            put("response_format", format)
        }

    /** The ids of the models this API offers, which sends no document text: a check of address and key. */
    fun models(): List<String> =
        (send(HttpRequest.newBuilder(models).timeout(CHECK_TIMEOUT).GET())["data"] as? JsonArray)
            ?.mapNotNull { ((it as? JsonObject)?.get("id") as? JsonPrimitive)?.contentOrNull }
            ?: throw ModelCallFailed("an answer without a list of models")

    private fun post(body: JsonObject): JsonObject =
        send(
            HttpRequest
                .newBuilder(endpoint)
                .timeout(timeout)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body.toString())),
        )

    private fun send(builder: HttpRequest.Builder): JsonObject {
        val request = builder.apply { key?.let { header("Authorization", "Bearer $it") } }.build()
        val response =
            try {
                http.send(request, HttpResponse.BodyHandlers.ofString())
            } catch (e: IOException) {
                throw ModelCallFailed("network error (${e::class.simpleName})", cause = e)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                throw ModelCallFailed("interrupted", cause = e)
            }
        if (response.statusCode() !in 200..299) {
            // Never the body: an API's error may quote what was sent.
            throw ModelCallFailed("HTTP ${response.statusCode()}", response.statusCode())
        }
        return runCatching { Json.parseToJsonElement(response.body()).jsonObject }.getOrNull()
            ?: throw ModelCallFailed("an answer that is not the API's JSON")
    }

    /** The first choice's text as it came, why it stopped in chiro's words, and the call's tokens. */
    private fun reply(answer: JsonObject): ModelReply {
        val choice =
            (answer["choices"] as? JsonArray)?.firstOrNull() as? JsonObject
                ?: throw ModelCallFailed("an answer without a choice")
        val message = choice["message"] as? JsonObject
        val refused = (message?.get("refusal") as? JsonPrimitive)?.contentOrNull?.isNotBlank() == true
        val finish = (choice["finish_reason"] as? JsonPrimitive)?.contentOrNull
        val usage = answer["usage"] as? JsonObject
        return ModelReply(
            text = (message?.get("content") as? JsonPrimitive)?.contentOrNull.orEmpty(),
            stopReason =
                when {
                    refused || finish == "content_filter" -> ModelReply.REFUSAL
                    finish == "length" -> ModelReply.MAX_TOKENS
                    finish == "stop" -> "end_turn"
                    else -> finish
                },
            inputTokens = (usage?.get("prompt_tokens") as? JsonPrimitive)?.longOrNull,
            outputTokens = (usage?.get("completion_tokens") as? JsonPrimitive)?.longOrNull,
        )
    }

    override fun close() {
        http.close()
    }

    companion object {
        private val CONNECT_TIMEOUT: Duration = Duration.ofSeconds(15)
        private val CHECK_TIMEOUT: Duration = Duration.ofSeconds(30)

        /** As long as a large batch on a small local model may take. */
        private val TIMEOUT: Duration = Duration.ofMinutes(10)

        /** The statuses a provider answers a `response_format` with that it does not know. */
        private val REFUSED = setOf(400, 422)

        private val JSON_OBJECT = buildJsonObject { put("type", "json_object") }

        private const val JSON_OBJECT_PROMPT =
            "Answer with one JSON object and nothing else. It must match this JSON schema:"

        private fun schemaFormat(schema: JsonObject): JsonObject =
            buildJsonObject {
                put("type", "json_schema")
                putJsonObject("json_schema") {
                    put("name", "answer")
                    put("strict", true)
                    put("schema", strict(schema))
                }
            }

        /**
         * [schema] as strict structured output wants it: every property of an object is required,
         * and one that was optional may be null instead of missing.
         */
        internal fun strict(schema: JsonElement): JsonElement =
            when (schema) {
                is JsonArray -> JsonArray(schema.map { strict(it) })
                is JsonObject -> {
                    val properties = schema["properties"] as? JsonObject
                    if (properties == null) {
                        JsonObject(schema.mapValues { strict(it.value) })
                    } else {
                        val required =
                            (schema["required"] as? JsonArray)
                                ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
                                .orEmpty()
                                .toSet()
                        JsonObject(
                            schema.mapValues { (key, value) ->
                                if (key == "properties") {
                                    JsonObject(
                                        properties.mapValues { (name, property) ->
                                            strict(property).let { if (name in required) it else nullable(it) }
                                        },
                                    )
                                } else {
                                    strict(value)
                                }
                            } +
                                mapOf(
                                    "required" to JsonArray(properties.keys.map { JsonPrimitive(it) }),
                                    "additionalProperties" to JsonPrimitive(false),
                                ),
                        )
                    }
                }
                else -> schema
            }

        /** [property] with `null` as one more type, and as one more value of an `enum`. */
        private fun nullable(property: JsonElement): JsonElement {
            val o = property as? JsonObject ?: return property
            val type = o["type"] ?: return property
            val types =
                when (type) {
                    is JsonArray -> type.jsonArray.toList()
                    else -> listOf(type)
                }
            if (types.any { (it as? JsonPrimitive)?.contentOrNull == "null" }) return property
            val widened = o + ("type" to JsonArray(types + JsonPrimitive("null")))
            val values = o["enum"] as? JsonArray
            return JsonObject(if (values == null) widened else widened + ("enum" to JsonArray(values + JsonNull)))
        }
    }
}
