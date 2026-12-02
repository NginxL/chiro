package chiro.core.journal

import chiro.core.vault.VaultSnapshot

/**
 * Turns two states of the vault into journal events: what the watcher and the periodic
 * fingerprint scan report for changes made outside chiro (`by: external`).
 *
 * Documents are matched by their `id`; documents without one (no notes file yet) by path. Two
 * documents with one id are a copied pair: the one where the id was before
 * keeps it, the copy counts by its path, as a new document.
 */
object ChangeDetector {
    fun diff(
        before: VaultSnapshot,
        after: VaultSnapshot,
        by: String = "external",
    ): List<JournalEvent> = diff(VaultState.of(before), VaultState.of(after), by)

    fun diff(
        before: VaultState,
        after: VaultState,
        by: String = "external",
    ): List<JournalEvent> {
        val old = unique(before.documents, emptyMap()).associateBy { it.key }
        val new = unique(after.documents, old.mapValues { it.value.path }).associateBy { it.key }
        val events = mutableListOf<JournalEvent>()

        for ((key, now) in new) {
            val was = old[key]
            if (was == null) {
                events +=
                    JournalEvent(
                        type = JournalEvent.DOCUMENT_ADDED,
                        by = by,
                        doc = now.id,
                        path = now.path,
                        sha256 = now.sha256,
                    )
                continue
            }
            if (was.path != now.path) {
                val type =
                    when {
                        now.zone == TRASH -> JournalEvent.DOCUMENT_TRASHED
                        was.zone == TRASH -> JournalEvent.DOCUMENT_RESTORED
                        else -> JournalEvent.DOCUMENT_MOVED
                    }
                events += JournalEvent(type = type, by = by, doc = now.id, from = was.path, to = now.path)
            }
            if (now.sha256 != null && was.sha256 != null && now.sha256 != was.sha256) {
                events +=
                    JournalEvent(
                        type = JournalEvent.DOCUMENT_CHANGED,
                        by = by,
                        doc = now.id,
                        path = now.path,
                        sha256 = now.sha256,
                    )
            }
            if (was.meta != now.meta) {
                events += JournalEvent(type = JournalEvent.DOCUMENT_METADATA, by = by, doc = now.id, path = now.path)
            }
        }
        for ((key, was) in old) {
            if (key !in
                new
            ) {
                events +=
                    JournalEvent(type = JournalEvent.DOCUMENT_MISSING, by = by, doc = was.id, path = was.path)
            }
        }
        val moved = movedFolders(before.folderNotes, after.folderNotes)
        for ((from, to) in moved) {
            events +=
                JournalEvent(type = JournalEvent.FOLDER_MOVED, by = by, from = from, to = to)
        }
        val movedAway =
            moved.keys.flatMap { from ->
                before.folderNotes.keys.filter {
                    it == from ||
                        it.startsWith("$from/")
                }
            }
        val movedHere =
            moved.values.flatMap { to ->
                after.folderNotes.keys.filter { it == to || it.startsWith("$to/") }
            }
        for (folder in (before.folderNotes.keys + after.folderNotes.keys).sorted()) {
            if (folder in movedAway &&
                folder !in after.folderNotes ||
                folder in movedHere &&
                folder !in before.folderNotes
            ) {
                continue
            }
            if (before.folderNotes[folder] != after.folderNotes[folder]) {
                events += JournalEvent(type = JournalEvent.FOLDER_NOTE, by = by, path = folder)
            }
        }
        events += systemFiles(before.systemFiles, after.systemFiles, by)
        return events
    }

    /**
     * [documents] with one key each: of several sharing an id, the one at its [known] path keeps
     * the key (else the first by path), and the others count by their path, without the id.
     */
    private fun unique(
        documents: List<DocState>,
        known: Map<String, String>,
    ): List<DocState> =
        documents.groupBy { it.key }.flatMap { (key, group) ->
            if (group.size == 1) {
                group
            } else {
                val keeper = group.firstOrNull { it.path == known[key] } ?: group.minBy { it.path }
                group.map { if (it === keeper) it else it.copy(key = "path:${it.path}", id = null) }
            }
        }

    /**
     * Folders renamed or moved: a folder note gone from one place and one with the same number and
     * frontmatter come in another, one to one. Of a moved tree, only its top is named.
     */
    private fun movedFolders(
        before: Map<String, String>,
        after: Map<String, String>,
    ): Map<String, String> {
        val gone = (before.keys - after.keys).groupBy { key(it, before.getValue(it)) }
        val came = (after.keys - before.keys).groupBy { key(it, after.getValue(it)) }
        val pairs =
            gone
                .filter { (k, from) -> k.first.isNotEmpty() && from.size == 1 && came[k]?.size == 1 }
                .map { (k, from) -> from.single() to came.getValue(k).single() }
                .toMap()
        // A folder below a moved one moved with it: its parent's move says so.
        return pairs.filterNot { (from, to) ->
            pairs.any { (f, t) -> f != from && from.startsWith("$f/") && to == t + from.removePrefix(f) }
        }
    }

    /** A folder's Johnny.Decimal number (the name up to its first space) and its note's digest. */
    private fun key(
        folder: String,
        digest: String,
    ): Pair<String, String> {
        val name = folder.substringAfterLast('/')
        val number = name.substringBefore(' ', "").takeIf { it.isNotEmpty() && it[0].isDigit() } ?: ""
        return number to digest
    }

    /** `policies.yaml`, `mirrors.yaml` or `clients.yaml` changed outside chiro. */
    private fun systemFiles(
        before: Map<String, String>,
        after: Map<String, String>,
        by: String,
    ): List<JournalEvent> {
        // A state saved before chiro kept these: it cannot tell what changed, so it says nothing.
        if (before.isEmpty()) return emptyList()
        return (before.keys + after.keys).sorted().mapNotNull { path ->
            val was = before[path]
            val now = after[path]
            if (was == now) return@mapNotNull null
            val type =
                when (path.substringAfterLast('/')) {
                    "policies.yaml" -> JournalEvent.POLICY_CHANGED
                    "mirrors.yaml" -> JournalEvent.MIRROR_CHANGED
                    else -> JournalEvent.CLIENT_CHANGED
                }
            val change =
                when {
                    was == null -> "created"
                    now == null -> "removed"
                    else -> "edited"
                }
            JournalEvent(type = type, by = by, path = path, change = change)
        }
    }

    private const val TRASH = "TRASH"
}
