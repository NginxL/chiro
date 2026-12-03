package chiro.server.web

import chiro.core.init.SchemeQuestion
import chiro.core.init.StarterScheme
import chiro.core.init.VaultFolder
import chiro.core.init.VaultInitializer
import chiro.core.owner.Passkeys
import io.ktor.http.HttpStatusCode
import io.ktor.http.Parameters
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import org.slf4j.LoggerFactory
import java.nio.file.Path
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Clock
import java.time.Duration
import java.time.Instant

private val log = LoggerFactory.getLogger("chiro.setup")

/**
 * The first setup of a new instance. While the vault folder holds no vault and no
 * passkey exists, the server makes a setup code when it starts and logs it; the code enrolls the
 * first passkey and nothing else. It is kept in memory only, so every start makes a new one, and
 * it ends for good with the first passkey or as soon as the folder holds a vault.
 */
class SetupGate(
    private val vault: Path,
    private val passkeys: Passkeys,
    private val clock: Clock = Clock.systemUTC(),
) {
    private val code: String? = if (VaultInitializer.isBlank(vault) && passkeys.all().isEmpty()) newCode() else null

    /** Wrong codes per address, for the throttle. */
    private val failures = HashMap<String, Window>()

    private class Window(
        val start: Instant,
        var count: Int,
    )

    /** Whether setup is open: a code was made at start, the folder holds no vault and no passkey exists. */
    val open: Boolean get() = code != null && blank && passkeys.all().isEmpty()

    /** Whether the vault folder holds no vault yet: missing, or nothing in it but `.chiro/` and the like. */
    val blank: Boolean get() = VaultInitializer.isBlank(vault)

    /**
     * Where the vault folder stands, as `/api/session` says it: `blank`, `ready`, or `foreign` when
     * files came into it that are no vault; chiro then writes nothing there.
     */
    val state: String
        get() =
            when (VaultFolder.of(vault)) {
                VaultFolder.BLANK -> "blank"
                VaultFolder.VAULT -> "ready"
                VaultFolder.FOREIGN -> "foreign"
            }

    /** What the server logs at start while setup is open: the path with the code; null otherwise. */
    val link: String? get() = code?.takeIf { open }?.let { "/setup#code=$it" }

    /** Whether [candidate] is the setup code, while setup is open. Spends nothing. */
    fun isCode(candidate: String?): Boolean {
        val expected = code ?: return false
        if (candidate == null || candidate.length > 100 || !open) return false
        return MessageDigest.isEqual(normalize(candidate).toByteArray(), normalize(expected).toByteArray())
    }

    /**
     * Runs [enroll] for the setup code once: re-checked under a lock, so two browsers that send
     * the code at once cannot both make the owner's first passkey.
     */
    @Synchronized
    fun <T> claim(
        candidate: String,
        enroll: () -> T,
    ): T {
        if (!isCode(candidate)) throw ApiException(HttpStatusCode.Gone, CLOSED)
        return enroll()
    }

    /** Refuses with 429 while [from] has sent too many wrong codes (ten in a minute). */
    @Synchronized
    fun guard(from: String) {
        val window = failures[from] ?: return
        if (Duration.between(window.start, clock.instant()) >= WINDOW) {
            failures.remove(from)
            return
        }
        if (window.count >= MAX_FAILURES) {
            throw ApiException(HttpStatusCode.TooManyRequests, "Too many wrong codes. Wait a minute and try again.")
        }
    }

    /** Notes a wrong code from [from]. */
    @Synchronized
    fun failed(from: String) {
        val now = clock.instant()
        val window = failures[from]?.takeIf { Duration.between(it.start, now) < WINDOW }
        if (window == null) {
            if (failures.size > 1000) failures.clear()
            failures[from] = Window(now, 1)
        } else {
            window.count++
        }
    }

    companion object {
        const val CLOSED =
            "This setup link no longer works: setup is closed, or chiro has restarted and logged a new link."
        private const val MAX_FAILURES = 10
        private val WINDOW: Duration = Duration.ofMinutes(1)
        private val RANDOM = SecureRandom()
        private const val ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567"

        /** 128 random bits in base32, in groups of four: `K7QM-3XHD-…`. */
        private fun newCode(): String {
            val bytes = ByteArray(16).also { RANDOM.nextBytes(it) }
            val bits = StringBuilder()
            for (b in bytes) bits.append(Integer.toBinaryString(b.toInt() and 0xff).padStart(8, '0'))
            while (bits.length % 5 != 0) bits.append('0')
            val chars = bits.chunked(5).map { ALPHABET[it.toInt(2)] }.joinToString("")
            return chars.chunked(4).joinToString("-")
        }

        private fun normalize(code: String): String = code.uppercase().filter { it.isLetterOrDigit() }
    }
}

/** What `/api/session` says about setup: whether it is open, and where the vault stands. */
@Serializable
data class SetupInfo(
    /** The setup code opens the first passkey. */
    val open: Boolean,
    /**
     * `none` (no `CHIRO_VAULT`), `blank` (no vault in the folder yet), `ready`, or `foreign`: the
     * folder holds files but no vault, and chiro writes nothing into it.
     */
    val vault: String,
)

@Serializable
data class SetupCheck(
    val code: String,
)

@Serializable
data class SchemeFolderView(
    val folder: String,
    val tier: String? = null,
    val about: String? = null,
    /** How IDs in the category are meant to be cut. */
    val ids: String? = null,
)

@Serializable
data class SchemeAreaView(
    val folder: String,
    val tier: String? = null,
    val categories: List<SchemeFolderView>,
)

/** A starter rule the new vault's `policies.yaml` gets. */
@Serializable
data class SchemeRuleView(
    val name: String,
    val tier: String? = null,
    val holdYears: Int? = null,
)

@Serializable
data class StructureView(
    val language: String,
    val areas: List<SchemeAreaView>,
    val rules: List<SchemeRuleView> = emptyList(),
)

/** A question of the starter scheme; its answer chooses folders, names and rules. */
@Serializable
data class SchemeQuestionView(
    val id: String,
    /** `any` (several answers), `one` or `yes_or_no`. */
    val kind: String,
    /** The answers it takes; empty for a yes-or-no question. */
    val options: List<String>,
    /** A list of options, an option, or true or false. */
    val default: JsonElement,
)

@Serializable
data class SetupView(
    /** `blank` or `ready`. */
    val vault: String,
    /** The starter structure in each language, for the default answers. */
    val structures: List<StructureView>,
    /** What the vault step may ask; `/api/setup/preview` shows the structure for other answers. */
    val questions: List<SchemeQuestionView> = emptyList(),
    /** The six steps, as far as they are done. */
    val steps: List<StepView> = emptyList(),
    /** The Overview shows the checklist: the setup made this vault, a step is open, it is not hidden. */
    val card: Boolean = false,
    /** The owner hid the checklist. */
    val hidden: Boolean = false,
)

@Serializable
data class CreateVault(
    /** `starter`: the starter structure; `system`: only the System area. */
    val structure: String,
    /** `de` or `en`: the folders' names. */
    val language: String,
    /**
     * The answers to the starter scheme's questions, only for `starter`: by question a list of
     * options, an option, or true or false. A question left out takes its default.
     */
    val answers: Map<String, JsonElement> = emptyMap(),
)

/** The address a request came from, for the throttle. */
internal fun ApplicationCall.from(): String = request.local.remoteAddress

/** The setup routes anyone may call: whether a setup code is right. Spends nothing. */
internal fun Route.setupOpenRoutes(context: OwnerContext) {
    post("/api/setup/check") {
        call.noStore()
        context.setup.guard(call.from())
        val code = call.receive<SetupCheck>().code
        if (!context.setup.isCode(code)) {
            context.setup.failed(call.from())
            throw ApiException(HttpStatusCode.Gone, SetupGate.CLOSED)
        }
        call.respond(Done(message = "The setup link is valid."))
    }
}

/** What the signed-in owner does in setup: the vault, while the folder holds none. */
internal fun Route.setupRoutes(context: OwnerContext) {
    get("/setup") { call.respond(setupView(context)) }
    setupStepRoutes(context)
    // What the starter structure would be for these answers: `?language=en&use=private,business&staff=true`.
    get("/setup/preview") {
        val query = call.request.queryParameters
        val language = query["language"] ?: throw ApiException(HttpStatusCode.BadRequest, "no language")
        call.respond(structure(language, answers(query)))
    }
    post("/setup/vault") {
        val request = call.receive<CreateVault>()
        val areas =
            when (request.structure) {
                "starter" -> true
                "system" -> false
                else -> throw ApiException(HttpStatusCode.BadRequest, "no such structure: ${request.structure}")
            }
        // Read before the folder is touched, so a wrong answer leaves it empty.
        val scheme = scheme(request.language, if (areas) request.answers.mapValues { plain(it.value) } else emptyMap())
        if (!context.setup.blank) {
            throw ApiException(
                HttpStatusCode.Conflict,
                "this chiro has a vault already; setup makes one only in an empty folder",
            )
        }
        try {
            context.vault.create { VaultInitializer(scheme).init(it, areas) }
        } catch (e: IllegalArgumentException) {
            throw ApiException(HttpStatusCode.Conflict, e.message ?: "the vault folder is not empty")
        }
        context.progress.made()
        // The answers are kept nowhere, the log included: they may say there are children or staff.
        log.info(
            "Session {} ({}) made the vault: {}, {}",
            call.owner.device,
            call.owner.name,
            if (areas) "the starter structure" else "the System area only",
            request.language,
        )
        call.respond(Done(message = "The vault is ready."))
    }
}

internal val LANGUAGES = listOf("de", "en")

/** The bundled starter scheme in [language] for [answers]; a wrong one is a 400 that says why. */
private fun scheme(
    language: String,
    answers: Map<String, Any?>,
): StarterScheme {
    if (language !in LANGUAGES) throw ApiException(HttpStatusCode.BadRequest, "no such language: $language")
    return try {
        StarterScheme.bundled(language, answers)
    } catch (e: IllegalArgumentException) {
        throw ApiException(HttpStatusCode.BadRequest, e.message ?: "the starter scheme does not take these answers")
    }
}

/** An answer as the scheme takes it: a list of strings, a string or a boolean. */
private fun plain(value: JsonElement): Any? =
    when (value) {
        is JsonNull -> null
        is JsonArray -> value.map { (it as? JsonPrimitive)?.content ?: it.toString() }
        is JsonPrimitive -> if (value.isString) value.content else value.booleanOrNull ?: value.content
        else -> value.toString()
    }

/** Answers from a query, each read by its question's kind: `use=private,business`, `staff=true`, `country=at`. */
private fun answers(query: Parameters): Map<String, Any?> {
    val questions = StarterScheme.bundled(LANGUAGES.first()).questions.associateBy { it.id }
    return query.names().filter { it != "language" }.associateWith { id ->
        val value = query[id].orEmpty()
        when (questions[id]?.kind) {
            SchemeQuestion.Kind.ANY -> value.split(',').filter { it.isNotBlank() }
            SchemeQuestion.Kind.YES_OR_NO -> value.toBooleanStrictOrNull() ?: value
            else -> value
        }
    }
}

internal fun questions(): List<SchemeQuestionView> =
    StarterScheme.bundled(LANGUAGES.first()).questions.map { q ->
        SchemeQuestionView(
            id = q.id,
            kind =
                when (q.kind) {
                    SchemeQuestion.Kind.ANY -> "any"
                    SchemeQuestion.Kind.ONE -> "one"
                    SchemeQuestion.Kind.YES_OR_NO -> "yes_or_no"
                },
            options = q.options,
            default =
                when (val d = q.default) {
                    is Boolean -> JsonPrimitive(d)
                    is Collection<*> -> JsonArray(q.options.filter { it in d }.map { JsonPrimitive(it) })
                    else -> JsonPrimitive(d.toString())
                },
        )
    }

internal fun structure(
    language: String,
    answers: Map<String, Any?> = emptyMap(),
): StructureView {
    val scheme = scheme(language, answers)
    return StructureView(
        language,
        scheme.areas.map { area ->
            val system = area.folder.number == "00-09"
            SchemeAreaView(
                area.folder.dir,
                area.folder.tier,
                // chiro's own folder (policies, clients, logs) is Sealed in every new vault.
                area.categories.map {
                    SchemeFolderView(it.dir, if (system && it.number == "01") "sealed" else it.tier, it.about, it.ids)
                },
            )
        },
        scheme.rules.map { SchemeRuleView(it.name, it.tier, it.holdYears) },
    )
}
