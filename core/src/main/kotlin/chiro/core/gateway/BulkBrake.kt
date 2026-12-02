package chiro.core.gateway

import chiro.core.policy.Policies
import java.time.Clock
import java.time.Duration
import java.time.Instant

/**
 * The bulk brake (`bulk_brake` in `policies.yaml`): per client, what it was given in the
 * last hour. Beyond [Policies.BulkBrake.documents] documents read or
 * [Policies.BulkBrake.kilobytes] of answers (UTF-8 bytes), every further document's text waits for approval,
 * Open ones included: an injected instruction to "fetch everything" stalls at the limit instead
 * of emptying the archive. Lists and metadata still answer, and count. In memory: a restart
 * starts every client's hour anew (only you can restart the server).
 */
class BulkBrake(
    private val clock: Clock = Clock.systemUTC(),
) {
    private class Use(
        val at: Instant,
        val doc: String?,
        val bytes: Long,
    )

    private val uses = HashMap<String, ArrayDeque<Use>>()

    /**
     * Why giving [client] the text of [doc] ([bytes] long) now would exceed [limits]; null when it
     * would not. A document read in the last hour counts once, however often it is read again.
     */
    @Synchronized
    fun stops(
        client: String,
        limits: Policies.BulkBrake,
        doc: String,
        bytes: Long,
    ): String? {
        val window = window(client)
        val docs = window.mapNotNull { it.doc }.toSet()
        if (doc !in docs &&
            docs.size >= limits.documents
        ) {
            return "bulk brake: ${limits.documents} documents in the last hour"
        }
        if (window.sumOf { it.bytes } + bytes > limits.kilobytes * 1024L) {
            return "bulk brake: ${limits.kilobytes} KB in the last hour"
        }
        return null
    }

    /** Counts an answer: [doc] when it gave a document's text, and its [bytes]. */
    @Synchronized
    fun record(
        client: String,
        doc: String?,
        bytes: Long,
    ) {
        window(client).addLast(Use(clock.instant(), doc, bytes))
    }

    private fun window(client: String): ArrayDeque<Use> {
        val since = clock.instant().minus(HOUR)
        val window = uses.getOrPut(client) { ArrayDeque() }
        while (window.isNotEmpty() && window.first().at.isBefore(since)) window.removeFirst()
        return window
    }

    companion object {
        private val HOUR: Duration = Duration.ofHours(1)
    }
}
