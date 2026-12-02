package chiro.core.pii

import chiro.core.config.Environment
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpConnectTimeoutException
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.net.http.HttpTimeoutException
import java.time.Duration

/**
 * Personal data a detector found in a text: `[start, end)` in the text's chars, as one of chiro's
 * placeholder types (`PERSON`, `ADDRESS`, `IBAN`, …).
 */
@Serializable
data class Detection(
    val start: Int,
    val end: Int,
    val type: String,
    val score: Double,
)

/** What a detector found in one text, and which configuration found it. */
data class Analysis(
    val version: String,
    val detections: List<Detection>,
)

/** The detector could not answer: not reachable, busy, not ready, or an error. Nothing it would have found is released. */
class PiiUnavailable(
    message: String,
    cause: Throwable? = null,
) : Exception(message, cause) {
    companion object {
        /**
         * Why sending [request] to [what] failed: connected but no answer in time is "busy", anything
         * else "not reachable".
         */
        fun of(
            what: String,
            request: HttpRequest,
            e: Exception,
        ): PiiUnavailable {
            if (e is InterruptedException) Thread.currentThread().interrupt()
            val busy = e is HttpTimeoutException && e !is HttpConnectTimeoutException
            val message =
                if (busy) {
                    "$what is busy: no answer within ${request.timeout().map(::readable).orElse("the timeout")}"
                } else {
                    "$what is not reachable (${e.javaClass.simpleName})"
                }
            return PiiUnavailable(message, e)
        }

        private fun readable(d: Duration): String =
            when {
                d.toMillis() < 1000 -> "${d.toMillis()} ms"
                d.toSeconds() < 60 || d.toSeconds() % 60 != 0L -> "${d.toSeconds()} s"
                else -> "${d.toMinutes()} min"
            }
    }
}

/**
 * Finds the personal data the known-secrets list does not know: other people,
 * addresses, numbers nobody listed. Presidio today ([PresidioDetector]); a Kotlin-native detector
 * may replace it.
 */
interface PiiDetector {
    /** Which configuration answers: a stored analysis made by another one is done again. Throws [PiiUnavailable]. */
    fun version(): String

    /** Throws [PiiUnavailable]. */
    fun analyze(text: String): Analysis

    companion object {
        /**
         * The detector `CHIRO_PII_URL` names (the PII service, e.g. `http://chiro-pii:3000`), or the
         * `pii` companion's; null without either.
         */
        fun fromEnvironment(env: Map<String, String> = System.getenv()): PiiDetector? =
            Environment.of(env)["CHIRO_PII_URL"]?.let { PresidioDetector(it) }
    }
}

/**
 * chiro's PII service (`pii/`) over HTTP. It answers with Presidio's entities
 * and code-point offsets; this maps them to chiro's types, drops what chiro does not redact
 * (generic dates, bare place names, organisations) and anything scored under [minScore], and
 * turns the offsets into the text's chars.
 */
class PresidioDetector(
    url: String,
    private val minScore: Double = MIN_SCORE,
    private val timeout: Duration = Duration.ofMinutes(5),
) : PiiDetector {
    private val base = url.trimEnd('/')
    private val http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()

    override fun version(): String {
        val health = get("/health")
        if (health["ready"]?.jsonPrimitive?.contentOrNull !=
            "true"
        ) {
            throw PiiUnavailable("the PII service is not ready")
        }
        return health["version"]?.jsonPrimitive?.contentOrNull
            ?: throw PiiUnavailable("the PII service names no version")
    }

    override fun analyze(text: String): Analysis {
        if (text.isBlank()) return Analysis(version(), emptyList())
        val body = buildJsonObject { put("text", text) }.toString()
        val answer = post("/analyze", body)
        val version =
            answer["version"]?.jsonPrimitive?.contentOrNull ?: throw PiiUnavailable("an answer without a version")
        val detections =
            answer["results"]?.jsonArray.orEmpty().mapNotNull { element ->
                val r = element.jsonObject
                val type = ENTITIES[r["type"]?.jsonPrimitive?.contentOrNull] ?: return@mapNotNull null
                val score = r["score"]?.jsonPrimitive?.double ?: 0.0
                if (score < minScore) return@mapNotNull null
                val start = chars(text, r["start"]!!.jsonPrimitive.int)
                val end = chars(text, r["end"]!!.jsonPrimitive.int)
                if (end <= start) null else Detection(start, end, type, score)
            }
        return Analysis(version, detections.sortedWith(compareBy({ it.start }, { -it.end })))
    }

    private fun get(path: String): JsonObject =
        send(
            HttpRequest
                .newBuilder(URI.create(base + path))
                .timeout(Duration.ofSeconds(10))
                .GET()
                .build(),
        )

    private fun post(
        path: String,
        body: String,
    ): JsonObject =
        send(
            HttpRequest
                .newBuilder(URI.create(base + path))
                .timeout(timeout)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build(),
        )

    private fun send(request: HttpRequest): JsonObject {
        val response =
            try {
                http.send(request, HttpResponse.BodyHandlers.ofString())
            } catch (e: Exception) {
                throw PiiUnavailable.of("the PII service at $base", request, e)
            }
        if (response.statusCode() != 200) throw PiiUnavailable("the PII service answered HTTP ${response.statusCode()}")
        return try {
            Json.parseToJsonElement(response.body()).jsonObject
        } catch (e: Exception) {
            throw PiiUnavailable("the PII service gave no JSON", e)
        }
    }

    companion object {
        /** Below this, more noise than personal data. */
        const val MIN_SCORE = 0.35

        /**
         * Detector entity -> chiro type:
         * `DATE_TIME`, `LOCATION`, `ORGANIZATION`, `URL` and the rest are not redacted.
         */
        val ENTITIES: Map<String, String> =
            mapOf(
                "PERSON" to "PERSON",
                "ADDRESS" to "ADDRESS",
                "DATE_OF_BIRTH" to "DATE_OF_BIRTH",
                "PHONE_NUMBER" to "PHONE",
                "EMAIL_ADDRESS" to "EMAIL",
                "IBAN_CODE" to "IBAN",
                "CREDIT_CARD" to "ID_NUMBER",
                "MEDICAL_LICENSE" to "ID_NUMBER",
                "TAX_ID" to "TAX_ID",
                "DE_TAX_ID" to "TAX_ID",
                "DE_TAX_NUMBER" to "TAX_ID",
                "SOCIAL_SECURITY" to "SOCIAL_SECURITY",
                "DE_SOCIAL_SECURITY" to "SOCIAL_SECURITY",
                "ID_NUMBER" to "ID_NUMBER",
                "UUID" to "ID_NUMBER",
                "DE_HEALTH_INSURANCE" to "ID_NUMBER",
                "DE_ID_CARD" to "ID_NUMBER",
                "DE_PASSPORT" to "ID_NUMBER",
                "DE_FUEHRERSCHEIN" to "ID_NUMBER",
                "LICENSE_PLATE" to "LICENSE_PLATE",
                "DE_KFZ" to "LICENSE_PLATE",
            )

        /** The char index of code point [codePoints] in [text] (Python counts code points, Kotlin chars). */
        fun chars(
            text: String,
            codePoints: Int,
        ): Int {
            val total = text.codePointCount(0, text.length)
            return text.offsetByCodePoints(0, codePoints.coerceIn(0, total))
        }
    }
}
