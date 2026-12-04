package chiro.server.web

import kotlinx.serialization.Serializable
import org.slf4j.LoggerFactory
import java.time.Instant
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** Where a background job stands, for the web app to show. */
@Serializable
data class JobStatus(
    val id: String,
    /** `ocr` or `import`. */
    val kind: String,
    /** What it does now: `queued`, `running`, `done` or `failed`. */
    val state: String,
    val title: String,
    val done: Int = 0,
    val total: Int = 0,
    val current: String? = null,
    val started: String,
    val finished: String? = null,
    /** One line per thing that went wrong; the job goes on with the next. */
    val errors: List<String> = emptyList(),
    /** Plans the job proposed, for review. */
    val plans: List<String> = emptyList(),
    val message: String? = null,
)

/**
 * The owner's long work (OCR of filed documents, imports) on one thread of its own, one job at a
 * time, at low priority: the server stays answering, and two jobs never fight over chiro's cores.
 */
class Jobs(
    /** Where the jobs run; a test may run them at once, on the caller's thread. */
    private val executor: ExecutorService =
        Executors.newSingleThreadExecutor {
            Thread(it, "chiro-jobs").apply {
                isDaemon = true
                priority = Thread.MIN_PRIORITY
            }
        },
) : AutoCloseable {
    private val statuses = LinkedHashMap<String, AtomicReference<JobStatus>>()
    private val log = LoggerFactory.getLogger("chiro.jobs")

    /** Queues [work], which reports through the updater it gets; returns the job's first status. */
    @Synchronized
    fun start(
        id: String,
        kind: String,
        title: String,
        work: (update: ((JobStatus) -> JobStatus) -> Unit) -> Unit,
    ): JobStatus {
        val ref = AtomicReference(JobStatus(id, kind, "queued", title, started = Instant.now().toString()))
        statuses[id] = ref
        // Keep the last twenty.
        while (statuses.size > 20) statuses.remove(statuses.keys.first())
        executor.execute {
            ref.updateAndGet { it.copy(state = "running") }
            try {
                work { change -> ref.updateAndGet(change) }
                ref.updateAndGet { it.copy(state = "done", current = null, finished = Instant.now().toString()) }
            } catch (e: Exception) {
                log.warn("Job {} ({}) failed", id, kind, e)
                ref.updateAndGet {
                    it.copy(
                        state = "failed",
                        current = null,
                        finished = Instant.now().toString(),
                        message = e.message ?: e.javaClass.simpleName,
                    )
                }
            }
        }
        return ref.get()
    }

    @Synchronized
    fun get(id: String): JobStatus? = statuses[id]?.get()

    /** The newest job of [kind]. */
    @Synchronized
    fun latest(kind: String): JobStatus? = statuses.values.map { it.get() }.lastOrNull { it.kind == kind }

    /** Whether a job of [kind] is queued or running. */
    @Synchronized
    fun busy(kind: String): Boolean =
        statuses.values.any {
            it.get().kind == kind &&
                it.get().state in setOf("queued", "running")
        }

    override fun close() {
        executor.shutdownNow()
    }
}

/**
 * Background work that fills a cache, one run at a time on a thread of its own at low priority:
 * requests while one waits fold into it. Not for the owner's jobs, which [Jobs] lists.
 */
class Background(
    private val name: String,
) : AutoCloseable {
    private val executor =
        Executors.newSingleThreadExecutor {
            Thread(it, name).apply {
                isDaemon = true
                priority = Thread.MIN_PRIORITY
            }
        }
    private val queued = AtomicBoolean(false)
    private val log = LoggerFactory.getLogger("chiro.jobs")

    fun request(work: () -> Unit) {
        if (!queued.compareAndSet(false, true)) return
        try {
            executor.execute {
                queued.set(false)
                try {
                    work()
                } catch (e: Exception) {
                    log.warn("{} failed", name, e)
                }
            }
        } catch (_: RejectedExecutionException) {
            queued.set(false)
        }
    }

    override fun close() {
        executor.shutdownNow()
    }
}
