package chiro.server.web

import chiro.core.approval.Approvals
import chiro.core.classify.CloudClassifier
import chiro.core.knownsecrets.KnownSecretsSource
import chiro.core.ocr.OcrTools
import chiro.core.owner.Passkeys
import chiro.core.policy.Policies
import chiro.core.policy.TierResolver
import chiro.core.redaction.GatewayRedaction
import chiro.core.service.VaultService
import chiro.core.text.Thumbnails
import chiro.core.vault.Document
import chiro.core.vault.Filed
import chiro.core.vault.Location
import chiro.core.vault.VaultSnapshot
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.createRouteScopedPlugin
import io.ktor.server.application.install
import io.ktor.server.request.path
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.route
import kotlinx.serialization.Serializable

/** What the owner API needs of the running server. */
class OwnerContext(
    val vault: VaultService,
    /** chiro's data folder; null for a run without one, which keeps its files in `.chiro/`. */
    val data: java.nio.file.Path? =
        chiro.core.config.DataDir
            .locate(),
    val approvals: Approvals,
    /** The owner's passkeys and sessions. */
    val passkeys: Passkeys,
    val auth: OwnerAuth,
    /** Redaction as the gateway does it; null without a PII detector. */
    val redaction: GatewayRedaction?,
    val secrets: KnownSecretsSource,
    /** The background workers' states for the overview. */
    val workers: () -> Workers,
    /** Where browsers reach chiro (`CHIRO_PUBLIC_URL`); null when unset. */
    val publicUrl: String?,
    /** Whether pushes are configured (`CHIRO_NTFY_URL`). */
    val pushes: Boolean,
    /** The opt-in cloud classifier for inbox intake, as the watcher uses it; null keeps it local. */
    val classifier: () -> CloudClassifier? = { null },
    /** OCRmyPDF and Tesseract; null when `CHIRO_OCR=off`. */
    val ocrTools: OcrTools? = null,
    /** The owner's long work: OCR runs and imports, one at a time. */
    val jobs: Jobs = Jobs(),
    /** The OCR page's check of files not looked at yet, in the background. */
    val ocrCheck: Background = Background("chiro-ocr-check"),
    /** Import sessions, staged outside the vault. */
    val imports: ImportSessions = ImportSessions(ImportSessions.locate()),
    /** The client CLI's import keys. */
    val cliKeys: CliKeys = CliKeys.of(vault.vault, data),
    /** First setup: the code a new instance logs, and whether the folder holds a vault yet. */
    val setup: SetupGate = SetupGate(vault.vault, passkeys),
    /** The pushes to the owner's phone (`CHIRO_NTFY_URL`), for the setup's test push; null without. */
    val notifier: chiro.core.approval.Notifier? = null,
    /** Small pictures of documents' first pages, kept in `.chiro/thumbs/`. */
    val thumbnails: Thumbnails = Thumbnails.of(vault.vault),
    /** Scheduled restic backups, as the environment or the Backups page sets them. */
    val backups: chiro.core.backup.BackupControl? = null,
    /** The mail accounts chiro reads, and where their settings are kept; null for a chiro without them. */
    val mail: chiro.core.mail.MailControl? = null,
    val mailSettings: chiro.core.mail.MailSettingsStore? = null,
    /** The vault's mirrors; null without a place for them. */
    val mirrors: chiro.core.mirror.Mirrors? = null,
    /** chiro's environment as it reads it; tests pass their own. */
    val environment: chiro.core.config.Environment = chiro.core.config.Environment.current,
    /** The server's `chiro doctor`: one check at a time, the last one kept. */
    val doctor: DoctorRuns? = null,
    /**
     * The one place a secret is looked up by name: [environment] first, then the keys and passwords
     * set in the web app. Without a data folder, the environment alone.
     */
    val secretResolver: chiro.core.config.SecretResolver =
        chiro.core.config.SecretResolver(
            environment,
            data?.let {
                chiro.core.config.SecretStore(it.resolve(chiro.core.config.DataDir.STORED_SECRETS))
            },
        ),
    /** The AI providers chiro calls itself, and where the ones the owner added are kept. */
    val providers: chiro.core.ai.Providers = chiro.core.ai.Providers(env = { secretResolver.environment() }),
    val aiSettings: chiro.core.ai.AiSettingsStore? = null,
    /** The Chat page's conversations and turns; null for a chiro without one. */
    val chat: ChatTurns? = null,
) {
    /** The setup's steps the owner marked done, and its checklist. */
    val progress: SetupProgress =
        SetupProgress(
            chiro.core.config.DataDir
                .state(vault.vault, data),
        )

    /** The WebAuthn ceremonies of the owner's sign-in. */
    val webAuthn: WebAuthn = WebAuthn(passkeys)

    /** Where passkeys work, from `CHIRO_PUBLIC_URL` (or localhost for local runs). */
    fun relyingParty(call: ApplicationCall): RelyingParty = RelyingParty.of(publicUrl, call)

    /** The vault as chiro last read it; a sync first when it has not yet. */
    fun snapshot(): VaultSnapshot = vault.snapshot ?: run { vault.sync() }.let { vault.snapshot!! }

    fun policies(snapshot: VaultSnapshot): Policies =
        Policies.of(snapshot) ?: throw ApiException(HttpStatusCode.Conflict, NO_POLICIES)

    fun resolver(snapshot: VaultSnapshot): TierResolver = TierResolver(policies(snapshot), snapshot.folderNotes)

    /** A document by its id, or 404. */
    fun document(
        snapshot: VaultSnapshot,
        id: String,
    ): Document =
        id.takeIf { ID.matches(it) }?.let { snapshot.document(it) }
            ?: throw ApiException(HttpStatusCode.NotFound, "This document is not in the vault (any more).")

    /**
     * A folder named by the browser: it must be one that exists below the vault (never a path
     * outside it, never the System area's own files).
     */
    fun folder(
        snapshot: VaultSnapshot,
        path: String,
    ): String {
        val clean = path.trim().trim('/')
        if (clean.isEmpty() || clean.split('/').any { it.isEmpty() || it == "." || it == ".." }) {
            throw ApiException(HttpStatusCode.BadRequest, "\"$path\" is not a folder path.")
        }
        val dir = vault.vault.resolve(clean).normalize()
        if (!dir.startsWith(vault.vault.normalize()) ||
            !java.nio.file.Files
                .isDirectory(dir)
        ) {
            throw ApiException(HttpStatusCode.NotFound, "There is no folder \"$path\".")
        }
        return clean
    }

    companion object {
        val ID = Regex("^[0-9A-Z]{26}$")

        /** The answer when the vault's policies.yaml is missing: chiro reads every tier from it. */
        const val NO_POLICIES =
            "The vault has no policies.yaml in its system folder (00-09 System/01 …). Restore it from a " +
                "backup, or copy the one chiro init writes into a new vault."

        /** The answer to a tier [policies] does not have. */
        fun noTier(
            policies: Policies,
            tier: String,
        ): ApiException =
            ApiException(
                HttpStatusCode.BadRequest,
                "There is no tier \"$tier\". The tiers are ${policies.tiers.joinToString { it.id }}.",
            )
    }
}

/** The background workers, for the overview. */
data class Workers(
    val ocr: String?,
    val pii: String?,
    val injection: String?,
    /** Analysed, of how many need it. */
    val piiCoverage: Pair<Int, Int>? = null,
    /** Checked as they are now, of how many it reads. */
    val injectionCoverage: Pair<Int, Int>? = null,
)

/** A refusal with its status, answered as `{"error": …}`. */
class ApiException(
    val status: HttpStatusCode,
    override val message: String,
) : Exception(message)

@Serializable
data class ApiError(
    val error: String,
)

/**
 * [text] as the sentence the web app shows unchanged: a capital first and a full stop last. Texts
 * from core (the plan engine's reasons, a library's refusal) are lower-case fragments. A first word
 * that is a name stays as it is written: chiro, restic, a file's name.
 */
internal fun sentence(text: String): String {
    val t = text.trim()
    if (t.isEmpty()) return t
    val first = t.substringBefore(' ').trimEnd(',', ';', ':')
    val word = first.isNotEmpty() && first.all { it in 'a'..'z' || it == '\'' } && first.substringBefore('\'') !in NAMES
    val capital = if (word) t.replaceFirstChar { it.uppercaseChar() } else t
    return if (capital.last() in ".!?…") capital else "$capital."
}

/** [texts] as sentences, each once, in one answer. */
internal fun sentences(texts: List<String>): String = texts.map(::sentence).distinct().joinToString(" ")

/** Names that are written small, also at the start of a sentence. */
private val NAMES = setOf("chiro", "restic", "rclone", "ntfy", "tailscale")

/** What the API and the gateway answer while this chiro has no vault. */
internal const val NO_VAULT = "This chiro has no vault yet. Set CHIRO_VAULT to the vault's folder and restart chiro."

/** What they answer while the vault folder holds files but no chiro vault, which chiro leaves alone. */
internal const val FOREIGN_VAULT =
    "This chiro's vault folder holds files but no chiro vault, so chiro serves nothing from it and writes nothing " +
        "into it. Its log says what to do."

@Serializable
data class Done(
    val ok: Boolean = true,
    val message: String? = null,
)

/**
 * The owner API under `/api`. `/api/status` (counts, open to anyone) and
 * `/api/session` (whether this browser is signed in) answer without a session; everything else
 * needs the owner's, and changes need the CSRF token.
 */
fun Route.ownerApi(context: OwnerContext) {
    cliConnectRoutes(context)
    passkeyOpenRoutes(context)
    setupOpenRoutes(context)
    get("/api/session") {
        val session = context.auth.session(call)
        val rp = context.relyingParty(call)
        call.noStore()
        call.respond(
            SessionInfo(
                signedIn = session != null,
                device = session?.let { DeviceRef(it.device, it.name) },
                csrf = session?.csrf,
                passkeys =
                    PasskeyState(
                        ready = rp is RelyingParty.Ready,
                        message = (rp as? RelyingParty.Refused)?.message,
                        origin = (rp as? RelyingParty.Ready)?.origin,
                        enrolled = context.passkeys.all().isNotEmpty(),
                    ),
                setup = SetupInfo(open = context.setup.open, vault = context.setup.state),
            ),
        )
    }
    route("/api") {
        install(OwnerOnly) {
            auth = context.auth
            keys = context.cliKeys
        }
        sessionRoutes(context)
        setupRoutes(context)
        overviewRoutes(context)
        documentRoutes(context)
        inboxRoutes(context)
        planRoutes(context)
        trashAndClientRoutes(context)
        policyRoutes(context)
        secretsAndOcrRoutes(context)
        importRoutes(context)
        backupRoutes(context)
        mirrorRoutes(context)
        serverRoutes(context)
        keysRoutes(context)
        aiRoutes(context)
        mailRoutes(context)
        chatRoutes(context)
        doctorRoutes(context)
        // A path the API does not have is a 404 in JSON, never the web app's page.
        route("{rest...}") {
            handle {
                call.respond(
                    HttpStatusCode.NotFound,
                    ApiError("chiro's API has no such route. Reload the page: it may be older than this chiro."),
                )
            }
        }
    }
}

internal class OwnerOnlyConfig {
    lateinit var auth: OwnerAuth
    var keys: CliKeys? = null
}

/** Refuses every call that is not the owner's before a route sees it. */
internal val OwnerOnly =
    createRouteScopedPlugin("OwnerOnly", ::OwnerOnlyConfig) {
        val auth = pluginConfig.auth
        val keys = pluginConfig.keys
        onCall { call ->
            // Ktor merges routes by path: these share the /api node but answer anyone.
            if (call.request.path() in OPEN) return@onCall
            call.noStore()
            // The client CLI's key opens the import routes and nothing else.
            if (keys != null && call.request.path().startsWith("/api/imports")) {
                val bearer =
                    call.request.headers["Authorization"]
                        ?.removePrefix("Bearer ")
                        ?.trim()
                val key = bearer?.takeIf { it.startsWith(CliKeys.KEY_PREFIX) }?.let { keys.authenticate(it) }
                if (key != null) {
                    call.attributes.put(SESSION, OwnerSession("key:${key.id}", key.name, "", ""))
                    return@onCall
                }
            }
            val refusal = ownerCheck(call, auth)
            if (refusal != null) call.respond(HttpStatusCode.fromValue(refusal.status), ApiError(refusal.message))
        }
    }

/** The paths below /api that answer without the owner: counts, and whether this browser is signed in. */
private val OPEN =
    setOf(
        "/api/status",
        "/api/session",
        "/api/cli/connect",
        "/api/cli/token",
        "/api/passkeys/login/options",
        "/api/passkeys/login",
        "/api/passkeys/enroll/options",
        "/api/passkeys/enroll",
        "/api/setup/check",
    )

internal fun ApplicationCall.noStore() {
    response.headers.append("Cache-Control", "no-store")
}

/** A summary of a document for lists: what the owner needs to tell it apart. */
@Serializable
data class DocSummary(
    val id: String?,
    val path: String,
    val folder: String,
    val fileName: String,
    val title: String,
    val date: String? = null,
    val correspondent: String? = null,
    val type: String? = null,
    val tags: List<String> = emptyList(),
    val tier: String? = null,
    val zone: String,
    val kind: String,
    val flags: List<String> = emptyList(),
    val held: Boolean = false,
    val added: String? = null,
    /** When a filed document was filed: its `filed`, else `added`; null outside the vault's folders. */
    val filed: String? = null,
)

internal fun summary(
    document: Document,
    resolver: TierResolver?,
): DocSummary {
    val meta = document.meta
    val resolution = resolver?.takeIf { document.location.zone == Location.Zone.VAULT }?.resolve(document)
    return DocSummary(
        id = meta.id,
        path = document.path,
        folder = document.location.folder,
        fileName = document.fileName,
        title = meta.title ?: document.fileName.substringBeforeLast('.'),
        date = meta.date?.toString(),
        correspondent = meta.correspondent,
        type = meta.type,
        tags = meta.tags,
        tier = resolution?.effective,
        zone =
            document.location.zone.name
                .lowercase(),
        kind = document.kind.name.lowercase(),
        flags = meta.flags,
        held = resolution?.held == true,
        added = meta.raw["added"]?.toString(),
        filed =
            (meta.raw[Filed.KEY] ?: meta.raw["added"])
                ?.toString()
                ?.takeIf { document.location.zone == Location.Zone.VAULT },
    )
}

@Serializable
data class SessionInfo(
    val signedIn: Boolean,
    val device: DeviceRef? = null,
    val csrf: String? = null,
    /** Whether passkeys work here and one is enrolled: what the sign-in page offers. */
    val passkeys: PasskeyState? = null,
    /** First setup: whether its code is open, and whether there is a vault yet. */
    val setup: SetupInfo? = null,
)

@Serializable
data class DeviceRef(
    val id: String,
    val name: String,
)
