package chiro.core.vault

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.moveTo
import kotlin.io.path.readText
import kotlin.io.path.writeText

/**
 * Remembers each file's hash with its size and modification time (`.chiro/fingerprints.json`),
 * so a quick scan only hashes files that look changed. The periodic full scan ignores it and
 * hashes everything, which is what catches bit rot: bytes that changed while size and time stayed
 * are marked [Entry.rot] until the file is written again. A cache: deleting it costs
 * one full hash, and forgets those marks.
 */
class FingerprintCache(
    private val file: Path,
) {
    @Serializable
    data class Entry(
        val size: Long,
        val modified: Long,
        val sha256: String,
        /** A full scan found other bytes than before under the same size and modification time. */
        val rot: Boolean = false,
    )

    private val entries: MutableMap<String, Entry> =
        if (file.exists()) {
            runCatching {
                json
                    .decodeFromString<Map<String, Entry>>(
                        file.readText(),
                    ).toMutableMap()
            }.getOrDefault(mutableMapOf())
        } else {
            mutableMapOf()
        }

    /** Whether [entries] differ from the file, so [save] has something to write. */
    private var changed = false

    @Synchronized
    fun lookup(
        path: String,
        size: Long,
        modified: Long,
    ): String? = entry(path, size, modified)?.sha256

    /** The entry for [path], if it was taken at this size and modification time. */
    @Synchronized
    fun entry(
        path: String,
        size: Long,
        modified: Long,
    ): Entry? = entries[path]?.takeIf { it.size == size && it.modified == modified }

    @Synchronized
    fun put(
        path: String,
        size: Long,
        modified: Long,
        sha256: String,
        rot: Boolean = false,
    ) {
        val entry = Entry(size, modified, sha256, rot)
        if (entries.put(path, entry) != entry) changed = true
    }

    /** The files a full scan found damaged ([Entry.rot]), whatever their size and time are now. */
    @Synchronized
    fun rot(): Set<String> = entries.filterValues { it.rot }.keys.toSet()

    /** Drops entries for files that no longer exist, then writes the cache. */
    @Synchronized
    fun save(keep: Set<String>) {
        if (entries.keys.retainAll(keep)) changed = true
        // Unchanged, it is not written again: every quick scan saves, and on a slow disk that adds up.
        if (!changed && file.exists()) return
        file.parent.createDirectories()
        val temp = file.resolveSibling("${file.fileName}.tmp")
        temp.writeText(json.encodeToString(entries.toSortedMap() as Map<String, Entry>))
        temp.moveTo(file, overwrite = true)
        changed = false
    }

    companion object {
        private val json = Json { ignoreUnknownKeys = true }
    }
}
