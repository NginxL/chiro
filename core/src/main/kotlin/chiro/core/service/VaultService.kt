package chiro.core.service

import chiro.core.chat.ChatClient
import chiro.core.classify.ClassifierClient
import chiro.core.init.NotAVault
import chiro.core.init.VaultInitializer
import chiro.core.intake.ExampleStore
import chiro.core.journal.AuditLog
import chiro.core.journal.ChangeDetector
import chiro.core.journal.Journal
import chiro.core.journal.JournalEvent
import chiro.core.journal.VaultState
import chiro.core.plan.ExpiredPlan
import chiro.core.plan.Op
import chiro.core.plan.Plan
import chiro.core.plan.PlanEngine
import chiro.core.plan.PlanRejected
import chiro.core.plan.PlanStore
import chiro.core.plan.UndoLog
import chiro.core.plan.UndoRecord
import chiro.core.policy.Policies
import chiro.core.policy.TierResolver
import chiro.core.search.Embedder
import chiro.core.search.EmbeddingException
import chiro.core.search.SearchIndex
import chiro.core.text.TextExtractor
import chiro.core.text.Thumbnails
import chiro.core.vault.CacheDir
import chiro.core.vault.Document
import chiro.core.vault.FingerprintCache
import chiro.core.vault.Location
import chiro.core.vault.NotesCache
import chiro.core.vault.TrashedFolderNote
import chiro.core.vault.VaultScanner
import chiro.core.vault.VaultSnapshot
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.ReentrantLock
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText

/**
 * One vault on the server: keeps chiro's knowledge of it in step with the folder. [sync] reads
 * the vault, journals what changed since the last known state (also across restarts), saves the
 * new state and refreshes the search index, then repairs what fell out of step ([IdentityRepair]). Changes chiro
 * makes itself go through plans ([propose], [apply], [undo]); they
 * are journalled once, under the plan, never again as outside changes. Everything it keeps besides
 * the logs lives in `.chiro/` and is rebuilt when missing.
 */
class VaultService(
    val vault: Path,
    private val clock: Clock = Clock.systemUTC(),
    /** Vectors for semantic search; by default the Ollama in `CHIRO_OLLAMA_URL`, if set. */
    private val embedder: Embedder? = Embedder.fromEnvironment(),
    /**
     * Whether this service embeds what the index lacks, on a thread of its own: the server. A
     * change never waits for embedding; until the vectors are complete, search is full text. Without
     * it (a `chiro` command), changes leave the index full text until the server or `chiro reindex`
     * embeds.
     */
    embedInBackground: Boolean = false,
    /** Whether a sync makes the identity repairs itself ([IdentityRepair]). */
    private val repair: Boolean = true,
    /**
     * Whether the search index is rebuilt on a thread of its own after a change: the server. A
     * change then never waits for the index, which on a large vault on a slow disk takes seconds,
     * and holds no lock while it is rebuilt; search answers from the last index meanwhile. Without
     * it (a `chiro` command, tests), the index is current when a change returns.
     */
    indexInBackground: Boolean = false,
    /**
     * Where "today" is: the trash's days, holds and the dates chiro writes. The system's zone,
     * which `TZ` sets in the container.
     */
    val zone: ZoneId = ZoneId.systemDefault(),
) {
    private val logger = System.getLogger("chiro.vault")
    private val cacheDir = vault.resolve(".chiro")
    private val fingerprints = FingerprintCache(cacheDir.resolve("fingerprints.json"))
    private val stateFile = cacheDir.resolve("state.json")
    private val fullScanFile = cacheDir.resolve("full-scan")
    private val plans = PlanStore(cacheDir.resolve("plans"))
    val index = SearchIndex(vault, embedder)

    /** The notes files earlier scans read: a scan reads only those that changed. */
    private val notes = NotesCache()

    /** How many changes a [VaultWatcher] has noticed in the folder so far ([noticed]). */
    private val noticed = AtomicLong()

    /** [noticed] when the scan of the current snapshot began: it shows every change noticed before. */
    @Volatile
    private var scannedAt = -1L

    /** [noticed] when the last scan began; it becomes [scannedAt] once that scan is the snapshot. */
    private var scanMark = -1L

    /** Whether a [VaultWatcher] reports every change in the folder ([watching]). */
    @Volatile
    private var watched = false

    private val embedding: ScheduledExecutorService? =
        if (embedInBackground && embedder != null) {
            Executors.newSingleThreadScheduledExecutor { Thread(it, "chiro-embed").apply { isDaemon = true } }
        } else {
            null
        }
    private val embeddingQueued = AtomicBoolean(false)

    private val indexer: ExecutorService? =
        if (indexInBackground) {
            Executors.newSingleThreadExecutor { Thread(it, "chiro-index").apply { isDaemon = true } }
        } else {
            null
        }

    /** The newest snapshot the index should show; the indexer takes it, so requests fold into one rebuild. */
    private val indexWanted = AtomicReference<VaultSnapshot?>(null)

    /**
     * The filed documents as the suggester learns from them, kept between uploads and brought up to
     * date after each sync. With [indexInBackground] the indexer's thread does that after
     * the index, whose text cache it reads; an upload then only reads its own files.
     */
    val examples = ExampleStore(vault, cacheDir.resolve("text"), indexer)

    @Volatile
    private var embedProgress: Pair<Int, Int>? = null

    @Volatile
    private var embedFailure: String? = null

    /**
     * Where semantic search stands: `ready`, `building 312/2270` (chunks), `queued`, `waiting: …`
     * after a failure (it retries), `getting embeddinggemma from Ollama: 43%` while Ollama gets the
     * model, or `not built` in a `chiro` command; null without an embedder.
     */
    val semanticSearch: String?
        get() =
            when {
                embedder == null -> null
                embedder.status != null -> embedder.status
                index.hasVectors -> "ready"
                embedding == null -> "not built (chiro reindex builds it)"
                embedProgress != null -> embedProgress!!.let { (done, total) -> "building $done/$total" }
                embedFailure != null -> "waiting: $embedFailure"
                else -> "queued"
            }

    @Volatile
    var snapshot: VaultSnapshot? = null
        private set

    @Volatile
    var lastSync: Instant? = null
        private set

    /**
     * When the last full scan finished, kept in `.chiro/full-scan` so a restart does not put the
     * next one (and the trash purge that comes with it) off by another day; null when none has.
     */
    val lastFullScan: Instant?
        get() = runCatching { Instant.parse(fullScanFile.readText().trim()) }.getOrNull()

    /**
     * Reads the vault, records what changed and makes chiro's own repairs. [full] re-hashes every
     * file instead of trusting the fingerprint cache: slower, but it catches bit rot.
     */
    @Synchronized
    fun sync(full: Boolean = false): List<JournalEvent> = locked { syncLocked(full) }

    private fun syncLocked(full: Boolean): List<JournalEvent> {
        val started = System.nanoTime()
        expireLocked()
        val scanned = scan(full)
        val scannedIn = millisSince(started)
        val state = VaultState.of(scanned)
        val previous = VaultState.load(stateFile)
        val events = previous?.let { ChangeDetector.diff(it, state) } ?: emptyList()
        val written = journal(scanned)?.append(events) ?: events
        // Nothing changed: the file on disk says the same; a slow disk need not take it again.
        if (state != previous) state.save(stateFile)
        snapshot = scanned
        scannedAt = scanMark
        searchModel(scanned)
        lastSync = clock.instant()
        if (full && scanned.rot.isNotEmpty()) {
            logger.log(
                System.Logger.Level.WARNING,
                "${scanned.rot.size} file(s) have other bytes under the same size and modification time, " +
                    "damage more likely than an edit; their sha256 stays (chiro doctor lists them). Restore " +
                    "them from a backup, or touch them to accept the bytes: ${scanned.rot.sorted().take(5)}",
            )
        }
        val repaired = if (repair) repairLocked(previous) else emptyList()
        if (repaired.isEmpty() && (events.isNotEmpty() || !index.exists)) refreshIndex(scanned) else scheduleEmbedding()
        // After the index on the same thread: the texts of newly filed PDFs are in its cache by then.
        examples.refreshLater(snapshot!!)
        if (full) {
            // Text read from PDFs that are gone, or by an older version of the check.
            val pruned = TextExtractor.prune(cacheDir.resolve("text"), scanned.hashes.values.toSet())
            if (pruned > 0) logger.log(System.Logger.Level.INFO, "removed $pruned cached text(s) no document needs")
            // Pictures of files that are gone or changed.
            val thumbs = Thumbnails.prune(cacheDir.resolve("thumbs"), scanned.hashes.values.toSet())
            if (thumbs > 0) logger.log(System.Logger.Level.INFO, "removed $thumbs cached picture(s) no document needs")
            // What the cloud classifier's calls sent and got back, kept for `keep_sent` days, and each
            // chat's by its own entry (the default for a chat that is revoked).
            val days = ClassifierClient.of(scanned)?.keepSent ?: AuditLog.KEEP_SENT_DAYS
            val chats = ChatClient.of(scanned).associate { it.id to it.keepSent }
            val sent =
                AuditLog.pruneSent(cacheDir.resolve(AuditLog.SENT), days, clock.instant()) +
                    AuditLog.pruneSentOfChats(cacheDir.resolve(AuditLog.SENT), clock.instant()) {
                        chats[it] ?: AuditLog.KEEP_SENT_DAYS
                    }
            if (sent > 0) {
                logger.log(
                    System.Logger.Level.INFO,
                    "removed $sent text(s) a model was sent or sent back, past their keep_sent days",
                )
            }
            runCatching { fullScanFile.writeText(clock.instant().toString()) }
        }
        val took = millisSince(started)
        logger.log(
            if (took >= SLOW_MILLIS) System.Logger.Level.INFO else System.Logger.Level.DEBUG,
            "${if (full) "full" else "quick"} sync in $took ms (scan $scannedIn ms), ${written.size + repaired.size} event(s)",
        )
        return written + repaired
    }

    /**
     * Whether the snapshot shows the folder as it is: a [VaultWatcher] watches it and has noticed
     * nothing since the last scan began. A change then skips the sync before it.
     */
    private fun current(): Boolean = watched && snapshot != null && noticed.get() == scannedAt

    /** The snapshot, synced first unless the watcher vouches for it: outside changes are journalled before ours. */
    private fun currentLocked(): VaultSnapshot {
        if (!current()) syncLocked(false)
        return snapshot!!
    }

    /**
     * A [VaultWatcher] reports every change it sees from now on ([on]), or stopped watching. Only
     * a watcher that registered the whole vault may vouch for it.
     */
    fun watching(on: Boolean) {
        watched = on
    }

    /** The watcher saw a file or folder change: the next change syncs before it. */
    fun noticed() {
        noticed.incrementAndGet()
    }

    /**
     * Proposes and applies chiro's repairs as one plan by `chiro`, journalled and in the undo log.
     * A repair the engine refuses is left out (and logged), so the others still go ahead.
     */
    private fun repairLocked(previous: VaultState?): List<JournalEvent> {
        val current = snapshot!!
        val ops = IdentityRepair(vault, current) { lastKnownPath(it, previous, current) }.ops()
        if (ops.isEmpty()) return emptyList()
        val engine = engine(current)
        val plan =
            try {
                engine.propose(ops, by = CHIRO)
            } catch (_: PlanRejected) {
                val possible =
                    ops.filter { op ->
                        runCatching { engine.propose(listOf(op), by = CHIRO) }
                            .onFailure { logger.log(System.Logger.Level.WARNING, "no repair: ${it.message}") }
                            .isSuccess
                    }
                if (possible.isEmpty()) return emptyList()
                engine.propose(possible, by = CHIRO)
            }
        val applied =
            try {
                engine.apply(plan)
            } catch (e: Exception) {
                logger.log(System.Logger.Level.WARNING, "repairs not applied", e)
                rebaseline()
                return emptyList()
            }
        val written = journal(current)?.append(applied.events) ?: applied.events
        undoLog(current)?.append(applied.undo)
        rebaseline()
        logger.log(System.Logger.Level.INFO, "repaired: ${plan.effects.joinToString("; ") { it.summary }}")
        return written
    }

    /**
     * Writes `filed` into the notes files of documents the journal shows filed, but that
     * have none: filed before chiro wrote the key, or moved into their ID folder outside chiro
     * ([FiledBackfill]). One plan by `chiro`, journalled and in the undo log, like the repairs; the
     * server runs it once at its start. Nothing to write gives no plan, so a second run does nothing.
     */
    @Synchronized
    fun backfillFiled(): List<JournalEvent> =
        locked {
            val current = currentLocked()
            val journal = journal(current) ?: return@locked emptyList()
            val ops = FiledBackfill(current, journal.read(), zone).ops()
            if (ops.isEmpty()) return@locked emptyList()
            val engine = engine(current)
            val applied =
                try {
                    engine.apply(engine.propose(ops, by = CHIRO))
                } catch (e: Exception) {
                    logger.log(System.Logger.Level.WARNING, "filed: not written from the journal", e)
                    rebaseline()
                    return@locked emptyList()
                }
            val written = journal.append(applied.events)
            undoLog(current)?.append(applied.undo)
            rebaseline()
            logger.log(System.Logger.Level.INFO, "filed: written from the journal into ${ops.size} notes file(s)")
            written
        }

    /** Where document [id] was last seen: in the state before this sync, else in the journal. */
    private fun lastKnownPath(
        id: String,
        previous: VaultState?,
        current: VaultSnapshot,
    ): String? =
        previous?.documents?.singleOrNull { it.id == id }?.path
            ?: IdentityRepair.lastPathsFromJournal(current)(id)

    /** Deletes the plans nobody approved within [PlanEngine.MAX_AGE]. */
    private fun expireLocked() {
        val now = clock.instant()
        val expired = plans.pending().filter { PlanEngine.expired(it, now) }
        for (plan in expired) {
            plans.delete(plan.id)
            logger.log(System.Logger.Level.INFO, "plan ${plan.id} by ${plan.by} expired, never applied")
        }
        decided(expired)
    }

    /** Queues one background embedding when the index lacks vectors; requests meanwhile fold into it. */
    private fun scheduleEmbedding(delayMinutes: Long = 0) {
        val pool = embedding ?: return
        if (index.hasVectors) return
        if (embeddingQueued.compareAndSet(false, true)) pool.schedule(::embedPending, delayMinutes, TimeUnit.MINUTES)
    }

    /**
     * Embeds outside the lock, since it takes minutes, then rebuilds under it from the now complete
     * cache, which takes seconds. Changes that came in meanwhile queue the next round.
     */
    private fun embedPending() {
        embeddingQueued.set(false)
        val current = snapshot ?: return
        try {
            index.embedMissing(current) { done, total -> embedProgress = done to total }
            embedFailure = null
        } catch (e: EmbeddingException) {
            embedFailure = e.message
            embedProgress = null
            scheduleEmbedding(delayMinutes = RETRY_MINUTES)
            return
        }
        embedProgress = null
        val now = snapshot ?: return
        if (indexer != null) {
            refreshIndex(now)
        } else {
            locked { snapshot?.let { index.rebuild(it, embedMissing = false) } }
            scheduleEmbedding()
        }
    }

    /**
     * Rebuilds the index from [current]: at once, or with [indexInBackground] on its own thread and
     * outside the vault lock, so neither a change nor a reader waits for it. The first index of a
     * vault is built at once, so search has one from the start.
     */
    private fun refreshIndex(current: VaultSnapshot) {
        val pool = indexer
        if (pool == null || !index.exists) {
            index.rebuild(current, embedMissing = false)
            scheduleEmbedding()
            return
        }
        if (indexWanted.getAndSet(current) == null) {
            try {
                pool.execute(::indexPending)
            } catch (_: RejectedExecutionException) {
                indexWanted.set(null)
            }
        }
    }

    private fun indexPending() {
        val current = indexWanted.getAndSet(null) ?: return
        try {
            index.rebuild(current, embedMissing = false)
        } catch (e: Exception) {
            logger.log(System.Logger.Level.WARNING, "search index not rebuilt; the next change tries again", e)
        }
        scheduleEmbedding()
    }

    /**
     * Checks [ops] and stores the plan for review; changes nothing in the vault. [risks] adds what
     * the caller found for the reviewer to the risks the engine works out. The same change by the
     * same [by] while such a plan still waits gives that plan back instead of a second one
     * ([Plan.sameChange]).
     */
    @Synchronized
    fun propose(
        ops: List<Op>,
        by: String,
        risks: List<String> = emptyList(),
    ): Plan = proposal(ops, by, risks).plan

    /** What [proposal] gave back: a new plan, or the same change that already waited ([reused]). */
    data class Proposal(
        val plan: Plan,
        val reused: Boolean,
    )

    /** [propose], saying whether the plan already waited: a client's plan is announced only once. */
    @Synchronized
    fun proposal(
        ops: List<Op>,
        by: String,
        risks: List<String> = emptyList(),
    ): Proposal =
        locked {
            val current = snapshot ?: run { syncLocked(false) }.let { snapshot!! }
            store(
                engine(current)
                    .propose(ops, by)
                    .let { if (risks.isEmpty()) it else it.copy(risks = it.risks + risks) },
            )
        }

    /** Saves [plan] for review, unless the same change already waits: then that one. */
    private fun store(plan: Plan): Proposal {
        pendingPlans().firstOrNull { it.sameChange(plan) }?.let { return Proposal(it, reused = true) }
        plans.save(plan)
        return Proposal(plan, reused = false)
    }

    /**
     * Plans waiting for review, without those older than [PlanEngine.MAX_AGE]; the next sync deletes
     * them. A reader never waits for the vault lock: a change on a busy server can hold it for
     * seconds, and the app's lists and counts must answer meanwhile.
     */
    fun pendingPlans(): List<Plan> {
        val now = clock.instant()
        return plans.pending().filterNot { PlanEngine.expired(it, now) }
    }

    /**
     * Who made plan [planId] and where it stands: `pending`, or `applied` (from the undo log);
     * null when chiro has no trace of it: rejected, expired, or never made.
     */
    fun planStatus(planId: String): Pair<String, String>? {
        plan(planId)?.let { return it.by to "pending" }
        val snapshot = snapshot ?: return null
        return undoLog(snapshot)?.find(planId)?.let { it.by to "applied" }
    }

    /** Pending plan [planId]; null when there is none, or it has expired. */
    fun plan(planId: String): Plan? = plans.load(planId)?.takeUnless { PlanEngine.expired(it, clock.instant()) }

    @Synchronized
    fun reject(planId: String) {
        val plan = locked { plans.load(planId).also { plans.delete(planId) } }
        plan?.let { decided(listOf(it)) }
    }

    /** Who hears of a plan once it is decided: applied, rejected, dropped as moot or expired. */
    private val deciders = java.util.concurrent.CopyOnWriteArrayList<(Plan) -> Unit>()

    /**
     * Calls [listener] with each plan once it is applied, rejected, dropped as moot or
     * expired; a mirror runs then, so a device sees the answer at once. Closing the
     * handle stops it. A listener's failure is logged and changes nothing.
     */
    fun onPlanDecided(listener: (Plan) -> Unit): AutoCloseable {
        deciders += listener
        return AutoCloseable { deciders -= listener }
    }

    private fun decided(plans: List<Plan>) {
        for (plan in plans) {
            for (listener in deciders) {
                runCatching { listener(plan) }
                    .onFailure { logger.log(System.Logger.Level.WARNING, "plan ${plan.id}: a listener failed", it) }
            }
        }
    }

    /** Whether Apply would refuse [plan] because a file it was made against changed since; read from disk now. */
    fun stale(plan: Plan): Boolean {
        val current = snapshot ?: return false
        return engine(current).stale(plan)
    }

    /**
     * Applies an approved plan. Outside changes made since the last sync are journalled first, so
     * the plan's own events are the only ones it adds; then the new state becomes the baseline.
     */
    @Synchronized
    fun apply(planId: String): List<JournalEvent> = applyPlan(planId).events

    /** What [applyPlan] did: the plan's journal events, and the waiting plans it made moot. */
    data class ApplyResult(
        val events: List<JournalEvent>,
        val dropped: List<Plan>,
        /** The plan applied. */
        val plan: Plan? = null,
    )

    /** [apply], also naming the other waiting plans it made moot and dropped. */
    @Synchronized
    fun applyPlan(planId: String): ApplyResult {
        val result = locked { applyLocked(planId) }
        decided(listOfNotNull(result.plan) + result.dropped)
        return result
    }

    private fun applyLocked(planId: String): ApplyResult {
        val phases = Phases()
        val plan = plans.load(planId) ?: throw IllegalArgumentException("no pending plan $planId")
        if (PlanEngine.expired(plan, clock.instant())) {
            plans.delete(planId)
            throw ExpiredPlan(planId)
        }
        // Outside changes are journalled first, unless the watcher vouches there are none.
        val vouched = current()
        val current = currentLocked()
        phases.mark(if (vouched) "sync skipped" else "sync")
        val applied =
            try {
                engine(current).apply(plan)
            } catch (e: Exception) {
                rebaseline()
                throw e
            }
        phases.mark("plan")
        val written = journal(current)?.append(applied.events) ?: applied.events
        undoLog(current)?.append(applied.undo)
        plans.delete(planId)
        phases.mark("logs")
        rebaseline(phases)
        val dropped = dropMootLocked(plan)
        phases.mark("moot")
        // One line per applied plan: where a change's time goes, on the server too.
        logger.log(
            System.Logger.Level.INFO,
            "applied plan $planId by ${plan.by} (${plan.ops.size} operation(s)) in ${phases.total} ms: $phases",
        )
        return ApplyResult(written, dropped, plan)
    }

    /**
     * Drops the waiting plans that applying [applied] made moot: stale, so Apply would
     * refuse them, and with every operation already done. Like a rejection, that is not journalled;
     * the log names each one.
     */
    private fun dropMootLocked(applied: Plan): List<Plan> {
        val current = snapshot ?: return emptyList()
        val engine = engine(current)
        val moot =
            pendingPlans().filter { other ->
                other.id != applied.id &&
                    runCatching { engine.done(other) && engine.stale(other) }
                        .onFailure { logger.log(System.Logger.Level.WARNING, "plan ${other.id} not checked", it) }
                        .getOrDefault(false)
            }
        for (other in moot) {
            plans.delete(other.id)
            logger.log(
                System.Logger.Level.INFO,
                "plan ${other.id} by ${other.by} dropped: plan ${applied.id} did all it would do",
            )
        }
        return moot
    }

    /** A new plan that reverses an applied one, for review like any other. */
    @Synchronized
    fun undo(
        planId: String,
        by: String = "user",
    ): Plan =
        locked {
            val current = snapshot ?: run { syncLocked(false) }.let { snapshot!! }
            val record = undoLog(current)?.find(planId) ?: throw IllegalArgumentException("no applied plan $planId")
            // chiro's repairs leave nothing to undo: the next sync would only make them again.
            if (record.inverse.isEmpty()) throw IllegalArgumentException("plan $planId has nothing to undo")
            store(engine(current).propose(record.inverse, by)).plan
        }

    /**
     * Runs [block] while no plan applies and no sync writes: a backup's second pass reads the
     * vault so. Readers do not wait.
     */
    fun <T> exclusive(block: () -> T): T = locked(block)

    /**
     * Serialises vault writers across processes (the server's watcher and a `chiro` command in the
     * same container) with a lock on `.chiro/lock`; re-entrant within a thread. Refused with
     * [NotAVault] on a folder that holds files but no vault: every write of this service starts
     * here, so nothing is written there, not even `.chiro/`.
     */
    private fun <T> locked(block: () -> T): T {
        // In-process first: a second file lock in the same JVM throws instead of waiting.
        val local = LOCKS.computeIfAbsent(vault.toAbsolutePath().normalize()) { ReentrantLock() }
        local.lock()
        try {
            if (local.holdCount > 1) return block()
            NotAVault.of(vault)?.let { throw it }
            CacheDir.ensure(cacheDir)
            val lockFile = cacheDir.resolve("lock")
            FileChannel.open(lockFile, StandardOpenOption.CREATE, StandardOpenOption.WRITE).use { channel ->
                channel.lock().use { return block() }
            }
        } finally {
            local.unlock()
        }
    }

    companion object {
        private val LOCKS = ConcurrentHashMap<Path, ReentrantLock>()

        /** How long the server waits before it tries embedding again after the embedder failed. */
        private const val RETRY_MINUTES = 10L

        /** Who chiro's own scheduled jobs and repairs are, in plans and logs. */
        private const val CHIRO = "chiro"

        /** A sync or apply that takes this long is logged at INFO, with where the time went. */
        private const val SLOW_MILLIS = 1000L

        private fun millisSince(start: Long) = (System.nanoTime() - start) / 1_000_000
    }

    /** A document in the trash, and when the daily purge deletes it. */
    data class TrashEntry(
        val document: Document,
        /** The first day it may be purged; null when the entry lacks `trashed_at` or `trashed_from`. */
        val purgeOn: LocalDate?,
        /** Held: no purge deletes it, however old. */
        val held: Boolean,
    ) {
        fun due(today: LocalDate) = purgeOn != null && !held && !today.isBefore(purgeOn)
    }

    /** Everything in the trash, with its purge day: the nearest `trash_retention_days` on its original path. */
    @Synchronized
    fun trash(today: LocalDate = today()): List<TrashEntry> =
        locked {
            val current = snapshot ?: run { syncLocked(false) }.let { snapshot!! }
            trashEntries(current, today)
        }

    private fun trashEntries(
        current: VaultSnapshot,
        today: LocalDate,
    ): List<TrashEntry> {
        val policies = Policies.of(current)
        // A folder that is gone still counts by the note it left in the trash.
        val notes = current.folderNotesWithTrashed()
        val resolver = policies?.let { TierResolver(it, notes, today) }
        return current.documents
            .filter { it.location.zone == Location.Zone.TRASH }
            .sortedBy { it.path }
            .map { document ->
                val at = document.meta.trashedAt
                val from = document.meta.trashedFrom
                val home = from?.let { Location.of(it) }
                val days =
                    home?.chain?.reversed()?.firstNotNullOfOrNull { notes[it]?.trashRetentionDays }
                        ?: policies?.trashRetentionDays
                val purgeOn =
                    if (at != null && days != null && home != null) {
                        LocalDate.ofInstant(at, zone).plusDays(days.toLong())
                    } else {
                        null
                    }
                val held = home != null && resolver?.resolve(document.copy(location = home))?.held == true
                TrashEntry(document, purgeOn, held)
            }
    }

    /**
     * A folder note in the trash: the first day the purge may take it, null without a
     * `trashed_at`; whether it is held; and how many documents trashed from its folder are still in
     * the trash, which keep it there.
     */
    data class TrashedFolderEntry(
        val note: TrashedFolderNote,
        val purgeOn: LocalDate?,
        val held: Boolean,
        val documents: Int,
    ) {
        fun due(today: LocalDate) = documents == 0 && purgeOn != null && !held && !today.isBefore(purgeOn)
    }

    /** The folder notes in the trash, with their purge day. */
    @Synchronized
    fun trashedFolders(today: LocalDate = today()): List<TrashedFolderEntry> =
        locked {
            val current = snapshot ?: run { syncLocked(false) }.let { snapshot!! }
            trashedFolderEntries(current, today)
        }

    private fun trashedFolderEntries(
        current: VaultSnapshot,
        today: LocalDate,
    ): List<TrashedFolderEntry> {
        val policies = Policies.of(current)
        val notes = current.folderNotesWithTrashed()
        val trashed = current.documents.filter { it.location.zone == Location.Zone.TRASH }
        return current.trashedFolderNotes.sortedBy { it.path }.map { entry ->
            // Its own settings count for it, as for a document trashed from that folder.
            val chain = Location.of(entry.folder).chain
            val own = chain.associateWith { notes[it] } + (entry.folder to entry.note)
            val days =
                chain.reversed().firstNotNullOfOrNull { own[it]?.trashRetentionDays } ?: policies?.trashRetentionDays
            val purgeOn =
                entry.trashedAt?.let { at ->
                    days?.let { LocalDate.ofInstant(at, zone).plusDays(it.toLong()) }
                }
            val held = chain.any { own[it]?.hold?.activeOn(today) == true }
            TrashedFolderEntry(
                entry,
                purgeOn,
                held,
                trashed.count { d ->
                    d.meta.trashedFrom
                        ?.trim('/')
                        ?.let { it == entry.folder || it.startsWith("${entry.folder}/") } ==
                        true
                },
            )
        }
    }

    /**
     * Deletes trashed documents for good, the only way chiro removes a file: those
     * whose retention has run out, or with [everything], every one that is not held ("Empty
     * trash"). Retention is the nearest `trash_retention_days` on the original path, else
     * `trash.retention_days`; a held document stays. Each purge is journalled, by [by]: `chiro`
     * for the daily job, `user` when you empty the trash.
     */
    @Synchronized
    fun purgeTrash(
        today: LocalDate = today(),
        by: String = "chiro",
        everything: Boolean = false,
        /** Only these documents (by id), due or not; held ones still stay. */
        only: Set<String>? = null,
    ): List<JournalEvent> =
        locked {
            val current = currentLocked()
            if (Policies.of(current) == null) return@locked emptyList()
            val purged = mutableListOf<JournalEvent>()
            for (entry in trashEntries(current, today)) {
                if (only != null && entry.document.meta.id !in only) continue
                if (entry.held || !(everything || only != null || entry.due(today))) continue
                val document = entry.document
                // The document's own files, then its entry folder once that is empty: never more.
                listOfNotNull(document.path, document.notesPath).forEach { Files.deleteIfExists(vault.resolve(it)) }
                val folder = vault.resolve(document.location.folder)
                if (document.location.folder != ".trash" && Files.isDirectory(folder)) {
                    Files.list(folder).use { if (it.findAny().isEmpty) Files.delete(folder) }
                }
                purged +=
                    JournalEvent(
                        type = JournalEvent.DOCUMENT_PURGED,
                        by = by,
                        doc = document.meta.id,
                        path = document.path,
                    )
            }
            // Folder notes last: once nothing trashed from their folder is left, when due or emptied.
            val left =
                trashEntries(current, today)
                    .filter { e -> purged.none { it.doc == e.document.meta.id && it.path == e.document.path } }
                    .mapNotNull {
                        it.document.meta.trashedFrom
                            ?.trim('/')
                    }.toSet()
            for (entry in trashedFolderEntries(current, today)) {
                val folder = entry.note.folder
                if (only != null || entry.held || left.any { it == folder || it.startsWith("$folder/") }) continue
                if (!everything && (entry.purgeOn == null || today.isBefore(entry.purgeOn))) continue
                val file = vault.resolve(entry.note.path)
                Files.deleteIfExists(file)
                Files.list(file.parent).use { if (it.findAny().isEmpty) Files.delete(file.parent) }
                purged +=
                    JournalEvent(
                        type = JournalEvent.FOLDER_PURGED,
                        by = by,
                        path = entry.note.path,
                        from = entry.note.folder,
                    )
            }
            val written = journal(current)?.append(purged) ?: purged
            if (purged.isNotEmpty()) rebaseline()
            written
        }

    private fun today(): LocalDate = LocalDate.now(clock.withZone(zone))

    /**
     * Changes a file in `00-09 System/01 …` beside `policies.yaml`, such as `clients.yaml`, under
     * the vault lock: [edit] gets the file's text (null when it does not exist yet) and the current
     * snapshot, and returns the new text and the events to journal. Outside changes are journalled
     * first; the file is replaced in one step, then the events are journalled, and the known state
     * takes the new file, so the next sync does not journal the change again as an outside one.
     * Only the vault owner's tools call this.
     */
    @Synchronized
    fun changeSystemFile(
        name: String,
        edit: (text: String?, snapshot: VaultSnapshot) -> Pair<String, List<JournalEvent>>,
    ): List<JournalEvent> =
        locked {
            val current = currentLocked()
            val folder = chiroFolder(current) ?: throw IllegalStateException("the vault has no policies.yaml")
            val file = folder.resolve(name)
            val (text, events) = edit(file.takeIf { it.exists() }?.readText(), current)
            val temp = file.resolveSibling("$name.tmp")
            temp.writeText(text)
            Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            val path = vault.relativize(file).joinToString("/")
            if (VaultState.isWatched(path)) {
                VaultState.load(stateFile)?.withSystemFile(path, VaultScanner.sha256(file))?.save(stateFile)
            }
            // The snapshot does not show the new file: the next change reads the vault first.
            scannedAt = -1L
            journal(current)?.append(events) ?: events
        }

    /**
     * Changes the folder note of [folder], the vault owner's settings for everything
     * below it, under the vault lock: [edit] gets the note's text (null when the folder has none
     * yet) and the current snapshot, and returns the new text and the events to journal. Outside
     * changes are journalled first; then the note is replaced in one step, the events are
     * journalled, and the new state becomes the baseline, so the next sync does not journal it
     * again. Only the owner's tools call this (the web app's folder settings).
     */
    @Synchronized
    fun changeFolderNote(
        folder: String,
        edit: (text: String?, snapshot: VaultSnapshot) -> Pair<String, List<JournalEvent>>,
    ): List<JournalEvent> =
        locked {
            val current = currentLocked()
            val dir = vault.resolve(folder).normalize()
            require(dir.startsWith(vault.normalize()) && Files.isDirectory(dir)) { "no folder $folder" }
            require(Location.of(folder).zone == Location.Zone.VAULT) { "$folder is not a folder of the filed area" }
            val name = folder.substringAfterLast('/')
            val file = dir.resolve("$name.md")
            require(file.exists() || current.folderNotes[folder] == null) {
                "the folder's note is not named after the folder; chiro doctor shows it, rename it first"
            }
            val (text, events) = edit(file.takeIf { it.exists() }?.readText(), current)
            val temp = dir.resolve(".$name.md.tmp")
            temp.writeText(text)
            Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            val written = journal(current)?.append(events) ?: events
            rebaseline()
            written
        }

    /**
     * Makes a new vault in the folder this service watches, under the vault lock, and reads it:
     * [make] writes it. Refused unless the folder is empty ([VaultFolder.BLANK]), so a
     * vault, or a folder of someone's files, is never written into.
     */
    @Synchronized
    fun create(make: (Path) -> Unit): List<JournalEvent> =
        locked {
            require(
                VaultInitializer.isBlank(vault),
            ) { "the vault folder is not empty: it holds a vault or other files" }
            make(vault)
            syncLocked(full = false)
        }

    fun journal(): Journal? = snapshot?.let { journal(it) }

    /** Every applied plan in the undo log, oldest first: what the web app lists to undo. */
    fun appliedPlans(): List<UndoRecord> = snapshot?.let { undoLog(it) }?.all().orEmpty()

    /** The audit log in `00-09 System/01 …/audit/`; null for a vault without policies.yaml. */
    fun audit(): AuditLog? =
        snapshot?.let { s ->
            chiroFolder(s)?.let { AuditLog(it.resolve("audit"), clock, sent = cacheDir.resolve(AuditLog.SENT)) }
        }

    val filedDocuments: Int get() = snapshot?.documents?.count { it.location.zone == Location.Zone.VAULT } ?: 0
    val inboxDocuments: Int get() = snapshot?.documents?.count { it.location.zone == Location.Zone.INBOX } ?: 0

    /** How many times this service has read the whole vault: what a change costs, for tests. */
    @Volatile
    internal var scans = 0
        private set

    /** Reads the vault; changes the watcher notices from now on make the snapshot stale again. */
    private fun scan(full: Boolean = false): VaultSnapshot {
        scanMark = noticed.get()
        scans++
        val scanned =
            VaultScanner(
                vault,
                verifyHashes = true,
                cache = fingerprints,
                trustCache = !full,
                notes = notes,
            ).scan()
        // [locked] looked before the scan. Files that came into an empty folder since are in the
        // scan, and nothing of it may be written there: no fingerprints, no state, no index. Asked
        // again after it, a file that comes later was not scanned, as if it came after this sync.
        NotAVault.of(vault)?.let { throw it }
        fingerprints.save(scanned.hashes.keys)
        return scanned
    }

    /** `search_model`, read on every sync so a change applies without a restart; the server only. */
    private fun searchModel(current: VaultSnapshot) {
        if (embedding == null || embedder == null) return
        val keep = runCatching { Policies.of(current)?.searchModelKeep }.getOrNull() ?: return
        embedder.keepLoaded(keep)
    }

    /** Takes the vault as it is now as the known state, without journalling: chiro made the change. */
    private fun rebaseline(phases: Phases? = null) {
        val scanned = scan()
        phases?.mark("scan")
        VaultState.of(scanned).save(stateFile)
        snapshot = scanned
        scannedAt = scanMark
        searchModel(scanned)
        lastSync = clock.instant()
        phases?.mark("state")
        refreshIndex(scanned)
        phases?.mark("index")
    }

    /** Where a change spent its time, for the log. */
    private class Phases {
        private val start = System.nanoTime()
        private var last = start
        private val parts = mutableListOf<String>()

        fun mark(name: String) {
            val now = System.nanoTime()
            parts += "$name ${(now - last) / 1_000_000} ms"
            last = now
        }

        val total: Long get() = (System.nanoTime() - start) / 1_000_000

        override fun toString() = parts.joinToString(", ")
    }

    private fun engine(snapshot: VaultSnapshot) = PlanEngine(vault, snapshot, Policies.of(snapshot), clock, zone)

    private fun chiroFolder(snapshot: VaultSnapshot): Path? =
        snapshot.systemFiles
            .firstOrNull { it.endsWith("/policies.yaml") }
            ?.let { vault.resolve(it.substringBeforeLast('/')) }

    /** The logs live beside policies.yaml in `00-09 System/01 …`; a vault without one has none yet. */
    private fun journal(snapshot: VaultSnapshot): Journal? =
        chiroFolder(snapshot)?.let { Journal(it.resolve("journal"), clock) }

    private fun undoLog(snapshot: VaultSnapshot): UndoLog? =
        chiroFolder(snapshot)?.let {
            UndoLog(it.resolve("undo"), clock)
        }
}
