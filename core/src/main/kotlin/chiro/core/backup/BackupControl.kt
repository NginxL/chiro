package chiro.core.backup

import chiro.core.approval.Notifier
import chiro.core.config.DataDir
import chiro.core.config.Environment
import chiro.core.config.SecretResolver
import chiro.core.journal.AuditRecord
import chiro.core.service.VaultService
import chiro.core.util.Ulid
import java.time.Clock

/** A target as the Backups page shows it: its settings, its configuration, and its schedule while on. */
data class TargetState(
    val target: BackupTarget,
    val config: BackupConfig,
    /** Null while the target is off. */
    val backups: Backups?,
    val record: BackupRecord,
)

/**
 * The backups of one instance, as the Backups page sets them: several
 * targets, each with its own schedule on a thread of its own, and one rhythm for all of them; the
 * environment gives only secrets and paths. A target is not changed while its backup or check runs,
 * and the schedule not while any does, nor a backup's secret.
 */
class BackupControl(
    private val vault: VaultService,
    val settings: BackupSettingsStore,
    private val notifier: Notifier? = null,
    private val clock: Clock = Clock.systemUTC(),
    /** The environment, the web app's secrets read in: read again for every configuration. */
    private val env: () -> Environment = { SecretResolver.current.environment() },
    private val log: (String) -> Unit = {},
    private val warn: (String) -> Unit = {},
    /** Each target's status, beside the settings. */
    val records: BackupRecords =
        BackupRecords(
            settings.file
                .toAbsolutePath()
                .parent
                .resolve(DataDir.BACKUP),
        ),
    /** Makes the schedule for a target's configuration; tests give their own. */
    private val make: (BackupConfig) -> Backups = { config ->
        Backups(vault, config, notifier, clock, log = log, warn = warn, records = records)
    },
) : AutoCloseable {
    /** The running schedules, by target id, in the settings' order; replaced whole on a change. */
    @Volatile
    private var schedules: Map<String, Backups> =
        run {
            // Older settings first, then made at once, so the page shows the backups early.
            settings.migrate(log, warn)?.let { records.adopt(it) }
            shown().let { s -> s.targets.filter { it.enabled }.associate { it.id to make(config(it, s.schedule)) } }
        }

    @Volatile
    private var started = false

    /** The schedule of the target [id]; null when there is none or it is off. */
    fun schedule(id: String): Backups? = schedules[id]

    /** Every running schedule. */
    fun running(): List<Backups> = schedules.values.toList()

    @Synchronized
    fun start(): BackupControl {
        started = true
        val vars = env().asMap
        // Settings only on the page; an old variable still set is no longer read.
        BackupConfig.stale(vars).forEach { warn("$it is no longer read; set it on the Backups page") }
        // Backblaze B2 through its S3 API.
        BackupConfig.b2(vars).forEach {
            warn(
                "$it is no longer read: add Backblaze B2 as an S3 target, with its S3 endpoint and its key as " +
                    "AWS_ACCESS_KEY_ID and AWS_SECRET_ACCESS_KEY",
            )
        }
        // A backup's rclone gets only its own remote's variables.
        Rclone.ignored(vars).forEach {
            warn(
                "$it is not passed to rclone: a backup's rclone gets only its remote's RCLONE_CONFIG_<NAME>_… variables",
            )
        }
        if (schedules.isEmpty()) log("Backups: off (add a target on the Backups page)")
        schedules.values.forEach { it.start() }
        return this
    }

    /** The settings the page shows: the saved ones, or the defaults before any. */
    fun shown(): BackupSettings = settings.get() ?: BackupSettings()

    /** Every target, on or off, with its configuration and status. */
    fun targets(): List<TargetState> {
        val s = shown()
        val now = schedules
        return s.targets.map { t ->
            val backups = now[t.id]
            TargetState(t, backups?.config ?: config(t, s.schedule), backups, records.get(t.id))
        }
    }

    /**
     * Adds [asked] and starts its schedule; refused when its fields do not fit, a variable it needs is
     * missing, or there is a target of its remote kind already (restic's variables hold one account of
     * each kind). A remote target needs [confirm] ([ConfirmNeeded] otherwise), and says so in a push
     * and the audit log: a session, a stolen one too, cannot send the daily copy elsewhere
     * unnoticed.
     */
    @Synchronized
    fun add(
        asked: BackupTarget,
        confirm: Boolean = false,
    ): BackupTarget {
        val s = shown()
        val target =
            asked.normalized().copy(
                id = BackupTarget.newId(asked.kind, s.targets.map { it.id }),
                enabled = true,
            )
        // rclone's remotes have names, so its targets differ by remote instead.
        if (target.kind.remote && target.kind.unavailable == null && target.kind != TargetKind.RCLONE) {
            require(s.targets.none { it.kind == target.kind }) {
                "there is a ${target.kind.label} target already, and restic's variables hold one account of each " +
                    "kind; change that target instead"
            }
        }
        requireNewFolder(target, s.targets)
        val config = config(target, s.schedule)
        config.problem?.let { throw IllegalArgumentException(it) }
        if (target.kind.remote && !confirm) throw ConfirmNeeded(config.target)
        settings.save(s.copy(targets = s.targets + target))
        records.remove(target.id)
        schedules = schedules + (target.id to begin(config))
        log("Backups: now also to ${config.target}, as set on the Backups page")
        audit("added", config.target)
        if (target.kind.remote) {
            notifier?.notice(
                "chiro: backups go elsewhere now",
                "Backups now also go to ${config.target}. If you did not set this, sign out every browser and check Backups.",
                urgent = true,
            )
        }
        return target
    }

    /**
     * Changes the target [id] to [asked]: its fields, or on and off. Sending a remote target to another
     * address, or turning one on, needs [confirm], as a new target does; turning a target off sends a
     * push. A target
     * that now names another repository starts its status afresh.
     */
    @Synchronized
    fun change(
        id: String,
        asked: BackupTarget,
        confirm: Boolean = false,
    ): BackupTarget {
        val s = shown()
        val before =
            s.targets.firstOrNull { it.id == id } ?: throw NoSuchElementException("there is no backup target '$id'")
        val target = asked.copy(kind = before.kind).normalized().copy(id = id)
        // Turning a target off cuts a run there short (a remote that hangs); any other change waits for it.
        if (target.enabled || target.repository != before.repository) idle(id)
        requireNewFolder(target, s.targets.filter { it.id != id })
        val config = config(target, s.schedule)
        if (target.enabled) config.problem?.let { throw IllegalArgumentException(it) }
        val moved = target.repository != before.repository
        // A remote target that is turned on, or sent to another address, sends the copy there anew.
        val sends = target.enabled && target.kind.remote && (moved || !before.enabled)
        if (sends && !confirm) throw ConfirmNeeded(config.target)
        settings.save(s.copy(targets = s.targets.map { if (it.id == id) target else it }))
        schedules[id]?.close()
        if (moved) records.remove(id)
        schedules = if (target.enabled) schedules + (id to begin(config)) else schedules - id
        val was = BackupConfig.display(before.repository)
        if (moved) {
            log("Backups: '$id' now goes to ${config.target}")
            audit("changed", config.target)
        }
        if (sends) {
            val how = if (moved) "instead of $was" else "again"
            notifier?.notice(
                "chiro: backups go elsewhere now",
                "Backups now go to ${config.target} $how. If you did not set this, sign out every browser and check Backups.",
                urgent = true,
            )
        }
        if (target.enabled != before.enabled) {
            log("Backups: ${config.target} turned ${if (target.enabled) "on" else "off"}")
            audit(if (target.enabled) "turned_on" else "turned_off", config.target)
            if (!target.enabled) stopped(config.target, "was turned off")
        }
        return target
    }

    /**
     * Removes the target [id]: its schedule stops, a run there is cut short, its status goes, its
     * repository stays where it is (restic leaves a lock in it, which a later run there removes).
     */
    @Synchronized
    fun remove(id: String) {
        val s = shown()
        val before =
            s.targets.firstOrNull { it.id == id } ?: throw NoSuchElementException("there is no backup target '$id'")
        settings.save(s.copy(targets = s.targets.filter { it.id != id }))
        schedules[id]?.close()
        schedules = schedules - id
        records.remove(id)
        val target = BackupConfig.display(before.repository)
        log("Backups: removed the target $target; its repository stays there")
        audit("removed", target)
        if (before.enabled) stopped(target, "was removed")
    }

    /** Sets the rhythm of every target, and starts their schedules with it; not while a backup or a check runs. */
    @Synchronized
    fun schedule(asked: BackupSchedule) {
        val next = asked.copy(times = asked.times.map { it.trim() }.filter { it.isNotEmpty() })
        val problems = next.problems()
        require(problems.isEmpty()) { problems.joinToString("; ") }
        for (b in schedules.values) {
            b.state().let {
                check(
                    !it.running && !it.checking,
                ) { "a backup or a check runs; change the schedule when it is done" }
            }
        }
        val s = shown()
        settings.save(s.copy(schedule = next))
        schedules.values.forEach { it.close() }
        schedules = s.targets.filter { it.enabled }.associate { it.id to begin(config(it, next)) }
        log("Backups: daily at ${next.times.joinToString()}, as set on the Backups page")
    }

    /** Where backups go to a remote without a password, for the warning bar. */
    fun unencryptedRemotes(): List<String> =
        schedules.values
            .map {
                it.config
            }.filter { it.unencryptedRemote }
            .map { it.target }

    /** The password and the remote targets' credentials, by name: set (and how), with a problem, or unset. */
    fun secrets(): List<SecretRead> = BackupConfig.secrets(vault.vault, env())

    /** Where the secret [name] stands as the backups read it; never its value. */
    fun state(name: String): chiro.core.config.SecretState = env().state(name)

    /** The rclone remotes the environment or the web app defines; their values never leave chiro. */
    fun remotes(): List<Rclone.Remote> = Rclone.remotes(env().asMap)

    /**
     * Runs [change], a change to a backup's secret, while no backup or check runs, and then makes
     * every schedule again with what it changed: a new password or account counts from the next run.
     * Throws [IllegalStateException] while one runs, as a change to a target does.
     */
    @Synchronized
    fun <T> secretsChanged(change: () -> T): T {
        schedules.keys.forEach { idle(it) }
        val result = change()
        val s = shown()
        schedules.values.forEach { it.close() }
        schedules = s.targets.filter { it.enabled }.associate { it.id to begin(config(it, s.schedule)) }
        return result
    }

    /**
     * One line for the overview, the setup and the services list: the worst of the targets that are
     * on (a failure, then overdue, then a run, then none yet), named when there are several; null
     * while none is on.
     */
    fun status(): String? {
        val all = schedules.values.toList()
        if (all.isEmpty()) return null
        val each = all.map { it to it.status() }
        val (worst, status) =
            each.minBy { (_, st) ->
                RANK.indexOfFirst { st.startsWith(it) }.let {
                    if (it <
                        0
                    ) {
                        RANK.size
                    } else {
                        it
                    }
                }
            }
        return if (all.size > 1 && status != "ok") "$status (${worst.config.label})" else status
    }

    /** The newest snapshot of any target that is on. */
    fun lastSnapshot(): SnapshotRecord? =
        schedules.values.mapNotNull { it.record().lastSnapshot }.maxByOrNull { it.time }

    private fun config(
        target: BackupTarget,
        schedule: BackupSchedule,
    ): BackupConfig = BackupConfig.of(target, schedule, vault.vault, env())

    private fun begin(config: BackupConfig): Backups = make(config).let { if (started) it.start() else it }

    private fun idle(id: String) {
        schedules[id]?.state()?.let {
            check(!it.running && !it.checking) { "a backup or a check runs there; change it when it is done" }
        }
    }

    /** A folder, or an rclone remote, takes one target. */
    private fun requireNewFolder(
        target: BackupTarget,
        others: List<BackupTarget>,
    ) {
        when (target.kind) {
            TargetKind.FOLDER -> {
                val folder = target.folder.trimEnd('/')
                require(others.none { it.kind == TargetKind.FOLDER && it.folder.trimEnd('/') == folder }) {
                    "backups go to $folder already"
                }
            }
            TargetKind.RCLONE ->
                require(others.none { it.kind == TargetKind.RCLONE && it.remote == target.remote }) {
                    "backups go to the rclone remote ${target.remote} already"
                }
            else -> Unit
        }
    }

    /** A push when backups stop going somewhere: a stolen session must not end a copy unnoticed. */
    private fun stopped(
        target: String,
        how: String,
    ) {
        notifier?.notice(
            "chiro: backups no longer go to $target",
            "The backup target $target $how on the Backups page; its snapshots stay there. If you did not do " +
                "this, sign out every browser and check Backups.",
            urgent = true,
        )
    }

    private fun audit(
        decision: String,
        target: String,
    ) {
        runCatching {
            vault.audit()?.append(
                AuditRecord(
                    by = "user",
                    request = Ulid.next(clock.instant()),
                    tool = "backup_target",
                    decision = decision,
                    target = target,
                ),
            )
        }.onFailure { warn("Backups: the audit log was not written: ${it.message}") }
    }

    override fun close() {
        schedules.values.forEach { it.close() }
    }

    companion object {
        /** Statuses from the worst: what the summary of several targets shows first. */
        private val RANK = listOf("failed", "overdue", "running", "no backup yet", "ok")
    }
}

/** Sending the backups to [target], a remote, needs the owner's confirmation. */
class ConfirmNeeded(
    val target: String,
) : Exception("backups would go to $target, off this server; confirm it")
