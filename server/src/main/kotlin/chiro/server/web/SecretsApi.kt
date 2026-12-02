package chiro.server.web

import chiro.core.knownsecrets.KnownSecret
import chiro.core.knownsecrets.KnownSecretsUnavailable
import chiro.core.knownsecrets.SecretType
import chiro.core.ocr.OcrCheck
import chiro.core.ocr.OcrException
import chiro.core.ocr.VaultOcr
import chiro.core.plan.PlanRejected
import chiro.core.redaction.Placeholders
import chiro.core.redaction.RedactionEngine
import chiro.core.util.Ulid
import chiro.core.vault.Location
import io.ktor.http.HttpStatusCode
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import kotlinx.serialization.Serializable
import java.time.Duration

@Serializable
data class SecretView(
    val id: String,
    val type: String,
    val note: String? = null,
    /** `J••••n`, `•• ••• 12`: enough to tell entries apart, never the value. */
    val masked: String,
)

@Serializable
data class SecretsAnswer(
    /** A key is in the server's environment (`CHIRO_SECRETS_KEY`). */
    val configured: Boolean,
    /** Why the list cannot be read, when it cannot. */
    val problem: String? = null,
    val entries: List<SecretView> = emptyList(),
    val types: List<String>,
)

@Serializable
data class NewSecret(
    val type: String,
    val value: String,
    val note: String? = null,
)

@Serializable
data class TextRequest(
    val text: String,
)

@Serializable
data class TestAnswer(
    val text: String,
    val found: Int,
)

/** How long the OCR page waits for files not checked before; the rest is checked in the background. */
private val OCR_SURVEY_TIME: Duration = Duration.ofSeconds(2)

@Serializable
data class OcrItem(
    val doc: DocSummary,
    /** `scan` or `image`. */
    val need: String,
    val pages: Int,
    val offBy: String? = null,
)

@Serializable
data class OcrAnswer(
    /** `off`, `unavailable: …` or the tools' version. */
    val tools: String,
    val available: Boolean,
    /** Filed documents that need OCR, longest first. */
    val candidates: List<OcrItem>,
    /** What a folder note's `ocr: off` leaves out. */
    val off: List<OcrItem>,
    val job: JobStatus? = null,
    /**
     * Files not checked for a text layer yet: the server checks them in the background, and the
     * lists grow as it goes. The page asks again while this is above zero.
     */
    val unchecked: Int = 0,
)

@Serializable
data class OcrRequest(
    /** Documents by id; empty: every candidate. */
    val ids: List<String> = emptyList(),
)

/** The known-secrets list and OCR of filed documents. */
internal fun Route.secretsAndOcrRoutes(context: OwnerContext) {
    get("/secrets") {
        val types = SecretType.entries.map { it.wire }
        if (!context.secrets.configured) return@get call.respond(SecretsAnswer(false, types = types))
        try {
            val list = context.secrets.current()
            call.respond(
                SecretsAnswer(
                    true,
                    entries =
                        list.entries.map {
                            SecretView(it.id, it.type.wire, it.note, masked(it.value))
                        },
                    types = types,
                ),
            )
        } catch (e: KnownSecretsUnavailable) {
            call.respond(SecretsAnswer(true, e.message, types = types))
        }
    }
    post("/secrets") {
        val r = call.receive<NewSecret>()
        val store =
            context.secrets.store
                ?: throw ApiException(HttpStatusCode.Conflict, NO_KEY)
        val type =
            SecretType.of(r.type)
                ?: throw ApiException(
                    HttpStatusCode.BadRequest,
                    "There is no type \"${r.type}\". The types are ${SecretType.entries.joinToString { it.wire }}.",
                )
        val value = r.value.trim()
        if (value.isEmpty() ||
            value.length > 500
        ) {
            throw ApiException(HttpStatusCode.BadRequest, "A known secret has 1 to 500 characters.")
        }
        val note =
            r.note
                ?.trim()
                ?.take(100)
                ?.ifEmpty { null }
        val list =
            try {
                context.secrets.current()
            } catch (e: KnownSecretsUnavailable) {
                throw ApiException(HttpStatusCode.Conflict, e.message ?: UNREADABLE)
            }
        store.save(list.plus(KnownSecret(Ulid.next(), type, value, note)))
        call.respond(Done(message = "Added (${type.wire}, ${masked(value)}); ${list.entries.size + 1} entries."))
    }
    delete("/secrets/{id}") {
        val store = context.secrets.store ?: throw ApiException(HttpStatusCode.Conflict, NO_KEY)
        val id = call.parameters["id"].orEmpty()
        val list = context.secrets.current()
        val entry =
            list.entries.firstOrNull { it.id == id }
                ?: throw ApiException(HttpStatusCode.NotFound, "This known secret is not in the list (any more).")
        store.save(list.without(entry.id))
        call.respond(Done(message = "Removed (${entry.type.wire}); ${list.entries.size - 1} entries."))
    }
    post("/secrets/test") {
        val text = call.receive<TextRequest>().text
        if (text.length > 200_000) {
            throw ApiException(
                HttpStatusCode.BadRequest,
                "The text is too long: it may have at most 200,000 characters.",
            )
        }
        val list =
            try {
                context.secrets.current()
            } catch (e: KnownSecretsUnavailable) {
                throw ApiException(HttpStatusCode.Conflict, e.message ?: UNREADABLE)
            }
        val redacted = RedactionEngine(list).redact(text, emptyList(), Placeholders())
        call.respond(TestAnswer(redacted.text, list.find(text).size))
    }

    get("/ocr") {
        val tools = context.ocrTools
        val answer =
            if (tools == null) {
                OcrAnswer("off (CHIRO_OCR)", false, emptyList(), emptyList(), context.jobs.latest("ocr"))
            } else {
                val snapshot = context.snapshot()
                val resolver = context.resolver(snapshot)
                val ocr = VaultOcr(context.vault, tools)
                val zones = setOf(Location.Zone.VAULT)
                // What was checked before comes from the cache; what was not, as far as two seconds go.
                val survey = ocr.survey(zones, within = OCR_SURVEY_TIME)
                if (survey.unchecked > 0) context.ocrCheck.request { VaultOcr(context.vault, tools).survey(zones) }

                fun item(c: chiro.core.ocr.OcrCandidate) =
                    OcrItem(
                        summary(c.document, resolver),
                        if (c.need ==
                            OcrCheck.Need.PDF
                        ) {
                            "scan"
                        } else {
                            "image"
                        },
                        c.pages,
                        c.offBy,
                    )
                OcrAnswer(
                    if (tools.available) tools.version else "unavailable: ${tools.problem}",
                    tools.available,
                    survey.candidates.sortedByDescending { it.pages }.map(::item),
                    survey.off.map(::item),
                    context.jobs.latest("ocr"),
                    survey.unchecked,
                )
            }
        call.respond(answer)
    }
    post("/ocr") {
        val tools =
            context.ocrTools
                ?: throw ApiException(
                    HttpStatusCode.Conflict,
                    "OCR is off for this chiro (CHIRO_OCR=off in its environment).",
                )
        if (!tools.available) throw ApiException(HttpStatusCode.Conflict, "OCR is unavailable: ${tools.problem}")
        if (context.jobs.busy("ocr")) throw ApiException(HttpStatusCode.Conflict, "An OCR run is under way.")
        val wanted = call.receive<OcrRequest>().ids.toSet()
        val ocr = VaultOcr(context.vault, tools, context.classifier)
        val todo =
            ocr
                .candidates(
                    setOf(Location.Zone.VAULT),
                ).filter { wanted.isEmpty() || it.document.meta.id in wanted }
        if (todo.isEmpty()) throw ApiException(HttpStatusCode.Conflict, "Nothing needs OCR.")
        val status =
            context.jobs.start(Ulid.next(), "ocr", "OCR of ${todo.size} document(s)") { update ->
                update { it.copy(total = todo.size) }
                ocr.clean()
                for ((i, candidate) in todo.withIndex()) {
                    update { it.copy(done = i, current = candidate.document.fileName) }
                    try {
                        // One plan per document, by you, for review (as `chiro ocr` proposes them).
                        val proposed = ocr.propose(candidate.document, candidate.need) ?: continue
                        update { it.copy(plans = it.plans + proposed.first.id) }
                    } catch (e: OcrException) {
                        update { it.copy(errors = it.errors + "${candidate.document.fileName}: ${e.message}") }
                    } catch (e: PlanRejected) {
                        update {
                            it.copy(
                                errors =
                                    it.errors + "${candidate.document.fileName}: ${reasons(e)}",
                            )
                        }
                    }
                }
                update { it.copy(done = todo.size, message = "${it.plans.size} plan(s) wait for review.") }
            }
        call.respond(status)
    }
    get("/jobs/{id}") {
        call.respond(
            context.jobs.get(call.parameters["id"].orEmpty())
                ?: throw ApiException(HttpStatusCode.NotFound, "This job is gone."),
        )
    }
}

/** The known secrets without their key. */
private const val NO_KEY =
    "The known secrets have no key: set CHIRO_SECRETS_KEY (install guide, step 7, \"Optional services\") " +
        "and restart chiro."

private const val UNREADABLE = "The known secrets cannot be read."

/** As `chiro secrets list` masks them: numbers keep their last two digits, words their first letter. */
internal fun masked(value: String): String =
    if (value.count { it.isDigit() } * 2 >= value.count { it.isLetterOrDigit() }) {
        value.dropLast(2).map { if (it.isLetterOrDigit()) '•' else it }.joinToString("") + value.takeLast(2)
    } else {
        value.split(' ').joinToString(" ") { w -> w.take(1) + "•".repeat((w.length - 1).coerceAtLeast(0)) }
    }
