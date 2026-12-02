package chiro.core.search

import chiro.core.config.Environment
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.float
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.concurrent.Executors
import kotlin.math.sqrt

/**
 * Turns text into unit-length vectors for semantic search. Documents and queries are embedded
 * apart, because some models want a task prefix on one side.
 */
interface Embedder {
    /** The model's name, as Ollama knows it. */
    val model: String

    /**
     * Everything that shapes a document's vector: model and document prefix. An index or a cached
     * vector made under another signature is not used.
     */
    val signature: String get() = model

    /** Below this cosine similarity a vector match alone does not count as a hit. */
    val minSimilarity: Float

    fun embedDocuments(texts: List<String>): List<FloatArray>

    fun embedQuery(text: String): FloatArray

    /**
     * `search_model` in policies.yaml: [keep] true keeps the model loaded in Ollama
     * from now on, false lets it unload after Ollama's own keep-alive. Called on every sync; only a
     * change does anything, in the background.
     */
    fun keepLoaded(keep: Boolean) {}

    /** What it is busy with instead of embedding, such as getting its model; null otherwise. */
    val status: String? get() = null

    companion object {
        /** As good as bge-m3 on the search eval, faster and half the size. */
        const val DEFAULT_MODEL = "embeddinggemma"

        /**
         * From `CHIRO_OLLAMA_URL`, `CHIRO_EMBED_MODEL` (default [DEFAULT_MODEL]) and
         * `CHIRO_EMBED_MIN_SIMILARITY`; null when no Ollama is configured.
         */
        fun fromEnvironment(env: Map<String, String> = System.getenv()): Embedder? {
            // The `ollama` companion gives its address when the variable names none.
            val url = Environment.of(env)["CHIRO_OLLAMA_URL"] ?: return null
            val model = env["CHIRO_EMBED_MODEL"]?.takeIf { it.isNotBlank() } ?: DEFAULT_MODEL
            return OllamaEmbedder(url, model, env["CHIRO_EMBED_MIN_SIMILARITY"]?.toFloatOrNull())
        }
    }
}

open class EmbeddingException(
    message: String,
    cause: Throwable? = null,
) : Exception(message, cause)

/**
 * Embeddings from an Ollama server's `/api/embed`. A model Ollama does not have yet, it gets
 * through `/api/pull`: nobody has to `ollama pull` it by hand.
 */
class OllamaEmbedder(
    private val url: String,
    override val model: String,
    minSimilarity: Float? = null,
    private val client: HttpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build(),
) : Embedder {
    private val logger = System.getLogger("chiro.search")

    /** The last [keepLoaded]; null before the first. Requests carry `keep_alive: -1` while true. */
    @Volatile
    private var keep: Boolean? = null

    private val housekeeping =
        Executors.newSingleThreadExecutor { Thread(it, "chiro-embed-keep").apply { isDaemon = true } }

    /** One pull at a time; a second caller waits for it, then finds the model there. */
    private val pullLock = Any()

    @Volatile
    override var status: String? = null
        private set

    override fun keepLoaded(keep: Boolean) {
        val before: Boolean?
        synchronized(this) {
            before = this.keep
            if (before == keep) return
            this.keep = keep
        }
        // keep: load it now, not at the first search. Back to idle: free the memory now.
        // The first idle after start sends nothing: that is Ollama's own default.
        val keepAlive =
            when {
                keep -> -1
                before == true -> 0
                else -> return
            }
        housekeeping.execute {
            try {
                post(
                    buildJsonObject {
                        put("model", model)
                        putJsonArray("input") {}
                        put("keep_alive", keepAlive)
                    },
                )
            } catch (e: Exception) {
                logger.log(
                    System.Logger.Level.WARNING,
                    "Could not ${if (keep) "load" else "unload"} $model: ${e.message}",
                )
            }
        }
    }

    private val prompts = PROMPTS.entries.firstOrNull { model.startsWith(it.key) }?.value ?: Prompts("", "")

    override val signature: String = if (prompts.document.isEmpty()) model else "$model|${prompts.document}"

    override val minSimilarity: Float =
        minSimilarity ?: MIN_SIMILARITY.entries.firstOrNull { model.startsWith(it.key) }?.value ?: 0.5f

    // Documents are embedded in the background, so they wait for the model; a search does not.
    override fun embedDocuments(texts: List<String>): List<FloatArray> =
        texts.chunked(BATCH).flatMap { batch -> embed(batch.map { prompts.document + it }, wait = true) }

    override fun embedQuery(text: String): FloatArray = embed(listOf(prompts.query + text), wait = false).single()

    /**
     * Embeds [input]. When Ollama does not have the model, [wait] gets it first; otherwise it is
     * got in the background and this throws, so a search goes on with words alone.
     */
    private fun embed(
        input: List<String>,
        wait: Boolean,
    ): List<FloatArray> {
        val body =
            buildJsonObject {
                put("model", model)
                putJsonArray("input") { input.forEach { add(it) } }
                if (keep == true) put("keep_alive", -1)
            }
        val response =
            try {
                post(body)
            } catch (_: ModelMissing) {
                if (!wait) {
                    housekeeping.execute {
                        try {
                            pull()
                        } catch (e: EmbeddingException) {
                            logger.log(System.Logger.Level.WARNING, "Search: ${e.message}")
                        }
                    }
                    throw EmbeddingException("Ollama is getting $model; until then search uses words alone")
                }
                pull()
                post(body)
            }
        val vectors =
            Json.parseToJsonElement(response).jsonObject["embeddings"]?.jsonArray
                ?: throw EmbeddingException("Ollama's answer has no embeddings")
        if (vectors.size !=
            input.size
        ) {
            throw EmbeddingException("Ollama returned ${vectors.size} of ${input.size} vectors")
        }
        return vectors.map { v ->
            v.jsonArray.let { a -> FloatArray(a.size) { a[it].jsonPrimitive.float } }.normalized()
        }
    }

    /** POSTs [body] to `/api/embed`; the answer's body. */
    private fun post(body: JsonObject): String {
        val request =
            HttpRequest
                .newBuilder(URI.create(url.trimEnd('/') + "/api/embed"))
                .timeout(Duration.ofMinutes(5))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body.toString()))
                .build()
        val response =
            try {
                client.send(request, HttpResponse.BodyHandlers.ofString())
            } catch (e: Exception) {
                throw EmbeddingException("Ollama at $url is not reachable: ${e.message ?: e.javaClass.simpleName}", e)
            }
        // Ollama's answer for a model it has not got: 404, "model \"…\" not found, try pulling it first".
        if (response.statusCode() == 404 && "not found" in response.body()) throw ModelMissing(model)
        if (response.statusCode() != 200) {
            throw EmbeddingException("Ollama answered ${response.statusCode()}: ${response.body().take(200)}")
        }
        return response.body()
    }

    private class ModelMissing(
        model: String,
    ) : EmbeddingException("Ollama does not have $model")

    /**
     * Gets [model] into Ollama through `/api/pull`, once at a time; [status] says how far meanwhile.
     * Ollama answers at once when it has the model already. Throws [EmbeddingException].
     */
    private fun pull(): Unit =
        synchronized(pullLock) {
            logger.log(System.Logger.Level.INFO, "Search: Ollama does not have $model; getting it, once")
            status = "getting $model from Ollama"
            try {
                val request =
                    HttpRequest
                        .newBuilder(URI.create(url.trimEnd('/') + "/api/pull"))
                        .timeout(Duration.ofMinutes(1))
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(buildJsonObject { put("model", model) }.toString()))
                        .build()
                val response =
                    try {
                        client.send(request, HttpResponse.BodyHandlers.ofLines())
                    } catch (e: Exception) {
                        throw EmbeddingException(
                            "Ollama at $url is not reachable: ${e.message ?: e.javaClass.simpleName}",
                            e,
                        )
                    }
                if (response.statusCode() != 200) {
                    response.body().close()
                    throw EmbeddingException("Ollama could not get $model: it answered ${response.statusCode()}")
                }
                // A line of JSON per step: {"status":"pulling …","total":…,"completed":…}, then "success".
                var done = false
                response.body().use { lines ->
                    for (line in lines.iterator()) {
                        val step = runCatching { Json.parseToJsonElement(line).jsonObject }.getOrNull() ?: continue
                        step["error"]?.jsonPrimitive?.contentOrNull?.let {
                            throw EmbeddingException("Ollama could not get $model: $it")
                        }
                        val total = step["total"]?.jsonPrimitive?.longOrNull
                        val completed = step["completed"]?.jsonPrimitive?.longOrNull
                        status =
                            if (total != null && total > 0 && completed != null) {
                                "getting $model from Ollama: ${completed * 100 / total}%"
                            } else {
                                "getting $model from Ollama"
                            }
                        if (step["status"]?.jsonPrimitive?.contentOrNull == "success") done = true
                    }
                }
                if (!done) throw EmbeddingException("Ollama stopped before it had $model")
                logger.log(System.Logger.Level.INFO, "Search: Ollama has $model now")
            } finally {
                status = null
            }
        }

    data class Prompts(
        val query: String,
        val document: String,
    )

    companion object {
        private const val BATCH = 16

        /** Task prefixes from the model cards; bge-m3 takes none. */
        val PROMPTS =
            mapOf(
                "qwen3-embedding" to
                    Prompts(
                        "Instruct: Given a search query, retrieve the personal documents that answer it\nQuery: ",
                        "",
                    ),
                "embeddinggemma" to Prompts("task: search result | query: ", "title: none | text: "),
            )

        /**
         * Thresholds measured on the search eval: the lowest that still finds nothing
         * for the question with no answer. A model not listed gets 0.5.
         */
        val MIN_SIMILARITY =
            mapOf(
                "embeddinggemma" to 0.4f,
                "bge-m3" to 0.5f,
                "qwen3-embedding" to 0.5f,
            )
    }
}

/** Scales [this] to unit length, so a dot product is the cosine similarity. */
internal fun FloatArray.normalized(): FloatArray {
    val norm = sqrt(sumOf { it.toDouble() * it }).toFloat()
    return if (norm == 0f) this else FloatArray(size) { this[it] / norm }
}
