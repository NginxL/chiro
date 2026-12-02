package chiro.core.backup

import chiro.core.approval.Notifier
import chiro.core.journal.AuditRecord
import chiro.core.service.VaultService
import chiro.core.util.Ulid
import kotlinx.serialization.Serializable
import java.nio.file.Files
import java.nio.file.Path
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZonedDateTime
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import kotlin.io.path.deleteIfExists
import kotlin.io.path.writeText

/** The last snapshot chiro made. */
@Serializable
data class SnapshotRecord(
    val id: String,
    val time: String,
    /** Files and bytes the snapshot holds: the vault without what the backup leaves out. */
    val files: Long = 0,
    val bytes: Long = 0,
    /** What the run added to the repository, before compression. */
    val added: Long = 0,
    val seconds: Double = 0.0,
)

/** A run that failed: when, in which words a push may carry, and what restic said. */
@Serializable
data class FailureRecord(
    val time: String,
    /** [BackupFailure]'s name. */
    val kind: String,
    /** For the owner only: restic's words (with paths), never the password. */
    val detail: String,
    /** What to do about it, for a cause chiro knows (an rclone remote's). */
    val hint: String? = null,
)

/**
 * What `backup.json` keeps of one target's backups, in [BackupRecords]: the status of
 * this server's backups, in chiro's data folder beside their settings.
 */
@Serializable
data class BackupRecord(
    /** When chiro first saw backups set up: overdue counts from here until the first snapshot. */
    val since: String? = null,
    val lastAttempt: String? = null,
    val lastSnapshot: SnapshotRecord? = null,
    /** The last failure; it stands until a run succeeds. */
    val failure: FailureRecord? = null,
    /** Snapshots of this host in the repository, after the last `forget`. */
    val snapshots: Int? = null,
    val lastPrune: String? = null,
    /** A clean-up (`forget`, `prune`) that failed after a good snapshot; the backup itself stands. */
    val cleanup: FailureRecord? = null,
    /** Pushes sent: the failure, and the last reminder that backups are overdue. */
    val pushedFailure: Boolean = false,
    val pushedOverdue: String? = null,
    /** The last test restore and repository check, and whether their failure was pushed. */
    val restore: RestoreRecord? = null,
    val check: CheckRecord? = null,
    val pushedRestore: Boolean = false,
    val pushedCheck: Boolean = false,
    /**
     * When restic first found the repository, or chiro made it. From then on a missing
     * repository is a failure (a disk not mounted), never made again on its own.
     */
    val ready: String? = null,
    /** When chiro made the repository, if it did. */
    val made: String? = null,
) {
    /** The repository was there once: found, made, or written to. */
    val wasReady: Boolean get() = ready != null || lastSnapshot != null
}

/** How the backups stand, for the web app. */
data class BackupState(
    val config: BackupConfig,
    val record: BackupRecord,
    val running: Boolean,
    val next: Instant?,
    val overdue: Boolean,
    /** A test restore or repository check runs now. */
    val checking: Boolean = false,
    /** When the next test restore and repository check are due; null when off or before a snapshot. */
    val nextRestore: Instant? = null,
    val nextCheck: Instant? = null,
    /** While a run goes on: [Backups.CHECKING] the repository, [Backups.MAKING] it, or [Backups.BACKING_UP]. */
    val phase: String? = null,
)

/**
 * Scheduled restic backups of the vault to one target; each target has its own,
 * on a thread of its own. Every few minutes it looks whether a run is
 * due: at the times of [BackupConfig.times], at once after a start that missed one, an hour after
 * a failure. A run backs up the vault without the vault lock; if a change was journalled while it
 * read, it runs again under the lock, quickly, since restic then reads only what changed, so the
 * newest snapshot never holds half of a plan. It pushes when a run fails and when backups are
 * overdue, says nothing of the vault's contents in the push, and records each run in the audit log.
 */
class Backups(
    private val vault: VaultService,
    val config: BackupConfig,
    private val notifier: Notifier? = null,
    private val clock: Clock = Clock.systemUTC(),
    private val restic: Restic = Restic(config),
    private val log: (String) -> Unit = {},
    private val warn: (String) -> Unit = {},
    /** How often the schedule is looked at, and how long after start the first look comes. */
    private val every: Duration = Duration.ofMinutes(5),
    private val firstLook: Duration = Duration.ofMinutes(5),
    /** Where each target's status is kept. */
    private val records: BackupRecords = BackupRecords.of(vault.vault),
) : AutoCloseable {
    private val executor: ScheduledExecutorService =
        Executors.newSingleThreadScheduledExecutor { Thread(it, "chiro-backup-${config.id}").apply { isDaemon = true } }

    /** How pushes name the target: "to /backup/chiro", "to S3". */
    private val to = "to ${config.label}"

    @Volatile
    private var running = false

    @Volatile
    private var started = false

    @Volatile
    private var checking = false

    /** Where a run stands, for the page; null between runs. */
    @Volatile
    private var phase: String? = null

    fun record(): BackupRecord = records.get(config.id)

    private fun update(change: (BackupRecord) -> BackupRecord): BackupRecord = records.update(config.id, change)

    /** Starts the schedule. */
    fun start(): Backups {
        started = true
        update { it.copy(since = it.since ?: clock.instant().toString()) }
        config.problem?.let { warn("Backups $to: $it") }
        log(
            "Backups: to ${config.target} at ${config.times.joinToString()} (${config.zone}), " +
                "keeping ${config.keep ?: "all"}",
        )
        executor.scheduleWithFixedDelay(::look, firstLook.toMillis(), every.toMillis(), TimeUnit.MILLISECONDS)
        return this
    }

    fun state(now: Instant = clock.instant()): BackupState {
        val record = record()
        return BackupState(
            config = config,
            record = record,
            running = running,
            next = if (started) maxOf(due(record), now) else null,
            overdue = overdue(record, now),
            checking = checking,
            nextRestore = if (started) restoreDue(record)?.let { maxOf(it, now) } else null,
            nextCheck = if (started) checkDue(record)?.let { maxOf(it, now) } else null,
            phase = phase.takeIf { running },
        )
    }

    /** One line for the overview: `ok`, `running`, `failed: …`, `overdue`, `no backup yet`. */
    fun status(now: Instant = clock.instant()): String {
        val record = record()
        return when {
            running -> "running"
            config.problem != null -> "failed: ${BackupFailure.CONFIG.words}"
            record.failure != null -> "failed: ${BackupFailure.valueOf(record.failure.kind).words}"
            record.restore?.passed == false -> "failed: the test restore found problems"
            record.check?.passed == false -> "failed: the repository check found problems"
            overdue(record, now) -> "overdue"
            record.lastSnapshot == null -> "no backup yet"
            else -> "ok"
        }
    }

    /** Runs a backup now, on the schedule's thread; false when one runs already. */
    @Synchronized
    fun runNow(): Future<*>? {
        if (running) return null
        running = true
        phase = CHECKING
        return executor.submit {
            try {
                backup()
            } finally {
                running = false
            }
        }
    }

    /** Runs a test restore and a repository check now, on the schedule's thread; null when one runs already. */
    @Synchronized
    fun checkNow(): Future<*>? {
        if (running || checking || record().lastSnapshot == null) return null
        checking = true
        return executor.submit {
            try {
                restoreCheck()
                repositoryCheck()
            } finally {
                checking = false
            }
        }
    }

    /** One `init` at a time: the owner may click twice, or two browsers at once. */
    private val making = Any()

    /**
     * Makes the repository at the target again, on the owner's word, after one that was there went
     * missing; true when this call made it. One call at a time: a second waits for the
     * first, and where the repository is there by then, made by it or before, the answer is false,
     * not a failure.
     */
    fun init(): Boolean =
        synchronized(making) {
            reachable()
            if (restic.exists()) return false
            if (running) throw IllegalStateException("a backup is running")
            create()
            true
        }

    /**
     * `restic init` at the target, under [making]: only on a disk. A folder on no
     * mounted disk would get the repository where the disk should be, so it is refused.
     */
    private fun create() {
        config.folder()?.let { folder ->
            Mounts.notOnDisk(folder)?.let {
                throw ResticException(BackupFailure.NOT_ON_DISK, "chiro did not run restic init there", hint = it)
            }
        }
        restic.init()
        val now = clock.instant().toString()
        update { it.copy(ready = now, made = now) }
        log("Backups: made a restic repository at ${config.target}")
        audit("init", "made", target = config.target)
    }

    /** rclone's look at an rclone target's remote while it goes on. */
    private var probing: CompletableFuture<ResticException?>? = null

    /**
     * For an rclone target, rclone's quick look at the remote before restic: a remote that
     * refuses rclone fails here at once, in rclone's words, instead of restic retrying until its time
     * is up. Callers at the same time share one look. Does nothing for any other target.
     */
    internal fun reachable() {
        if (Rclone.place(config.repository) == null) return
        val look =
            synchronized(this) {
                probing?.takeIf { !it.isDone } ?: CompletableFuture
                    .supplyAsync(
                        {
                            try {
                                restic.probe()
                                null
                            } catch (e: ResticException) {
                                e
                            }
                        },
                        { Thread(it, "chiro-backup-${config.id}-probe").apply { isDaemon = true }.start() },
                    ).also { probing = it }
            }
        look.get()?.let { throw it }
    }

    /** When the next run is due after the last attempt; the last attempt's failure retries after an hour. */
    internal fun due(record: BackupRecord): Instant {
        // Never tried: due at once, whatever the clock says by the time it is asked.
        val last = record.lastAttempt?.let(Instant::parse) ?: return Instant.EPOCH
        val scheduled = nextScheduled(last)
        return if (record.failure != null) minOf(scheduled, last.plus(RETRY)) else scheduled
    }

    /** The first time of the schedule after [after]. */
    internal fun nextScheduled(after: Instant): Instant {
        val local = ZonedDateTime.ofInstant(after, config.zone)
        return (0L..1L)
            .flatMap { day ->
                config.times.map {
                    local
                        .toLocalDate()
                        .plusDays(day)
                        .atTime(it)
                        .atZone(config.zone)
                }
            }.map { it.toInstant() }
            .filter { it.isAfter(after) }
            .min()
    }

    internal fun overdue(
        record: BackupRecord,
        now: Instant,
    ): Boolean {
        val since =
            record.lastSnapshot?.time?.let(Instant::parse)
                ?: record.since?.let(Instant::parse)
                ?: return false
        return Duration.between(since, now) > config.overdueAfter
    }

    /** The schedule's look: a run when one is due, a reminder when backups are overdue. */
    internal fun look() {
        try {
            val record = record()
            val now = clock.instant()
            if (!running && !now.isBefore(due(record))) {
                running = true
                try {
                    backup()
                } finally {
                    running = false
                }
            }
            remind(clock.instant())
            // The checks after the backup, never beside it: the same thread, one after the other.
            val after = record()
            if (!running && after.failure == null && !clock.instant().isBefore(restoreDue(after) ?: Instant.MAX)) {
                checking(::restoreCheck)
            }
            if (!running && after.failure == null && !clock.instant().isBefore(checkDue(record()) ?: Instant.MAX)) {
                checking(::repositoryCheck)
            }
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        } catch (e: Exception) {
            warn("Backups $to: the schedule failed: ${e.javaClass.simpleName}: ${e.message}")
        }
    }

    private fun checking(block: () -> Unit) {
        checking = true
        try {
            block()
        } finally {
            checking = false
        }
    }

    /**
     * When the next test restore is due: [BackupConfig.restoreEvery] after the last, a day after one
     * that could not be made, at once after the first snapshot; null when off or before a snapshot.
     */
    internal fun restoreDue(record: BackupRecord): Instant? {
        val every = config.restoreEvery ?: return null
        if (record.lastSnapshot == null) return null
        val last = record.restore ?: return Instant.EPOCH
        return Instant.parse(last.time).plus(if (last.error != null) RETRY_CHECK else every)
    }

    /** When the next repository check is due, as [restoreDue]. */
    internal fun checkDue(record: BackupRecord): Instant? {
        val every = config.checkEvery ?: return null
        if (record.lastSnapshot == null) return null
        val last = record.check ?: return Instant.EPOCH
        return Instant.parse(last.time).plus(if (last.detail != null && last.passed) RETRY_CHECK else every)
    }

    /**
     * A test restore: the last snapshot into a folder of its own below
     * [BackupConfig.restoreDir], every document compared with its notes file, the folder removed.
     */
    internal fun restoreCheck() {
        // One test restore at a time, whatever the target, so that two never fill the disk.
        RESTORES.lockInterruptibly()
        try {
            restoreCheckAlone()
        } finally {
            RESTORES.unlock()
        }
    }

    private fun restoreCheckAlone() {
        val last = record().lastSnapshot ?: return
        val began = clock.instant()
        val started = System.nanoTime()
        val base = config.restoreDir
        val dir = base.resolve("run-${Ulid.next(began)}")
        val result =
            try {
                reachable()
                Files.createDirectories(base)
                // A run that died (a restarted container) leaves its folder behind.
                Files
                    .list(base)
                    .use { s ->
                        s.filter { it.fileName.toString().startsWith("run-") && it != dir }.toList()
                    }.forEach { it.toFile().deleteRecursively() }
                val free = Files.getFileStore(base).usableSpace
                val needs = last.bytes + SPARE
                if (free < needs) {
                    throw ResticException(
                        BackupFailure.FAILED,
                        "not enough space in $base for a test restore: it needs ${needs / 1_000_000} MB, " +
                            "${free / 1_000_000} MB are free (CHIRO_RESTORE_CHECK_DIR names another place)",
                    )
                }
                val folder =
                    restic
                        .snapshots()
                        .firstOrNull { it.id == last.id }
                        ?.paths
                        ?.singleOrNull()
                        ?: throw ResticException(
                            BackupFailure.FAILED,
                            "snapshot ${last.id.take(8)} is not in the repository",
                        )
                Files.createDirectories(dir)
                once { restic.restore(last.id, folder, dir) }
                RestoreCompare.compare(dir, vault.vault, began.toString(), last.id) {
                    (System.nanoTime() - started) / 1e9
                }
            } catch (e: ResticException) {
                RestoreRecord(began.toString(), last.id, passed = false, error = e.said)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                return
            } catch (e: Exception) {
                RestoreRecord(
                    began.toString(),
                    last.id,
                    passed = false,
                    error = "${e.javaClass.simpleName}: ${e.message}",
                )
            } finally {
                runCatching { dir.toFile().deleteRecursively() }
            }
        val problems =
            listOfNotNull(
                result.error,
                "${result.damagedCount} damaged".takeIf { result.damagedCount > 0 },
                "${result.missingCount} missing".takeIf { result.missingCount > 0 },
            ).joinToString(", ")
        if (result.passed) {
            log(
                "Backups $to: test restore of ${last.id.take(
                    8,
                )} passed: ${result.documents} documents as their notes files say, " +
                    "${result.files} files in ${result.seconds.toLong()} s",
            )
        } else {
            warn("Backups $to: test restore of ${last.id.take(8)} failed: $problems")
        }
        audit(
            "restore_check",
            if (result.passed) "passed" else "failed",
            target = config.target,
            snapshot = last.id,
            files = result.documents.toLong(),
            bytes = result.bytes,
            error = problems.ifEmpty { null },
        )
        val before = record()
        update { it.copy(restore = result, pushedRestore = if (result.passed) false else it.pushedRestore) }
        if (!result.passed && !before.pushedRestore) {
            val words =
                if (result.error != null) {
                    "The test restore could not be made."
                } else {
                    val off = result.damagedCount + result.missingCount
                    "The test restore found $off of ${result.documents} documents not as their notes files say."
                }
            notifier?.notice(
                "chiro: test restore from ${config.label} failed",
                "$words See Backups in chiro.",
                urgent = true,
            )
            update { it.copy(pushedRestore = true) }
        }
    }

    /** `restic check` with a twelfth of the data read, a different twelfth each week, so all of it in a quarter. */
    internal fun repositoryCheck() {
        val began = clock.instant()
        val week = ZonedDateTime.ofInstant(began, config.zone).get(java.time.temporal.IsoFields.WEEK_OF_WEEK_BASED_YEAR)
        val subset = "${week % 12 + 1}/12"
        val record =
            try {
                reachable()
                val problem = once { restic.check(subset) }
                CheckRecord(began.toString(), problem == null, subset, problem)
            } catch (e: ResticException) {
                // restic could not look (the repository is away): no verdict, try again tomorrow.
                CheckRecord(began.toString(), true, subset, e.said)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                return
            }
        if (record.passed && record.detail == null) {
            log("Backups: repository check of ${config.target} passed, data $subset read")
        } else if (!record.passed) {
            warn("Backups $to: repository check failed: ${record.detail}")
        }
        if (record.detail == null || !record.passed) {
            audit(
                "repository_check",
                if (record.passed) "passed" else "failed",
                target = config.target,
                error = record.detail?.take(200),
            )
        }
        val before = record()
        update { it.copy(check = record, pushedCheck = if (record.passed) false else it.pushedCheck) }
        if (!record.passed && !before.pushedCheck) {
            notifier?.notice(
                "chiro: backup check of ${config.label} failed",
                "restic's check of the backup repository at ${config.label} found errors. See Backups in chiro.",
                urgent = true,
            )
            update { it.copy(pushedCheck = true) }
        }
    }

    /** A reminder that backups are overdue: once when they become so, then daily. */
    private fun remind(now: Instant) {
        val record = record()
        if (!overdue(record, now)) return
        val last = record.pushedOverdue?.let(Instant::parse)
        if (last != null && Duration.between(last, now) < Duration.ofDays(1)) return
        val since = record.lastSnapshot?.time
        warn("Backups $to: overdue; the last snapshot is from ${since ?: "never"}")
        notifier?.notice(
            "chiro: backup $to overdue",
            if (since == null) {
                "No backup $to has worked yet. See Backups in chiro."
            } else {
                "No backup $to since ${since.take(10)}. See Backups in chiro."
            },
            urgent = true,
        )
        update { it.copy(pushedOverdue = now.toString()) }
    }

    /** One run: check, back up, again under the lock if the vault changed meanwhile, forget, count. */
    internal fun backup() {
        val began = clock.instant()
        update { it.copy(lastAttempt = began.toString()) }
        val excludeFile = Files.createTempFile("chiro-backup", ".exclude")
        try {
            phase = CHECKING
            config.problem?.let { throw ResticException(BackupFailure.CONFIG, it) }
            reachable()
            if (restic.exists()) {
                if (record().ready == null) update { it.copy(ready = clock.instant().toString()) }
            } else if (record().wasReady) {
                // It was there: a disk not mounted, a folder emptied. Never made again on its own.
                throw ResticException(
                    BackupFailure.NO_REPOSITORY,
                    "no restic repository at ${config.target} any more",
                    hint =
                        if (config.folder() != null) {
                            "if the disk is not mounted, mount it; else make the repository again on the Backups page"
                        } else {
                            "if it was deleted, make the repository again on the Backups page"
                        },
                )
            } else {
                // A target's first run makes its repository.
                phase = MAKING
                synchronized(making) { create() }
            }
            phase = BACKING_UP
            val snapshot = vault.snapshot ?: run { vault.sync() }.let { vault.snapshot!! }
            // The real path: restic records every folder on the way, and a symlink there would end the tree.
            val path = vault.vault.toRealPath()
            val excludes = BackupExcludes.of(snapshot, path)
            excludeFile.writeText(excludes.lines.joinToString("\n", postfix = "\n"))
            val seq = vault.journal()?.lastSeq()
            var summary = once { pass(path, excludeFile) }
            if (vault.journal()?.lastSeq() != seq) {
                log("Backups: the vault changed during the backup; again, under the vault lock")
                summary = vault.exclusive { once { pass(path, excludeFile) } }
            }
            val made =
                SnapshotRecord(
                    id = summary.snapshotId ?: "",
                    time = clock.instant().toString(),
                    files = summary.totalFiles,
                    bytes = summary.totalBytes,
                    added = summary.dataAdded,
                    seconds = summary.seconds,
                )
            log(
                "Backups: snapshot ${made.id.take(8)} to ${config.target}: ${made.files} files, " +
                    "${made.bytes / 1_000_000} MB, ${made.added / 1_000_000} MB new, in ${made.seconds.toLong()} s",
            )
            audit(
                "backup",
                "backed_up",
                target = config.target,
                snapshot = made.id,
                files = made.files,
                bytes = made.bytes,
            )
            val before = record()
            update {
                it.copy(
                    lastSnapshot = made,
                    failure = null,
                    pushedFailure = false,
                    pushedOverdue = null,
                    cleanup = null,
                )
            }
            if (before.pushedFailure || before.pushedOverdue != null) {
                notifier?.notice("chiro: backups $to work again", "A backup $to worked again just now.", urgent = false)
            }
            cleanUp()
        } catch (e: ResticException) {
            failed(e)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        } catch (e: Exception) {
            failed(ResticException(BackupFailure.FAILED, "${e.javaClass.simpleName}: ${e.message}"))
        } finally {
            phase = null
            excludeFile.deleteIfExists()
        }
    }

    private fun pass(
        path: Path,
        excludeFile: Path,
    ): BackupSummary =
        restic.backup(path, excludeFile) { partial, _ ->
            // Files restic could not read: the snapshot stands, the run counts as failed.
            update {
                it.copy(
                    lastSnapshot =
                        SnapshotRecord(
                            partial.snapshotId ?: "",
                            clock.instant().toString(),
                            partial.totalFiles,
                            partial.totalBytes,
                            partial.dataAdded,
                            partial.seconds,
                        ),
                )
            }
        }

    /** [block], once more after removing stale locks when the repository was locked: a restarted container leaves one. */
    private fun <T> once(block: () -> T): T =
        try {
            block()
        } catch (e: ResticException) {
            if (e.failure != BackupFailure.LOCKED) throw e
            restic.unlock()
            block()
        }

    /** `forget` after every snapshot, `prune` weekly, then the count. A failure here leaves the snapshot standing. */
    private fun cleanUp() {
        val record = record()
        val prune = record.lastPrune?.let { Duration.between(Instant.parse(it), clock.instant()) > PRUNE_EVERY } ?: true
        try {
            config.keep?.let { once { restic.forget(it, prune) } }
            val count = restic.snapshots().size
            update {
                it.copy(
                    snapshots = count,
                    lastPrune = if (prune && config.keep != null) clock.instant().toString() else it.lastPrune,
                )
            }
        } catch (e: ResticException) {
            warn("Backups $to: clean-up failed: ${e.message}")
            update { it.copy(cleanup = FailureRecord(clock.instant().toString(), e.failure.name, e.detail)) }
        }
    }

    private fun failed(e: ResticException) {
        warn("Backups $to: ${e.message}")
        audit("backup", "failed", target = config.target, error = e.failure.words)
        val record =
            update { it.copy(failure = FailureRecord(clock.instant().toString(), e.failure.name, e.detail, e.hint)) }
        if (!record.pushedFailure) {
            notifier?.notice(
                "chiro: backup $to failed",
                "The backup $to failed: ${e.failure.words}. chiro tries again in an hour; see Backups in chiro.",
                urgent = true,
            )
            update { it.copy(pushedFailure = true) }
        }
    }

    private fun audit(
        tool: String,
        decision: String,
        target: String,
        snapshot: String? = null,
        files: Long? = null,
        bytes: Long? = null,
        error: String? = null,
    ) {
        runCatching {
            vault.audit()?.append(
                AuditRecord(
                    by = "chiro",
                    request = Ulid.next(clock.instant()),
                    tool = tool,
                    decision = decision,
                    target = target,
                    snapshot = snapshot,
                    files = files?.toInt(),
                    bytes = bytes,
                    error = error,
                ),
            )
        }.onFailure { warn("Backups: the audit log was not written: ${it.message}") }
    }

    override fun close() {
        executor.shutdownNow()
        runCatching { executor.awaitTermination(15, TimeUnit.SECONDS) }
    }

    companion object {
        /** A run's phases, for the page. */
        const val CHECKING = "checking"
        const val MAKING = "making"
        const val BACKING_UP = "backing up"

        /** After a failed run, the next try comes this much later, unless the schedule comes first. */
        val RETRY: Duration = Duration.ofHours(1)

        /** How often `forget` also prunes: it rewrites packs, slow on a remote repository. */
        val PRUNE_EVERY: Duration = Duration.ofDays(7)

        /** A check restic could not make is tried again this much later. */
        val RETRY_CHECK: Duration = Duration.ofDays(1)

        /** Room a test restore keeps free beyond the snapshot's size. */
        private const val SPARE = 256L * 1024 * 1024

        /** Test restores take turns across targets. */
        private val RESTORES =
            java.util.concurrent.locks
                .ReentrantLock()
    }
}
