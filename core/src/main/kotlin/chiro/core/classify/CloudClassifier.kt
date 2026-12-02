package chiro.core.classify

import chiro.core.config.Environment
import chiro.core.journal.AuditLog
import chiro.core.journal.AuditRecord
import chiro.core.journal.ClassifyAnswer
import chiro.core.knownsecrets.KnownSecrets
import chiro.core.knownsecrets.KnownSecretsUnavailable
import chiro.core.util.Ulid
import com.anthropic.client.AnthropicClient
import com.anthropic.client.okhttp.AnthropicOkHttpClient
import com.anthropic.core.JsonValue
import com.anthropic.errors.AnthropicIoException
import com.anthropic.errors.AnthropicServiceException
import com.anthropic.models.messages.JsonOutputFormat
import com.anthropic.models.messages.MessageCreateParams
import com.anthropic.models.messages.OutputConfig
import com.anthropic.models.messages.StopReason
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.security.MessageDigest

/** A model that answers a prompt with JSON matching [schema], or null when it cannot. */
fun interface ClassifierModel {
    fun answer(
        system: String,
        user: String,
        schema: JsonObject,
    ): JsonObject?
}

/**
 * Claude through the Anthropic API, with the official Java SDK. The key comes from the
 * environment (`ANTHROPIC_API_KEY` or `ANTHROPIC_AUTH_TOKEN`, or either's `_FILE`); chiro
 * never stores or asks for it.
 */
class AnthropicModel(
    private val model: String,
    private val env: Environment = Environment.current,
) : ClassifierModel,
    AutoCloseable {
    private val lazyClient =
        lazy {
            AnthropicOkHttpClient
                .builder()
                .fromEnv()
                .apply {
                    // As chiro read them, a key from a file included.
                    env["ANTHROPIC_API_KEY"]?.let { apiKey(it) }
                    env["ANTHROPIC_AUTH_TOKEN"]?.let { authToken(it) }
                }.build()
        }
    private val client: AnthropicClient by lazyClient

    override fun answer(
        system: String,
        user: String,
        schema: JsonObject,
    ): JsonObject? {
        val format =
            JsonOutputFormat
                .builder()
                .schema(
                    JsonOutputFormat.Schema
                        .builder()
                        .apply {
                            schema.forEach { (key, value) ->
                                putAdditionalProperty(key, JsonValue.from(plain(value)))
                            }
                        }.build(),
                ).build()
        val params =
            MessageCreateParams
                .builder()
                .model(model)
                .maxTokens(MAX_TOKENS)
                .system(system)
                .addUserMessage(user)
                .outputConfig(
                    OutputConfig
                        .builder()
                        .effort(OutputConfig.Effort.LOW)
                        .format(format)
                        .build(),
                ).build()
        val message = client.messages().create(params)
        if (message.stopReason().orElse(null) == StopReason.REFUSAL) return null
        val text = message.content().mapNotNull { block -> block.text().orElse(null)?.text() }.joinToString("")
        return runCatching { Json.parseToJsonElement(text).jsonObject }.getOrNull()
    }

    override fun close() {
        if (lazyClient.isInitialized()) client.close()
    }

    companion object {
        private const val MAX_TOKENS = 16000L

        private fun plain(element: JsonElement): Any? =
            when (element) {
                is JsonNull -> null
                is JsonObject -> element.mapValues { plain(it.value) }
                is JsonArray -> element.map { plain(it) }
                is JsonPrimitive ->
                    when {
                        element.isString -> element.content
                        element.booleanOrNull != null -> element.booleanOrNull
                        element.longOrNull != null -> element.longOrNull
                        else -> element.doubleOrNull
                    }
            }
    }
}

/**
 * The last link of the classification chain: Claude Haiku, opt-in,
 * reviews the rules' and nearest neighbours' picks on the classifier view. It sees the view and,
 * per file, its name, the chain's pick and, where known, its category; with [ClassifierClient.excerpt]
 * also about 300 characters of text. Every name and excerpt passes the [Redactor] first, and
 * every call goes to the audit log as the classifier's own client.
 */
class CloudClassifier(
    val client: ClassifierClient,
    private val model: ClassifierModel,
    private val audit: AuditLog? = null,
    private val batch: Int = BATCH,
    /**
     * Told of every call that brought no answers, and why: an HTTP status or an error's kind,
     * never what was sent. Its files keep the rules' suggestions.
     */
    private val onFailure: (String) -> Unit = {},
    /**
     * The known-secrets list, asked again for every review so a change takes effect at
     * once. When it is configured but cannot be read, nothing is sent.
     */
    private val secrets: () -> KnownSecrets = { KnownSecrets.EMPTY },
) {
    /** One file to classify. [key] is the caller's; [chosen] is the chain's pick, an ID folder. */
    data class Item(
        val key: String,
        val fileName: String,
        val chosen: String?,
        val chosenNew: Boolean = false,
        /** The vault category the file is known to belong in, as for a file lying loose in one. */
        val category: String? = null,
        val text: String = "",
        /** The document's id, when it has one (or will have, once intake adopts it): the audit log names it. */
        val doc: String? = null,
    )

    sealed interface Answer {
        /** An existing ID folder outside Sealed. */
        data class Existing(
            val folder: String,
        ) : Answer

        /** A sealed area or category: chiro picks the ID in it locally. */
        data class Sealed(
            val folder: String,
        ) : Answer

        /** A new ID in [category], named [name]. */
        data class New(
            val category: String,
            val name: String,
        ) : Answer
    }

    /**
     * One call per [batch] files; a file without a usable answer is left out of the result. A call
     * that fails is audited as `failed` after its `released` record, since what it sent may have
     * reached the API, and reported to [onFailure].
     */
    fun review(
        view: ClassifierView,
        items: List<Item>,
    ): Map<String, Answer> {
        if (items.isEmpty()) return emptyMap()
        val redactor =
            try {
                Redactor(client.redact, secrets())
            } catch (e: KnownSecretsUnavailable) {
                // Nothing was sent, so there is no released record; the failure is audited all the same.
                audit?.append(
                    AuditRecord(
                        by = client.by,
                        request = Ulid.next(),
                        tool = TOOL,
                        decision = FAILED,
                        model = client.model,
                        files = items.size,
                        docs = docs(items),
                        error = "known secrets unreadable",
                    ),
                )
                onFailure(
                    "nothing sent for ${items.size} file(s): the known-secrets list cannot be read (${e.message})",
                )
                return emptyMap()
            }
        val system = system(view, redactor)
        val schema = schema(view)
        val answers = mutableMapOf<String, Answer>()
        for (chunk in items.chunked(batch)) {
            val user = chunk.mapIndexed { i, item -> row(i + 1, item, view, redactor) }.joinToString("\n")
            val request = Ulid.next()
            val released = "$system\n\n$user"
            // Kept in `.chiro/sent/` for `keep_sent` days, before the record names it.
            if (client.keepSent > 0) audit?.keep(request, released)
            audit?.append(
                AuditRecord(
                    by = client.by,
                    request = request,
                    tool = TOOL,
                    decision = "released",
                    releasedSha256 = sha256(released),
                    model = client.model,
                    files = chunk.size,
                    examples = view.exampleCount,
                    excerpts = if (client.excerpt) chunk.count { it.text.isNotBlank() } else 0,
                    folders = view.folderCount,
                    docs = docs(chunk),
                ),
            )
            val list =
                try {
                    val reply = model.answer(system, user, schema) ?: throw NoAnswer("no answer (refused)")
                    reply["answers"] as? JsonArray ?: throw NoAnswer("an answer without a list of answers")
                } catch (e: Exception) {
                    val why = reason(e)
                    audit?.append(
                        AuditRecord(
                            by = client.by,
                            request = request,
                            tool = TOOL,
                            decision = FAILED,
                            model = client.model,
                            files = chunk.size,
                            error = why,
                        ),
                    )
                    onFailure("no answer for ${chunk.size} file(s): $why")
                    continue
                }
            val came = mutableListOf<ClassifyAnswer>()
            for (entry in list) {
                val o = runCatching { entry.jsonObject }.getOrNull() ?: continue
                val n = o["n"]?.jsonPrimitive?.intOrNull ?: continue
                val item = chunk.getOrNull(n - 1) ?: continue
                val answer = parse(o, view) ?: continue
                answers[item.key] = answer
                came += record(n, item, answer, view)
            }
            // What came back, per document: the owner sees it beside what was sent.
            audit?.append(
                AuditRecord(
                    by = client.by,
                    request = request,
                    tool = TOOL,
                    decision = ANSWERED,
                    model = client.model,
                    files = chunk.size,
                    answers = came,
                ),
            )
        }
        return answers
    }

    /** [answer] as the log keeps it: the codes of the classifier view, as the model said them. */
    private fun record(
        n: Int,
        item: Item,
        answer: Answer,
        view: ClassifierView,
    ): ClassifyAnswer {
        val chosen = chosenCode(item, view)
        return when (answer) {
            is Answer.Existing -> ClassifyAnswer(n, item.doc, chosen, ClassifierView.code(answer.folder))
            is Answer.Sealed -> ClassifyAnswer(n, item.doc, chosen, ClassifierView.code(answer.folder))
            is Answer.New -> ClassifyAnswer(n, item.doc, chosen, NEW, ClassifierView.code(answer.category), answer.name)
        }
    }

    /** The rules' pick as the row names it: an ID's code, `new`, or null for none. */
    private fun chosenCode(
        item: Item,
        view: ClassifierView,
    ): String? =
        when {
            item.chosenNew -> NEW
            else -> item.chosen?.let { ClassifierView.code(it) }?.takeIf { view.ids[it] == item.chosen }
        }

    private fun docs(items: List<Item>): List<String>? = items.mapNotNull { it.doc }.takeIf { it.isNotEmpty() }

    private fun parse(
        o: JsonObject,
        view: ClassifierView,
    ): Answer? {
        val id = o["id"]?.jsonPrimitive?.contentOrNull ?: return null
        view.ids[id]?.let { return Answer.Existing(it) }
        view.sealedFolders[id]?.let { return Answer.Sealed(it) }
        if (id != NEW) return null
        val category = o["category"]?.jsonPrimitive?.contentOrNull?.let { view.visibleCategories[it] } ?: return null
        val name =
            o["name"]
                ?.jsonPrimitive
                ?.contentOrNull
                ?.trim()
                ?.takeIf { it.length in 2..60 && '<' !in it && '/' !in it }
                ?: return null
        return Answer.New(category, name)
    }

    private fun system(
        view: ClassifierView,
        redactor: Redactor,
    ): String =
        """
        |You sort a person's documents into their Johnny.Decimal archive. The archive has areas,
        |areas hold categories (two digits), categories hold IDs (NN.NN), and every document goes
        |into one ID. You see file names${if (client.excerpt) ", the start of each document's text" else ""} and some of the files each ID
        |already holds, never the documents themselves. <NAME>, <NUM> and the like stand for removed
        |personal data. A folder marked (sealed) is private: you see only its name; when a document
        |belongs there, answer that folder's code.
        |
        |This is the archive:
        |
        |${view.render(redactor::redact)}
        |
        |Each document comes with the ID a rule-based classifier chose ("chosen"). It is right most
        |of the time; keep it unless the file name clearly belongs elsewhere. For every numbered
        |document, answer the ID it belongs in, a sealed folder's code, or "new" with the category
        |and a short name for a new ID (usually who sent it).
        """.trimMargin()

    private fun row(
        n: Int,
        item: Item,
        view: ClassifierView,
        redactor: Redactor,
    ): String =
        buildString {
            append("$n. ${redactor.redact(item.fileName)}")
            append("  (chosen: ${chosenCode(item, view) ?: "none"})")
            item.category?.let { append("  [category ${redactor.redact(it.substringAfterLast('/'))}]") }
            if (client.excerpt && item.text.isNotBlank()) {
                append(
                    "\n   text: ",
                ).append(
                    redactor.redact(
                        item.text
                            .replace(Regex("""\s+"""), " ")
                            .trim()
                            .take(EXCERPT),
                    ),
                )
            }
        }

    private fun schema(view: ClassifierView): JsonObject =
        buildJsonObject {
            put("type", "object")
            putJsonObject("properties") {
                putJsonObject("answers") {
                    put("type", "array")
                    putJsonObject("items") {
                        put("type", "object")
                        putJsonObject("properties") {
                            putJsonObject("n") { put("type", "integer") }
                            putJsonObject("id") {
                                put("type", "string")
                                put(
                                    "enum",
                                    JsonArray(
                                        (view.ids.keys + view.sealedFolders.keys + NEW).map { JsonPrimitive(it) },
                                    ),
                                )
                            }
                            putJsonObject("category") { put("type", "string") }
                            putJsonObject("name") { put("type", "string") }
                        }
                        putJsonArray("required") {
                            add(JsonPrimitive("n"))
                            add(JsonPrimitive("id"))
                        }
                        put("additionalProperties", false)
                    }
                }
            }
            putJsonArray("required") { add(JsonPrimitive("answers")) }
            put("additionalProperties", false)
        }

    private class NoAnswer(
        message: String,
    ) : Exception(message)

    companion object {
        const val TOOL = "classify"

        /** The audit decision for a call that brought no answers. */
        const val FAILED = "failed"

        /** The audit decision for what a call brought back. */
        const val ANSWERED = "answered"
        private const val NEW = "new"

        /** Files per call: an import's inbox mostly fits one; the measured halves held about 170. */
        const val BATCH = 200

        /** Characters of text per file, when excerpts are on: about 300. */
        const val EXCERPT = 300

        /**
         * Why a call failed, short and safe to log: the HTTP status and the error's kind, or the
         * kind of network error. Never an error's message, which may quote the request.
         */
        internal fun reason(e: Exception): String =
            when (e) {
                is NoAnswer -> e.message!!
                is AnthropicServiceException -> "HTTP ${e.statusCode()} (${e::class.simpleName})"
                is AnthropicIoException -> "network error (${(e.cause ?: e)::class.simpleName})"
                else -> e::class.simpleName ?: "error"
            }

        private fun sha256(text: String): String =
            MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).joinToString("") { "%02x".format(it) }
    }
}
