package chiro.core.journal

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.io.path.readLines

/** One change to the vault. */
@Serializable
data class JournalEvent(
    val v: Int = 0,
    val seq: Long = 0,
    val ts: String = "",
    val type: String,
    val by: String,
    val doc: String? = null,
    val path: String? = null,
    val from: String? = null,
    val to: String? = null,
    val sha256: String? = null,
    val plan: String? = null,
    /**
     * For `client.changed`: the client, and what changed (`added`, `revoked`, `tier_limit open -> ask`).
     * For a system file changed outside chiro (`policy.changed`, `mirror.changed`, `client.changed`):
     * `edited`, `created` or `removed`, with the file in `path` and no client.
     */
    val client: String? = null,
    val change: String? = null,
) {
    companion object Types {
        const val DOCUMENT_ADDED = "document.added"
        const val DOCUMENT_CHANGED = "document.changed"
        const val DOCUMENT_MOVED = "document.moved"
        const val DOCUMENT_METADATA = "document.metadata"
        const val DOCUMENT_TRASHED = "document.trashed"
        const val DOCUMENT_RESTORED = "document.restored"
        const val DOCUMENT_PURGED = "document.purged"
        const val DOCUMENT_MISSING = "document.missing"
        const val FOLDER_CREATED = "folder.created"
        const val FOLDER_REMOVED = "folder.removed"
        const val FOLDER_MOVED = "folder.moved"
        const val FOLDER_NOTE = "folder.note"

        /** A removed folder's note in the trash, deleted for good by the purge. */
        const val FOLDER_PURGED = "folder.purged"
        const val POLICY_CHANGED = "policy.changed"
        const val MIRROR_CHANGED = "mirror.changed"
        const val CLIENT_CHANGED = "client.changed"
    }
}

/**
 * The change journal: append-only JSON Lines in `01 Chiro/journal/`, one file per UTC month.
 * `seq` rises by one per event across all files, so a reader can resume and see gaps.
 */
class Journal(
    private val dir: Path,
    private val clock: Clock = Clock.systemUTC(),
) {
    private var lastSeq: Long = -1

    /** Appends [events] in order, assigning `seq` and `ts`; returns them as written. */
    @Synchronized
    fun append(events: List<JournalEvent>): List<JournalEvent> {
        if (events.isEmpty()) return emptyList()
        dir.createDirectories()
        var seq = lastSeq()
        val now = clock.instant()
        val written = events.map { it.copy(v = 0, seq = ++seq, ts = TIMESTAMP.format(now)) }
        val file = dir.resolve("${MONTH.format(now)}.jsonl")
        val text =
            buildString {
                if (needsNewline(file)) append('\n')
                written.forEach { append(json.encodeToString(JournalEvent.serializer(), it)).append('\n') }
            }
        val options = arrayOf(StandardOpenOption.CREATE, StandardOpenOption.APPEND, StandardOpenOption.WRITE)
        FileChannel.open(file, *options).use { channel ->
            channel.write(ByteBuffer.wrap(text.toByteArray()))
            channel.force(false)
        }
        lastSeq = seq
        return written
    }

    fun append(event: JournalEvent): JournalEvent = append(listOf(event)).single()

    /** Every event with a `seq` above [afterSeq], oldest first. A torn last line from a crash is skipped. */
    fun read(afterSeq: Long = 0): List<JournalEvent> =
        files()
            .flatMap { file ->
                file.readLines().filter { it.isNotBlank() }.mapNotNull { line ->
                    runCatching { json.decodeFromString(JournalEvent.serializer(), line) }.getOrNull()
                }
            }.filter { it.seq > afterSeq }

    /** The highest `seq` written so far, 0 for an empty journal. */
    @Synchronized
    fun lastSeq(): Long {
        if (lastSeq < 0) lastSeq = read(0).lastOrNull()?.seq ?: 0
        return lastSeq
    }

    private fun files(): List<Path> =
        if (dir.exists()) dir.listDirectoryEntries("*.jsonl").sortedBy { it.name } else emptyList()

    private fun needsNewline(file: Path): Boolean {
        if (!file.exists() || Files.size(file) == 0L) return false
        FileChannel.open(file, StandardOpenOption.READ).use { channel ->
            val last = ByteBuffer.allocate(1)
            channel.read(last, channel.size() - 1)
            return last.get(0) != '\n'.code.toByte()
        }
    }

    companion object {
        private val json =
            Json {
                explicitNulls = false
                encodeDefaults = true
                ignoreUnknownKeys = true
            }
        private val MONTH = DateTimeFormatter.ofPattern("yyyy-MM").withZone(ZoneOffset.UTC)
        private val TIMESTAMP = DateTimeFormatter.ISO_INSTANT

        fun parseTs(ts: String): Instant = Instant.parse(ts)
    }
}
