package chiro.core.service

import chiro.core.journal.Journal
import chiro.core.journal.JournalEvent
import chiro.core.plan.SetMetadata
import chiro.core.vault.Filed
import chiro.core.vault.Location
import chiro.core.vault.VaultSnapshot
import kotlinx.serialization.json.JsonPrimitive
import java.time.Instant
import java.time.ZoneId

/**
 * `filed` for documents that have none although the journal shows when they were filed:
 * filed before chiro wrote the key, or moved into their ID folder outside chiro. Each gets the time
 * of its last filing move, when that came after its `added`; every other document keeps `added` as
 * its filing time, and one with `filed` is left as it is.
 */
class FiledBackfill(
    private val snapshot: VaultSnapshot,
    private val events: List<JournalEvent>,
    private val zone: ZoneId,
) {
    /** One `set_metadata` per document that gets `filed`, in path order. */
    fun ops(): List<SetMetadata> {
        val filings = lastFilings(events)
        if (filings.isEmpty()) return emptyList()
        return snapshot.documents
            .asSequence()
            .filter { it.location.zone == Location.Zone.VAULT && it.location.id != null }
            .filter { it.notesPath != null && Filed.KEY !in it.meta.raw }
            .sortedBy { it.path }
            .mapNotNull { document ->
                val id = document.meta.id ?: return@mapNotNull null
                val at = filings[id] ?: return@mapNotNull null
                if (!at.isAfter(Filed.added(document.meta) ?: Instant.MIN)) return@mapNotNull null
                SetMetadata(id, set = mapOf(Filed.KEY to JsonPrimitive(Filed.format(at, zone))))
            }.toList()
    }

    companion object {
        /**
         * When each document was last filed by a move, as the journal tells it: a `document.moved`
         * into an ID folder from anywhere but that ID folder ([Filed.isFiling]). Not when a
         * `folder.moved` written with it (the same `ts`) explains the move: a folder renamed, or
         * given another number, takes its documents along without filing them. A later
         * `document.added`, or a move out of the ID folders, forgets it.
         */
        fun lastFilings(events: List<JournalEvent>): Map<String, Instant> {
            val last = HashMap<String, Instant>()
            var start = 0
            while (start < events.size) {
                // The events one append wrote share their `ts`: a folder's move comes with its documents'.
                var end = start
                while (end < events.size && events[end].ts == events[start].ts) end++
                val batch = events.subList(start, end)
                val folders = batch.filter { it.type == JournalEvent.FOLDER_MOVED }
                for (event in batch) {
                    val doc = event.doc ?: continue
                    when (event.type) {
                        JournalEvent.DOCUMENT_ADDED -> last.remove(doc)
                        JournalEvent.DOCUMENT_MOVED -> {
                            val from = event.from ?: continue
                            val to = event.to ?: continue
                            if (folders.any { carried(it, from, to) }) continue
                            val target = to.substringBeforeLast('/', "")
                            when {
                                Filed.isFiling(from.substringBeforeLast('/', ""), target) ->
                                    runCatching { Journal.parseTs(event.ts) }.getOrNull()?.let { last[doc] = it }
                                !Filed.inIdFolder(target) -> last.remove(doc)
                            }
                        }
                    }
                }
                start = end
            }
            return last
        }

        /** Whether folder move [folder] took the document at [from] to [to] along. */
        private fun carried(
            folder: JournalEvent,
            from: String,
            to: String,
        ): Boolean {
            val old = folder.from ?: return false
            val new = folder.to ?: return false
            return from.startsWith("$old/") && to == new + from.removePrefix(old)
        }
    }
}
