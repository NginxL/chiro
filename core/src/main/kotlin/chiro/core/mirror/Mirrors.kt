package chiro.core.mirror

import chiro.core.approval.Notifier
import chiro.core.config.DataDir
import chiro.core.journal.AuditRecord
import chiro.core.policy.Policies
import chiro.core.policy.TierResolver
import chiro.core.service.VaultService
import chiro.core.util.Ulid
import chiro.core.vault.Document
import chiro.core.vault.Location
import chiro.core.vault.VaultSnapshot
import java.nio.file.Files
import java.nio.file.Path
import java.time.Clock
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/** One mirror as the web app shows it. */
data class MirrorView(
    val mirror: Mirror,
    val folder: Path,
    val state: MirrorState,
    /** Documents it should hold now, and their bytes. */
    val documents: Int,
    val bytes: Long,
    /**
     * A device's changes that still wait: for their plan, which the plan store still has,
     * or for your word on the device brake. One you decided leaves this list at once, before the run
     * that acts on it.
     */
    val waiting: Map<String, DeviceChange> = emptyMap(),
)

/**
 * The vault's mirrors, kept in step on a thread of their own: after
 * every sync that saw a change ([wake]), and every [every] in any case, so a file a device changed
 * or deleted is put right. Each active mirror's folder `<root>/<name>/` gets the original files of
 * the filed documents up to its tier limit and in its areas, with their notes files:
 * never `00-09 System`, the inbox, the trash or the server-only tier. It is one way: nothing in a
 * mirror changes the vault.
 */
class Mirrors(
    private val vault: VaultService,
    val root: Path,
    private val notifier: Notifier? = null,
    private val clock: Clock = Clock.systemUTC(),
    private val log: (String) -> Unit = {},
    private val warn: (String) -> Unit = {},
    private val every: Duration = Duration.ofMinutes(15),
    private val debounce: Duration = Duration.ofSeconds(5),
    /** The opt-in cloud classifier for what a mirror's inbox brings, as for an upload. */
    classifier: () -> chiro.core.classify.CloudClassifier? = { null },
    /** How often the mirrors' inboxes are looked at. */
    private val inboxEvery: Duration = Duration.ofMinutes(1),
    /** How long a device's delete holds before it is planned. */
    deleteSettle: Duration = MirrorWriteBack.SETTLE,
) : AutoCloseable {
    val sync = MirrorSync(root, clock)
    val inbox = MirrorInbox(vault, root, clock, classifier)

    /** Write-back: a device's changes, for mirrors that have it on, as plans. */
    val writeBack = MirrorWriteBack(vault, sync, clock, settle = deleteSettle)

    /** One run or inbox look at a time, whoever asks: the schedule, a decided plan, a test. */
    private val running = Any()

    /** The vault's word that a plan was decided, while the mirrors run on their own ([start]). */
    @Volatile
    private var decisions: AutoCloseable? = null

    /** What each mirror's inbox brought since the start, and what it left there at the last look. */
    private val inboxes = ConcurrentHashMap<String, InboxStatus>()
    private val executor: ScheduledExecutorService =
        Executors.newSingleThreadScheduledExecutor { Thread(it, "chiro-mirrors").apply { isDaemon = true } }

    @Volatile
    private var pending: ScheduledFuture<*>? = null

    /** Mirrors whose brake or vanished folder the owner lifted, for their next run. */
    private val allowed = ConcurrentHashMap.newKeySet<String>()

    /** Pauses already pushed, so a waiting mirror is not pushed again every quarter hour. */
    private val pushed = ConcurrentHashMap<String, String>()

    /** Your word on a mirror's device brake, for its next run: true makes the plans, false puts the vault's back. */
    private val deviceAnswers = ConcurrentHashMap<String, Boolean>()

    fun start(): Mirrors {
        // A mirror's plan applied or rejected: the device sees the answer within seconds, not at the quarter hour.
        decisions = vault.onPlanDecided { plan -> if (plan.by.startsWith("mirror:")) wake() }
        executor.scheduleWithFixedDelay(::runAll, every.toMillis(), every.toMillis(), TimeUnit.MILLISECONDS)
        executor.scheduleWithFixedDelay(
            ::lookInboxes,
            inboxEvery.toMillis(),
            inboxEvery.toMillis(),
            TimeUnit.MILLISECONDS,
        )
        wake()
        return this
    }

    /**
     * A sync saw changes, or a mirror's plan was decided: run soon, once for a burst of them. A run
     * still waiting to start will see this change; one already running may have read the folder or
     * the plans before it, so another follows it.
     */
    @Synchronized
    fun wake() {
        val waiting = pending
        if (waiting != null && !waiting.isDone && waiting.getDelay(TimeUnit.MILLISECONDS) > 0) return
        pending = executor.schedule(::runAll, debounce.toMillis(), TimeUnit.MILLISECONDS)
    }

    /**
     * Whether no run waits to start or runs now: for tests that act on a mirror's folder only
     * between runs, as a device seldom has to.
     */
    @Synchronized
    internal fun idle(): Boolean = pending?.isDone != false

    /** The owner lifts [name]'s pause: the next run removes what the brake held, or fills the folder again. */
    fun resume(name: String): Boolean {
        val state = sync.state(name)
        if (state.pause == null) return false
        allowed += name
        wake()
        return true
    }

    /**
     * Your answer to [name]'s device brake: [plans] makes a plan of each change it held,
     * otherwise the vault's version comes back and the device's goes to `Changed/`. False when the
     * brake holds nothing.
     */
    fun answerDevice(
        name: String,
        plans: Boolean,
    ): Boolean {
        if (sync.state(name).devicePause == null) return false
        deviceAnswers[name] = plans
        wake()
        return true
    }

    /** Every mirror in `mirrors.yaml`, with what chiro knows of its folder. */
    fun views(): Pair<List<MirrorView>, List<String>> {
        val snapshot = vault.snapshot ?: return emptyList<MirrorView>() to emptyList()
        val registry = MirrorRegistry.of(snapshot)
        val policies = Policies.of(snapshot)
        return registry.mirrors.map { m ->
            val wanted = if (policies != null) wanted(snapshot, policies, m) else emptyList()
            MirrorView(
                m,
                sync.folder(m.name),
                sync.state(m.name),
                // Documents, not files: a document's notes file goes with it.
                wanted.map { it.doc ?: it.path }.distinct().size,
                wanted.sumOf { runCatching { Files.size(it.source) }.getOrDefault(0L) },
                sync.state(m.name).changes.filter { (_, c) -> c.plan == null || vault.plan(c.plan) != null },
            )
        } to registry.problems
    }

    /** What [name]'s inbox brought and left, for the page. */
    fun inboxStatus(name: String): InboxStatus = inboxes[name] ?: InboxStatus()

    /** One look at every active mirror's inbox; for tests, and the schedule's thread. */
    fun lookInboxes() = synchronized(running) { lookInboxesNow() }

    private fun lookInboxesNow() {
        try {
            val snapshot = vault.snapshot ?: return
            for (m in MirrorRegistry.of(snapshot).mirrors.filter { it.syncs }) {
                if (sync.state(m.name).pause?.reason == "vanished") continue
                // A device's change to a mirror that writes back: a run soon, not in a quarter of an hour.
                if (m.writesBack && runCatching { sync.touched(m.name) }.getOrDefault(false)) wake()
                try {
                    val run = inbox.look(m.name)
                    val before = inboxStatus(m.name)
                    inboxes[m.name] =
                        InboxStatus(
                            taken = before.taken + run.taken.size,
                            known = before.known + run.known.size,
                            last = if (run.taken.isNotEmpty()) clock.instant().toString() else before.last,
                            left = run.left,
                            waiting = run.waiting,
                        )
                    if (run.taken.isNotEmpty() || run.known.isNotEmpty()) {
                        log(
                            "Mirror ${m.name}: ${run.taken.size} file(s) from its inbox into chiro's" +
                                if (run.known.isEmpty()) "" else ", ${run.known.size} chiro had already",
                        )
                    }
                } catch (e: Exception) {
                    warn("Mirror ${m.name}: its inbox: ${e.javaClass.simpleName}: ${e.message}")
                }
            }
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    /** One run over every active mirror; for tests, and the schedule's thread. */
    fun runAll() = synchronized(running) { runAllNow() }

    private fun runAllNow() {
        try {
            val snapshot = vault.snapshot ?: return
            val registry = MirrorRegistry.of(snapshot)
            registry.problems.forEach { warn("Mirrors: $it") }
            val policies = Policies.of(snapshot)
            for (m in registry.mirrors.filter { it.syncs }) {
                if (policies == null) {
                    sync.failed(m.name, "the vault has no policies.yaml")
                    continue
                }
                runOne(snapshot, policies, m)
            }
            // A mirror turned off or retired with changes waiting: their plans go, the files are put right.
            for (m in registry.mirrors.filter { !it.syncs && sync.state(it.name).changes.isNotEmpty() }) {
                writeBack.dropAll(m.name)
                sync.save(m.name, sync.state(m.name).copy(changes = emptyMap(), devicePause = null))
            }
            sync.pruneBases(registry.mirrors.map { it.name })
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        } catch (e: Exception) {
            warn("Mirrors: a run failed: ${e.javaClass.simpleName}: ${e.message}")
        }
    }

    private fun runOne(
        snapshot: VaultSnapshot,
        policies: Policies,
        m: Mirror,
    ) {
        try {
            val allow = allowed.remove(m.name)
            val wanted = wanted(snapshot, policies, m)
            val decision =
                if (m.writesBack) {
                    val answer = deviceAnswers.remove(m.name)
                    writeBack.decide(m, snapshot, policies, wanted, allow = answer == true, putBack = answer == false)
                } else {
                    // Write-back off: what waited is taken back, and the files a device changed are moved aside.
                    if (sync.state(m.name).changes.isNotEmpty()) writeBack.dropAll(m.name)
                    null
                }
            val run = sync.run(m.name, wanted, allow, decision?.run)
            if (decision != null) reportWriteBack(m, decision)
            // The inbox, so a device sees where new files go.
            if (run.pause?.reason != "vanished") Files.createDirectories(sync.folder(m.name).resolve(MirrorSync.INBOX))
            val by = "mirror:${m.name}"
            if (run.copied.isNotEmpty()) {
                audit(by, "released", run.copied.mapNotNull { it.doc }, run.copied.size)
            }
            if (run.removed.isNotEmpty()) audit(by, "withdrawn", emptyList(), run.removed.size)
            if (run.copied.isNotEmpty() || run.removed.isNotEmpty() || run.moved > 0 || run.edited.isNotEmpty()) {
                log(
                    "Mirror ${m.name}: ${run.copied.size} copied, ${run.moved} moved, ${run.removed.size} removed" +
                        if (run.edited.isEmpty()) "" else ", ${run.edited.size} changed on a device set aside",
                )
            }
            val pause = run.pause
            if (pause == null) {
                pushed.remove(m.name)
            } else if (pushed[m.name] != pause.reason + pause.since) {
                pushed[m.name] = pause.reason + pause.since
                val why =
                    if (pause.reason == "vanished") {
                        "Its folder is gone. chiro fills it again only when you say so."
                    } else {
                        "${pause.count} files would go from it at once. chiro waits for your word."
                    }
                warn("Mirror ${m.name} paused: $why")
                notifier?.notice("chiro: mirror ${m.name} paused", "$why See Mirrors in chiro.", urgent = true)
            }
        } catch (e: Exception) {
            warn("Mirror ${m.name}: ${e.javaClass.simpleName}: ${e.message}")
            sync.failed(m.name, "${e.javaClass.simpleName}: ${e.message}")
        }
    }

    /** Logs and pushes what [m]'s write-back did: new plans to review, and a device brake that holds. */
    private fun reportWriteBack(
        m: Mirror,
        decision: MirrorWriteBack.Decision,
    ) {
        if (decision.proposed.isNotEmpty()) {
            log("Mirror ${m.name}: ${decision.proposed.size} change(s) from a device, as plans for your review")
            notifier?.notice(
                "chiro: mirror ${m.name}",
                "${decision.proposed.size} change(s) from a device wait for your review. See Plans in chiro.",
                urgent = false,
            )
        }
        decision.run.refused.forEach { log("Mirror ${m.name}: ${it.path} not taken back: ${it.reason}") }
        for ((kind, n) in decision.declined.groupingBy { it }.eachCount()) {
            val what =
                when (kind) {
                    "delete" -> "delete(s) from a device you rejected; the file is back"
                    "move" -> "move(s) from a device you rejected; the file is back where it was"
                    "conflict" -> "conflict cop(ies) you rejected, kept in Changed/"
                    else -> "edit(s) from a device you rejected, kept in Changed/"
                }
            log("Mirror ${m.name}: $n $what")
        }
        val pause = decision.run.devicePause
        // Beside the deletes pause's entry: a name has no colon.
        val key = "${m.name}:device"
        if (pause == null) {
            pushed.remove(key)
        } else if (pushed[key] != pause.since) {
            pushed[key] = pause.since
            val why = "${pause.count} files changed on a device at once. chiro makes no plans until you say so."
            warn("Mirror ${m.name} holds a device's changes: $why")
            notifier?.notice("chiro: mirror ${m.name} waits", "$why See Mirrors in chiro.", urgent = true)
        }
    }

    /** The filed documents [m] should hold: up to its limit, in its areas, never the server-only tier. */
    internal fun wanted(
        snapshot: VaultSnapshot,
        policies: Policies,
        m: Mirror,
    ): List<Wanted> {
        val resolver = TierResolver(policies, snapshot.folderNotes)
        return snapshot.documents
            .filter { it.location.zone == Location.Zone.VAULT && m.takesArea(it.path) }
            .filter { m.takesTier(policies, resolver.resolve(it).effective) }
            .flatMap { doc ->
                val file = Wanted(doc.path, snapshot.root.resolve(doc.path), hash(snapshot, doc), doc.meta.id)
                // Its notes file too: titles, tags and notes on the device, Obsidian's embed works.
                val notes =
                    doc.notesPath?.takeIf { it != doc.path }?.let { path ->
                        Wanted(path, snapshot.root.resolve(path), notesHash(snapshot.root.resolve(path)), doc.meta.id)
                    }
                listOfNotNull(file, notes)
            }
    }

    /** Notes files' hashes by path, size and time: they are read again only when they changed. */
    private val notesHashes = ConcurrentHashMap<Path, Triple<Long, Long, String>>()

    private fun notesHash(file: Path): String? =
        runCatching {
            val size = Files.size(file)
            val time = Files.getLastModifiedTime(file).toMillis()
            notesHashes[file]?.takeIf { it.first == size && it.second == time }?.third
                ?: MirrorSync.sha256(file).also { notesHashes[file] = Triple(size, time, it) }
        }.getOrNull()

    private fun hash(
        snapshot: VaultSnapshot,
        doc: Document,
    ): String? =
        snapshot.hashes[doc.path]
            ?: runCatching { MirrorSync.sha256(snapshot.root.resolve(doc.path)) }.getOrNull()

    private fun audit(
        by: String,
        decision: String,
        docs: List<String>,
        files: Int,
    ) {
        runCatching {
            vault.audit()?.append(
                AuditRecord(
                    by = by,
                    request = Ulid.next(clock.instant()),
                    tool = "mirror",
                    decision = decision,
                    docs = docs.ifEmpty { null },
                    files = files,
                ),
            )
        }.onFailure { warn("Mirrors: the audit log was not written: ${it.message}") }
    }

    override fun close() {
        decisions?.close()
        executor.shutdownNow()
        runCatching { executor.awaitTermination(10, TimeUnit.SECONDS) }
    }

    companion object {
        /**
         * Where mirrors live: `CHIRO_MIRRORS`, else `mirrors/` in the instance's data folder;
         * null (no mirrors) without one.
         */
        fun locate(env: Map<String, String> = System.getenv()): Path? {
            env["CHIRO_MIRRORS"]?.trim()?.takeIf { it.isNotEmpty() }?.let { return Path.of(it) }
            return DataDir.locate(env)?.resolve(DataDir.MIRRORS)
        }
    }
}

/** A mirror's inbox, for the page: what came in since chiro started, and what it left. */
data class InboxStatus(
    val taken: Int = 0,
    val known: Int = 0,
    val last: String? = null,
    val left: List<LeftInInbox> = emptyList(),
    val waiting: Int = 0,
)
