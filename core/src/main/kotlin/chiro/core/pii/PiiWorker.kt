package chiro.core.pii

import chiro.core.clients.Trust
import chiro.core.gateway.DocumentText
import chiro.core.policy.Policies
import chiro.core.policy.Release
import chiro.core.policy.TierResolver
import chiro.core.redaction.GatewayRedaction
import chiro.core.service.VaultService
import chiro.core.vault.Document
import chiro.core.vault.Location
import java.time.LocalDate
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * PII detection at ingest, in the background: every filed document whose tier
 * releases redacted text to cloud clients (Redacted, Ask) is analysed once per version of its
 * text, newest first, and the result kept in [PiiStore]. Until then such a document's text is not
 * released to a cloud client. One text at a time, on a thread of its own at low priority, like
 * OCR; [wake] after every sync. When the service cannot answer, it tries again a minute later.
 */
class PiiWorker(
    private val service: VaultService,
    private val detector: PiiDetector,
    private val store: PiiStore = PiiStore.of(service.vault),
    private val log: (String) -> Unit = {},
    private val retryMinutes: Long = 1,
    private val checked: CheckedKeys =
        CheckedKeys(
            service.vault
                .resolve(".chiro")
                .resolve("pii")
                .resolve("checked"),
        ),
) : AutoCloseable {
    private val executor =
        Executors.newSingleThreadScheduledExecutor {
            Thread(it, "chiro-pii").apply {
                isDaemon = true
                priority = Thread.MIN_PRIORITY
            }
        }
    private val waiting = AtomicBoolean(false)

    /** The detector's version as last heard from it; null until then. Releases need an analysis by it. */
    @Volatile
    var version: String? = null
        private set

    /** `ready`, `analysing 12/54`, `queued` or `waiting: …`, for /api/status. */
    @Volatile
    var status: String = "queued"
        private set

    /**
     * How many of the documents that need an analysis have one, of how many, as the last pass left
     * it or the current one goes; null before the first pass.
     */
    @Volatile
    var coverage: Pair<Int, Int>? = null
        private set

    fun wake() {
        if (!waiting.compareAndSet(false, true)) return
        try {
            executor.execute {
                waiting.set(false)
                pass()
            }
        } catch (_: RejectedExecutionException) {
            // Closed.
        }
    }

    /** One pass over everything that needs an analysis; for tests, on the caller's thread. */
    fun pass() {
        try {
            run()
        } catch (e: PiiUnavailable) {
            if (!status.startsWith(
                    "waiting",
                )
            ) {
                log("PII detection: waiting, ${e.message}; trying again every $retryMinutes min")
            }
            status = "waiting: ${e.message}"
            retry()
        } catch (e: Exception) {
            status = "waiting: ${e.javaClass.simpleName}"
            log("PII detection: pass failed (${e.javaClass.simpleName}: ${e.message})")
            retry()
        }
    }

    private fun retry() {
        try {
            executor.schedule({ wake() }, retryMinutes, TimeUnit.MINUTES)
        } catch (_: RejectedExecutionException) {
            // Closed.
        }
    }

    private fun run() {
        val snapshot = service.snapshot ?: return
        val policies = Policies.of(snapshot) ?: return
        val resolver = TierResolver(policies, snapshot.folderNotes)
        val documents = needsDetection(snapshot.documents, policies, resolver)
        val version = detector.version().also { this.version = it }
        val text = DocumentText(snapshot.root)
        // Every piece the gateway releases: the pages and notes body, and the title, correspondent
        // and file name, one per line (GatewayRedaction.Fields).
        val texts = { d: Document ->
            runCatching { text.segments(d) }.getOrDefault(emptyList()) +
                GatewayRedaction.fieldsOf(d).joined()
        }
        // Analysed before with the same file, notes body, fields, tier and detector: not read.
        val keyOf = { d: Document ->
            val tier = resolver.resolve(d).effective
            CheckedKeys.key(
                text,
                d,
                version,
                GatewayRedaction.fieldsOf(d).joined(),
                tier,
                Trust.CLOUD.release(policies, tier).name,
            )
        }
        val todo =
            documents.filter { d ->
                val key = keyOf(d)
                if (checked.matches(d.meta.id!!, key)) return@filter false
                val missing = texts(d).any { it.isNotBlank() && store.get(it, version) == null }
                if (!missing) checked.put(d.meta.id!!, key)
                missing
            }
        coverage = documents.size - todo.size to documents.size
        if (todo.isEmpty()) {
            if (status != "ready") log("PII detection: ready, ${documents.size} document(s) analysed ($version)")
            status = "ready"
            return
        }
        log("PII detection: ${todo.size} of ${documents.size} document(s) to analyse ($version)")
        val started = System.nanoTime()
        var pages = 0
        for ((n, d) in todo.withIndex()) {
            if (Thread.currentThread().isInterrupted) return
            status = "analysing ${n + 1}/${todo.size}"
            for (segment in texts(d)) {
                if (segment.isBlank() || store.get(segment, version) != null) continue
                store.put(segment, detector.analyze(segment))
                pages++
            }
            checked.put(d.meta.id!!, keyOf(d))
            coverage = documents.size - todo.size + n + 1 to documents.size
        }
        val seconds = (System.nanoTime() - started) / 1_000_000_000
        log("PII detection: ready, analysed $pages text(s) of ${todo.size} document(s) in $seconds s")
        status = "ready"
    }

    override fun close() {
        executor.shutdownNow()
        executor.awaitTermination(10, TimeUnit.SECONDS)
    }

    companion object {
        private val REDACTING = setOf(Release.REDACTED, Release.APPROVE_REDACTED)

        /**
         * The filed documents a cloud client could get redacted text of: their effective tier
         * releases `redacted` or `approve_redacted` to cloud trust. Newest first.
         */
        fun needsDetection(
            documents: List<Document>,
            policies: Policies,
            resolver: TierResolver,
        ): List<Document> =
            documents
                .filter { it.location.zone == Location.Zone.VAULT && it.meta.id != null }
                .filter { Trust.CLOUD.release(policies, resolver.resolve(it).effective) in REDACTING }
                .sortedByDescending { it.meta.date ?: LocalDate.MIN }
    }
}
