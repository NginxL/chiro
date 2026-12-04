package chiro.server.web

import chiro.core.clients.ClientRegistry
import chiro.core.config.DataDir
import chiro.core.config.SecretNames
import chiro.core.config.StoreStatus
import chiro.core.knownsecrets.KnownSecretsUnavailable
import chiro.core.policy.Policies
import io.ktor.http.HttpStatusCode
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.time.Clock
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText

private val log = LoggerFactory.getLogger("chiro.setup")

/** What `setup.json` in chiro's data folder keeps of the setup's steps. */
@Serializable
data class SetupRecord(
    /** When the setup made the vault: only such a vault shows the Overview's checklist. */
    val made: String? = null,
    /** Steps the owner marked done that chiro cannot tell from the vault. */
    val confirmed: List<String> = emptyList(),
    /** The owner hid the Overview's checklist. */
    val dismissed: Boolean = false,
)

/**
 * The setup's progress in `setup.json` of [dir], chiro's data folder, or the
 * vault's `.chiro/` for a run without one. It is this instance's setup, and nothing can make it
 * again: losing it shows the checklist only for a vault the setup made, and forgets the steps marked
 * done.
 */
class SetupProgress(
    private val dir: Path,
    private val clock: Clock = Clock.systemUTC(),
) {
    private val json = Json { ignoreUnknownKeys = true }
    private val file: Path get() = dir.resolve(DataDir.SETUP)

    @Synchronized
    fun get(): SetupRecord? =
        file.takeIf { it.exists() }?.let {
            runCatching { json.decodeFromString(SetupRecord.serializer(), it.readText()) }.getOrNull()
        }

    @Synchronized
    fun update(change: (SetupRecord) -> SetupRecord): SetupRecord {
        val record = change(get() ?: SetupRecord())
        DataDir.ensure(file.parent)
        val temp = file.resolveSibling(".setup.json.tmp")
        temp.writeText(json.encodeToString(SetupRecord.serializer(), record))
        Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        return record
    }

    /** The setup has made the vault. */
    fun made(): SetupRecord = update { it.copy(made = it.made ?: clock.instant().toString()) }
}

/** One step of the setup, and whether it is done. */
@Serializable
data class StepView(
    /** `passkey`, `vault`, `policies`, `services`, `phone`, `client` or `backup`. */
    val id: String,
    val done: Boolean,
    /** What chiro sees of it: "signed in on Android", "Claude Desktop". */
    val detail: String? = null,
)

@Serializable
data class StepChange(
    val done: Boolean = true,
)

@Serializable
data class CardChange(
    val hidden: Boolean = true,
)

/** A service chiro may use, whether it does, and which variables turn it on. */
@Serializable
data class ServiceView(
    val id: String,
    /** `on`, `off` or `problem`. */
    val state: String,
    /** What chiro reports: `ready`, `waiting: …`, the address. Never a secret's value. */
    val detail: String? = null,
    /** The environment variables that set it, for the "how to turn it on". */
    val variables: List<String>,
    /**
     * Where its setting comes from while on: a variable (`CHIRO_PII_URL`), a secret's
     * file (`CHIRO_SECRETS_KEY_FILE`), a companion (`the pii companion`), a page or the image.
     */
    val source: String? = null,
)

/** Steps the owner marks done; the rest chiro sees in the vault. */
private val CONFIRMABLE = setOf("policies", "services", "phone", "client", "backup")

private val PHONE = Regex("Android|iOS|iPadOS")

/** The first setup's steps, and the backups, as far as they are done. */
internal fun steps(context: OwnerContext): List<StepView> {
    val confirmed =
        context.progress
            .get()
            ?.confirmed
            .orEmpty()
            .toSet()
    val blank = context.setup.blank
    val snapshot = if (blank) null else context.snapshot()
    val passkeys = context.passkeys.all()
    val phone = context.passkeys.sessions().firstOrNull { PHONE.containsMatchIn(it.agent) }
    val clients =
        snapshot
            ?.let { runCatching { ClientRegistry.of(it).clients }.getOrNull() }
            .orEmpty()
            .filter { it.kind == null && it.revoked == null }
    val services = services(context)
    val on = services.count { it.state == "on" }
    return listOf(
        StepView("passkey", passkeys.isNotEmpty(), passkeys.joinToString { it.name }.ifEmpty { null }),
        StepView("vault", !blank),
        StepView(
            "policies",
            "policies" in confirmed,
            snapshot?.let { s ->
                Policies.of(s)?.let { p ->
                    "default tier ${p.tiers.firstOrNull { it.id == p.defaultTier }?.name ?: p.defaultTier}"
                }
            },
        ),
        StepView("services", "services" in confirmed, "$on of ${services.size} on"),
        StepView(
            "phone",
            "phone" in confirmed || (phone != null && context.pushes),
            listOf(
                phone?.let { "signed in on ${it.agent}" } ?: "not signed in on a phone yet",
                if (context.pushes) "pushes set up" else "no pushes",
            ).joinToString("; "),
        ),
        StepView(
            "client",
            "client" in confirmed || clients.isNotEmpty(),
            clients.joinToString { it.name }.ifEmpty { null },
        ),
        // Backups: done with the first snapshot to any target.
        context.backups.let { b ->
            val last = b?.lastSnapshot()
            val status = b?.status()
            StepView(
                "backup",
                "backup" in confirmed || last != null,
                when {
                    status == null -> "not set up"
                    last != null -> "last snapshot ${last.time.take(16).replace('T', ' ')} UTC"
                    else -> status
                },
            )
        },
    )
}

/** What chiro uses and what it does without, for the services step. */
internal fun services(context: OwnerContext): List<ServiceView> {
    val workers = context.workers()

    val env = context.environment

    fun worker(
        id: String,
        status: String?,
        variables: List<String>,
        source: String?,
    ): ServiceView {
        val state =
            when {
                status == null || status == "off" -> "off"
                status.startsWith("waiting") || status.startsWith("unavailable") -> "problem"
                else -> "on"
            }
        return ServiceView(id, state, status, variables, source.takeIf { state != "off" })
    }
    val publicUrl = context.publicUrl
    // The master key: it keeps the keys and passwords set in the web app, and the known-secrets list.
    val store = context.secretResolver.status()
    val secrets =
        when {
            env.problems[SecretNames.MASTER_KEY] != null ->
                ServiceView("secrets", "problem", env.problems[SecretNames.MASTER_KEY], listOf(SecretNames.MASTER_KEY))
            store.state == StoreStatus.LOCKED ->
                ServiceView("secrets", "problem", store.message, listOf(SecretNames.MASTER_KEY))
            !context.secrets.configured -> ServiceView("secrets", "off", null, listOf(SecretNames.MASTER_KEY))
            else ->
                try {
                    val entries =
                        context.secrets
                            .current()
                            .entries.size
                    val stored = context.secretResolver.stored().size
                    ServiceView(
                        "secrets",
                        "on",
                        "$stored set in the web app, $entries known ${if (entries == 1) "secret" else "secrets"}",
                        listOf(SecretNames.MASTER_KEY),
                        env.source(SecretNames.MASTER_KEY),
                    )
                } catch (e: KnownSecretsUnavailable) {
                    ServiceView("secrets", "problem", "unusable: ${e.message}", listOf(SecretNames.MASTER_KEY))
                }
        }
    val keys = context.secretResolver.environment()
    val anthropic = listOf("ANTHROPIC_API_KEY", "ANTHROPIC_AUTH_TOKEN").any { keys[it] != null }
    val classifier = if (context.setup.blank) null else runCatching { context.classifier() }.getOrNull()
    return listOf(
        secrets,
        ServiceView(
            "address",
            when {
                publicUrl == null -> "off"
                publicUrl.startsWith("https://") -> "on"
                else -> "problem"
            },
            publicUrl,
            listOf("CHIRO_PUBLIC_URL"),
            publicUrl?.let { "CHIRO_PUBLIC_URL" },
        ),
        worker(
            "ocr",
            workers.ocr,
            listOf("CHIRO_OCR", "CHIRO_OCR_JOBS", "CHIRO_OCR_LANGUAGES"),
            env.source("CHIRO_OCR") ?: "the image",
        ),
        worker("pii", workers.pii, listOf("CHIRO_PII_URL"), env.source("CHIRO_PII_URL")),
        worker("injection", workers.injection, listOf("CHIRO_PII_URL"), env.source("CHIRO_PII_URL")),
        worker(
            "semantic",
            context.vault.semanticSearch,
            listOf("CHIRO_OLLAMA_URL", "CHIRO_EMBED_MODEL"),
            env.source("CHIRO_OLLAMA_URL"),
        ),
        keys.problems["CHIRO_NTFY_TOKEN"].let { problem ->
            ServiceView(
                "pushes",
                when {
                    problem != null -> "problem"
                    context.notifier != null -> "on"
                    else -> "off"
                },
                problem ?: if (context.notifier != null) "configured" else null,
                listOf("CHIRO_NTFY_URL", "CHIRO_NTFY_TOKEN"),
                env.source("CHIRO_NTFY_URL").takeIf { context.notifier != null },
            )
        },
        context.backups.let { b ->
            val status = b?.status()
            val to = b?.running().orEmpty().map { it.config.target }
            ServiceView(
                "backup",
                when {
                    status == null -> "off"
                    status.startsWith("failed") || status.startsWith("overdue") -> "problem"
                    else -> "on"
                },
                status?.let { "$it, to ${to.joinToString(" and ")}" },
                // An rclone remote's variables are named after it.
                chiro.core.backup.BackupConfig.VARIABLES + "RCLONE_CONFIG_<NAME>_…",
                // Backups are set on the Backups page alone.
                status?.let { "the Backups page" },
            )
        },
        listOf(
            "ANTHROPIC_API_KEY",
            "ANTHROPIC_AUTH_TOKEN",
        ).firstNotNullOfOrNull { keys.problems[it] }.let { problem ->
            ServiceView(
                "classifier",
                when {
                    problem != null -> "problem"
                    classifier != null -> "on"
                    else -> "off"
                },
                when {
                    problem != null -> problem
                    classifier != null -> "on"
                    anthropic -> "a key is set; turn it on in Clients"
                    else -> null
                },
                listOf("ANTHROPIC_API_KEY"),
                "the Clients page".takeIf { classifier != null },
            )
        },
    )
}

/** The steps after the vault: what is done, the services, a test push. */
internal fun Route.setupStepRoutes(context: OwnerContext) {
    post("/setup/steps/{id}") {
        val id = call.parameters["id"].orEmpty()
        if (id !in CONFIRMABLE) throw ApiException(HttpStatusCode.NotFound, "This step cannot be marked done.")
        val done = call.receive<StepChange>().done
        context.progress.update { r ->
            r.copy(confirmed = if (done) (r.confirmed + id).distinct() else r.confirmed - id)
        }
        call.respond(setupView(context))
    }
    post("/setup/card") {
        val hidden = call.receive<CardChange>().hidden
        context.progress.update { it.copy(dismissed = hidden) }
        call.respond(setupView(context))
    }
    get("/setup/services") { call.respond(services(context)) }
    post("/setup/test-push") {
        val notifier =
            context.notifier
                ?: throw ApiException(
                    HttpStatusCode.Conflict,
                    "No pushes are set up: CHIRO_NTFY_URL is not set.",
                )
        val instance = context.publicUrl?.substringAfter("://")?.substringBefore('/') ?: "chiro"
        if (!notifier.test(instance)) {
            throw ApiException(
                HttpStatusCode.BadGateway,
                "The push did not go out: ntfy did not take it. chiro's log has the reason.",
            )
        }
        log.info("Session {} ({}) sent a test push", call.owner.device, call.owner.name)
        call.respond(Done(message = "Sent. It should be on your phone within seconds."))
    }
}

/** `/api/setup`: where the vault stands, the starter structures, the steps and the checklist. */
internal fun setupView(context: OwnerContext): SetupView {
    val steps = steps(context)
    val record = context.progress.get()
    return SetupView(
        vault = if (context.setup.blank) "blank" else "ready",
        structures = LANGUAGES.map { structure(it) },
        questions = questions(),
        steps = steps,
        card = record?.made != null && !record.dismissed && steps.any { !it.done },
        hidden = record?.dismissed == true,
    )
}
