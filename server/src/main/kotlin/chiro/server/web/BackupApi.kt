package chiro.server.web

import chiro.core.backup.BackupConfig
import chiro.core.backup.BackupControl
import chiro.core.backup.BackupExcludes
import chiro.core.backup.BackupFailure
import chiro.core.backup.BackupPlace
import chiro.core.backup.BackupSchedule
import chiro.core.backup.BackupTarget
import chiro.core.backup.CheckRecord
import chiro.core.backup.ConfirmNeeded
import chiro.core.backup.FailureRecord
import chiro.core.backup.Mounts
import chiro.core.backup.Rclone
import chiro.core.backup.ResticException
import chiro.core.backup.RestoreRecord
import chiro.core.backup.SecretRead
import chiro.core.backup.SnapshotRecord
import chiro.core.backup.TargetKind
import chiro.core.backup.TargetState
import io.ktor.http.HttpStatusCode
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import org.slf4j.LoggerFactory
import java.time.ZoneId

private val log = LoggerFactory.getLogger("chiro.backup")

/** A failed run or clean-up, for the owner: when, in plain words, and what restic said. */
@Serializable
data class BackupFailureView(
    val time: String,
    val kind: String,
    val words: String,
    val detail: String,
    /** What to do about it, for a cause chiro knows (an rclone remote's). */
    val hint: String? = null,
)

/** What the backups leave out: the cache always, folders and patterns the vault names. */
@Serializable
data class BackupExcludesView(
    val folders: List<String>,
    val patterns: List<String>,
    val documents: Int,
)

/** `/api/backup`: the targets and how each stands, the shared schedule, and what to add. Never a secret. */
@Serializable
data class BackupView(
    val targets: List<BackupTargetView> = emptyList(),
    /** The rhythm of every target. */
    val schedule: BackupSchedule = BackupSchedule(),
    /** The server's time zone, which the times are in. */
    val zone: String = ZoneId.systemDefault().id,
    /** How long a target may go without a snapshot before it counts as overdue. */
    val overdueAfterHours: Long? = null,
    /** The kinds of target, each with the variables it needs, set or not (by name only). */
    val kinds: List<TargetKindView> = emptyList(),
    /** `CHIRO_BACKUP_PASSWORD`, the repositories' password: set or not; none for now. */
    val password: BackupSecretView? = null,
    /** Whether keys and passwords can be set in the web app, and what to do when they cannot. */
    val store: StoreView? = null,
    /** Disks and shares mounted into chiro's container, where a folder target could go. */
    val places: List<BackupPlace> = emptyList(),
    /**
     * chiro runs in a container: a folder target needs a disk mounted into it, so with no
     * [places] the wizard shows the disk as unavailable. Outside one, any folder on a disk works.
     */
    val container: Boolean = false,
    /** Every file of the vault, as the first backup copies it; for the wizard's "What you need". */
    val vaultBytes: Long? = null,
    val excludes: BackupExcludesView? = null,
)

/** One target and how its backups stand. */
@Serializable
data class BackupTargetView(
    val id: String,
    val kind: TargetKind,
    /** The folder, or the kind (`S3`). */
    val label: String,
    /** restic's repository, without a URL's password. */
    val target: String,
    val enabled: Boolean,
    val remote: Boolean,
    /** A remote without a password: the warning. */
    val unencrypted: Boolean,
    /** Its fields, for the form that changes it. */
    val settings: BackupTarget,
    /** What keeps it from running: a field, a variable. */
    val problem: String? = null,
    /** `off`, `ok`, `running`, `failed: …`, `overdue`, `no backup yet`. */
    val status: String,
    val running: Boolean = false,
    /** While it runs: `checking` the repository, `making` it, or `backing up`. */
    val phase: String? = null,
    /** The repository was found or made once: a missing one is then a failure, never made again on its own. */
    val ready: Boolean = false,
    /** When chiro made the repository, if it did. */
    val made: String? = null,
    val checking: Boolean = false,
    val next: String? = null,
    val overdue: Boolean = false,
    val lastAttempt: String? = null,
    val last: SnapshotRecord? = null,
    val failure: BackupFailureView? = null,
    val cleanup: BackupFailureView? = null,
    val snapshots: Int? = null,
    /** The last test restore and repository check, and when the next are due. */
    val restore: RestoreRecord? = null,
    val check: CheckRecord? = null,
    val nextRestore: String? = null,
    val nextCheck: String? = null,
)

/** A kind of target the page offers, and the variables it needs. */
@Serializable
data class TargetKindView(
    val kind: TargetKind,
    val label: String,
    val remote: Boolean,
    /** Why it cannot be added yet (sftp); null when it can. */
    val unavailable: String? = null,
    /** A remote kind with a target already: one account each, so no second one. rclone: every remote has one. */
    val taken: Boolean = false,
    val variables: List<BackupSecretView> = emptyList(),
    /** rclone: the remotes chiro's environment defines, each with its own variables. */
    val remotes: List<RcloneRemoteView> = emptyList(),
    /** rclone: the types whose options chiro knows, so the wizard names them before a remote is defined. */
    val types: List<RcloneTypeView> = emptyList(),
)

/** An rclone type chiro knows: the options a remote of it takes, by rclone's names. No value. */
@Serializable
data class RcloneTypeView(
    val type: String,
    val options: List<RcloneOptionView>,
)

@Serializable
data class RcloneOptionView(
    /** As its variable ends: `TOKEN` for `RCLONE_CONFIG_<NAME>_TOKEN`. */
    val option: String,
    val required: Boolean,
    val help: String,
    /** False for an option that is no secret, such as pCloud's host name: the page may show its value. */
    val secret: Boolean = true,
)

/** An rclone remote the environment defines: its name, its type, its variables by name. Never a value. */
@Serializable
data class RcloneRemoteView(
    /** As the repository names it: `pcloud` for `RCLONE_CONFIG_PCLOUD_…`. */
    val name: String,
    /** The backend, such as `pcloud`; no secret. */
    val type: String,
    /** Its type's variable and each option's: `set`, or a `problem` (a token rclone cannot read). */
    val variables: List<BackupSecretView>,
    /** A target goes there already. */
    val taken: Boolean = false,
)

private fun FailureRecord.view() =
    BackupFailureView(time, kind, runCatching { BackupFailure.valueOf(kind).words }.getOrDefault(kind), detail, hint)

/**
 * A secret the backups read, from the environment or the web app: its name, whether and how it is
 * set. Never its value, but for an rclone option chiro knows is no secret (pCloud's host name).
 */
@Serializable
data class BackupSecretView(
    val name: String,
    /** `set`, `unset` or `problem`. */
    val state: String,
    /** `NAME` or `NAME_FILE`, the variable that set it. */
    val via: String? = null,
    val problem: String? = null,
    /** An rclone option the page knows: unset is fine, and [help] says when to set it. */
    val optional: Boolean = false,
    /** What an rclone option the page knows holds. */
    val help: String? = null,
    /** Where it comes from, the environment or the web app, and when it changed. */
    val secret: KeyView? = null,
    /** The value of an rclone option chiro knows is no secret, such as pCloud's host name; never of any other. */
    val value: String? = null,
)

private fun SecretRead.view() =
    BackupSecretView(
        name,
        when {
            problem != null -> "problem"
            secret != null -> "set"
            else -> "unset"
        },
        via,
        problem,
        secret = KeyView.of(state),
    )

private fun BackupControl.view(state: TargetState): BackupTargetView {
    val config = state.config
    val b = state.backups
    val now = b?.state()
    val record = now?.record ?: state.record
    return BackupTargetView(
        id = state.target.id,
        kind = state.target.kind,
        label = config.label,
        target = config.target,
        enabled = state.target.enabled,
        remote = config.remote,
        unencrypted = state.target.enabled && config.unencryptedRemote,
        settings = state.target,
        problem = config.problem,
        status = b?.status() ?: "off",
        running = now?.running ?: false,
        phase = now?.phase,
        ready = record.wasReady,
        made = record.made,
        checking = now?.checking ?: false,
        next = now?.next?.toString(),
        overdue = now?.overdue ?: false,
        lastAttempt = record.lastAttempt,
        last = record.lastSnapshot,
        failure = record.failure?.view(),
        cleanup = record.cleanup?.view(),
        snapshots = record.snapshots,
        restore = record.restore,
        check = record.check,
        nextRestore = now?.nextRestore?.toString(),
        nextCheck = now?.nextCheck?.toString(),
    )
}

internal fun backupView(context: OwnerContext): BackupView {
    val control = context.backups ?: return BackupView()
    val settings = control.shown()
    val secrets = control.secrets().associateBy { it.name }
    val used =
        settings.targets
            .filter { it.kind == TargetKind.RCLONE }
            .map { it.remote }
            .toSet()
    val remotes =
        control.remotes().map { r ->
            val type = Rclone.typeVariable(r.name)
            val problems = r.problems
            // The options of a type the page knows, set or not; then the others the environment or the app sets.
            val known =
                Rclone.KNOWN[r.type].orEmpty().map { o ->
                    val name = Rclone.prefix(r.name) + o.option
                    val state =
                        when {
                            name in problems -> "problem"
                            name in r.options -> "set"
                            else -> "unset"
                        }
                    val secret = control.state(name)
                    BackupSecretView(
                        name,
                        state,
                        secret.via,
                        problems[name],
                        optional = !o.required,
                        help = o.help,
                        secret = KeyView.of(secret),
                        value = r.options[name]?.value?.takeIf { !o.secret },
                    )
                }
            val others =
                r.options.keys.filter { name -> known.none { it.name == name } }.map { name ->
                    val secret = KeyView.of(control.state(name))
                    problems[name]?.let { BackupSecretView(name, "problem", problem = it, secret = secret) }
                        ?: BackupSecretView(name, "set", secret.via, secret = secret)
                }
            val typeState = control.state(type)
            RcloneRemoteView(
                r.name,
                r.type,
                listOf(BackupSecretView(type, "set", typeState.via, secret = KeyView.of(typeState), value = r.type)) +
                    known + others,
                taken = r.name in used,
            )
        }
    val snapshot = runCatching { context.snapshot() }.getOrNull()
    val excludes = snapshot?.let { runCatching { BackupExcludes.of(it) }.getOrNull() }
    val overdue =
        runCatching {
            BackupConfig(repository = "", times = BackupConfig.parseTimes(settings.schedule.times.joinToString(",")))
        }.getOrNull()
            ?.overdueAfter
            ?.toHours()
    return BackupView(
        targets = control.targets().map { control.view(it) },
        schedule = settings.schedule,
        overdueAfterHours = overdue,
        kinds =
            TargetKind.entries.map { kind ->
                TargetKindView(
                    kind,
                    kind.label,
                    kind.remote,
                    kind.unavailable,
                    taken =
                        if (kind == TargetKind.RCLONE) {
                            remotes.isNotEmpty() && remotes.all { it.taken }
                        } else {
                            kind.remote && settings.targets.any { it.kind == kind }
                        },
                    variables = kind.variables.mapNotNull { secrets[it]?.view() },
                    remotes = if (kind == TargetKind.RCLONE) remotes else emptyList(),
                    types =
                        if (kind == TargetKind.RCLONE) {
                            Rclone.KNOWN.map { (type, options) ->
                                RcloneTypeView(
                                    type,
                                    options.map { RcloneOptionView(it.option, it.required, it.help, it.secret) },
                                )
                            }
                        } else {
                            emptyList()
                        },
                )
            },
        password = secrets[BackupConfig.PASSWORD]?.view(),
        store = StoreView.of(context.secretResolver.status()),
        places = Mounts.places(),
        container = Mounts.inContainer(),
        vaultBytes = snapshot?.sizes?.values?.sum(),
        excludes = excludes?.let { BackupExcludesView(it.folders, it.patterns, it.documents) },
    )
}

/**
 * The Backups page's routes: the status, adding, changing and removing
 * a target (a new repository's first run starts at once), the shared schedule, and for each target a
 * run now, a test restore, and making its repository again.
 */
internal fun Route.backupRoutes(context: OwnerContext) {
    fun control() = context.backups ?: throw ApiException(HttpStatusCode.Conflict, NO_VAULT)

    fun target(id: String?) =
        control().schedule(id.orEmpty())
            ?: throw ApiException(HttpStatusCode.Conflict, "The backup target '$id' is off or not there.")

    /** [block], with the control's refusals as answers: 409 to confirm or wait, 400 for what does not fit. */
    suspend fun io.ktor.server.application.ApplicationCall.changing(block: () -> Unit) {
        try {
            // Stopping a target waits for its run to end, which takes restic some seconds.
            withContext(Dispatchers.IO) { block() }
        } catch (e: ConfirmNeeded) {
            // The backup wizard reads the address out of this text and asks for it itself: it stays as it is.
            return respond(HttpStatusCode.Conflict, ApiError(e.message!!))
        } catch (e: NoSuchElementException) {
            throw ApiException(HttpStatusCode.NotFound, e.message ?: "There is no such backup target.")
        } catch (e: IllegalStateException) {
            throw ApiException(HttpStatusCode.Conflict, e.message ?: "The backups cannot change now. Try again later.")
        } catch (e: IllegalArgumentException) {
            throw ApiException(HttpStatusCode.BadRequest, e.message ?: "These backup settings are not valid.")
        }
        respond(backupView(context))
    }

    get("/backup") { call.respond(backupView(context)) }
    post("/backup/targets") {
        val asked = call.receive<BackupTarget>()
        // A remote target needs the owner's word: `?confirm=true`.
        val confirm = call.request.queryParameters["confirm"] == "true"
        call.changing {
            val added = control().add(asked, confirm)
            log.info(
                "Session {} ({}) added the backup target {}",
                call.owner.device,
                call.owner.name,
                BackupConfig.display(added.repository),
            )
            // Its first run makes the repository and backs up; the wizard shows it.
            control().schedule(added.id)?.runNow()
        }
    }
    post("/backup/targets/{id}") {
        val id = call.parameters["id"].orEmpty()
        val asked = call.receive<BackupTarget>()
        val confirm = call.request.queryParameters["confirm"] == "true"
        call.changing {
            val before =
                control()
                    .shown()
                    .targets
                    .firstOrNull { it.id == id }
                    ?.repository
            val changed = control().change(id, asked, confirm)
            // Another repository: its first run makes it, as a new target's does.
            if (changed.enabled && changed.repository != before) control().schedule(id)?.runNow()
            log.info(
                "Session {} ({}) set the backup target {}: {}",
                call.owner.device,
                call.owner.name,
                id,
                if (changed.enabled) "on, to ${BackupConfig.display(changed.repository)}" else "off",
            )
        }
    }
    delete("/backup/targets/{id}") {
        val id = call.parameters["id"].orEmpty()
        call.changing {
            control().remove(id)
            log.info("Session {} ({}) removed the backup target {}", call.owner.device, call.owner.name, id)
        }
    }
    post("/backup/schedule") {
        val asked = call.receive<BackupSchedule>()
        call.changing {
            control().schedule(asked)
            log.info("Session {} ({}) set the backup schedule", call.owner.device, call.owner.name)
        }
    }
    post("/backup/targets/{id}/run") {
        val backups = target(call.parameters["id"])
        backups.runNow() ?: throw ApiException(HttpStatusCode.Conflict, "A backup is running already.")
        log.info("Session {} ({}) started a backup to {}", call.owner.device, call.owner.name, backups.config.target)
        call.respond(HttpStatusCode.Accepted, backupView(context))
    }
    post("/backup/targets/{id}/check") {
        val backups = target(call.parameters["id"])
        backups.checkNow()
            ?: throw ApiException(
                HttpStatusCode.Conflict,
                "A backup or a test restore is running, or there is no snapshot yet.",
            )
        log.info(
            "Session {} ({}) started a test restore from {}",
            call.owner.device,
            call.owner.name,
            backups.config.target,
        )
        call.respond(HttpStatusCode.Accepted, backupView(context))
    }
    post("/backup/targets/{id}/init") {
        val backups = target(call.parameters["id"])
        // One at a time; a second click, or a second browser, waits and finds it made.
        val made =
            try {
                withContext(Dispatchers.IO) { backups.init() }
            } catch (e: IllegalStateException) {
                throw ApiException(HttpStatusCode.Conflict, e.message ?: "The repository could not be made.")
            } catch (e: ResticException) {
                // A folder on no disk is the owner's to fix; anything else is restic's answer.
                if (e.failure ==
                    BackupFailure.NOT_ON_DISK
                ) {
                    throw ApiException(HttpStatusCode.Conflict, e.hint ?: e.detail)
                }
                throw ApiException(
                    HttpStatusCode.BadGateway,
                    "restic could not make the repository: ${sentence(e.said)}",
                )
            }
        if (made) {
            log.info(
                "Session {} ({}) made the backup repository at {}",
                call.owner.device,
                call.owner.name,
                backups.config.target,
            )
            // The first snapshot right away: the owner waits to see it work.
            backups.runNow()
        }
        call.respond(backupView(context))
    }
}
