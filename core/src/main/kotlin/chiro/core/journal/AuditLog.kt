package chiro.core.journal

import chiro.core.util.Ulid
import chiro.core.vault.CacheDir
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.security.MessageDigest
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.isDirectory
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.io.path.readLines

/** One client request and what chiro decided, kept forever. */
@Serializable
data class AuditRecord(
    val v: Int = 0,
    val ts: String = "",
    val by: String,
    val request: String,
    val tool: String,
    val decision: String,
    val doc: String? = null,
    val tier: String? = null,
    @SerialName("released_sha256") val releasedSha256: String? = null,
    /**
     * For `classify`: the model, and how many file names, example names and excerpts went out;
     * [folders]: how many folder names the classifier view showed.
     */
    val model: String? = null,
    val files: Int? = null,
    val examples: Int? = null,
    val excerpts: Int? = null,
    val folders: Int? = null,
    /** For a `failed` call: why, as an HTTP status or an error's kind. */
    val error: String? = null,
    /** For a gateway request: the tool's arguments as the client gave them. */
    val args: JsonObject? = null,
    /**
     * For a gateway list (search, browse, recent): every document it named, and how many. For
     * `classify`: the documents the call was about, in the order sent, those with an id.
     */
    val docs: List<String>? = null,
    val results: Int? = null,
    /** For `get_document`: the pages it released, e.g. `1-7 of 12`. */
    val pages: String? = null,
    /** The approval request a record belongs to. */
    val approval: String? = null,
    /** For your decision on an approval: the client it was for, and `once` or `hour`. */
    val client: String? = null,
    val scope: String? = null,
    /** Why a document waits for approval: `tier ask`, `flag hidden_text`, `bulk brake: …`. */
    val reasons: List<String>? = null,
    /** For `plan_changes` and `get_plan`: the plan. */
    val plan: String? = null,
    /** For chiro's backups: the repository, without a password, and the snapshot. */
    val target: String? = null,
    val snapshot: String? = null,
    /** For a backup: the bytes the snapshot holds (with [files]). */
    val bytes: Long? = null,
    /** For `classify`, decision `answered`: what came back, per document. */
    val answers: List<ClassifyAnswer>? = null,
    /**
     * For `classify`, decision `answered`, or `failed` when a reply came: the SHA-256 of the
     * model's reply exactly as it came back, which `.chiro/sent/` keeps a while beside what was sent.
     */
    @SerialName("response_sha256") val responseSha256: String? = null,
    /** For the same: why the model stopped (`end_turn`, `max_tokens`, `refusal`), and the tokens the call used. */
    @SerialName("stop_reason") val stopReason: String? = null,
    @SerialName("input_tokens") val inputTokens: Long? = null,
    @SerialName("output_tokens") val outputTokens: Long? = null,
)

/**
 * One file's answer from the cloud classifier, as the model gave it: codes from the
 * classifier view, never paths, so the record says what the model said, whatever was renamed since.
 */
@Serializable
data class ClassifyAnswer(
    /** The file's number in what was sent. */
    val n: Int,
    /** The document, when it had an id when the call was made. */
    val doc: String? = null,
    /** The rules' pick the call sent: an ID's code or `new`; null for none. */
    val chosen: String? = null,
    /** The answer: an ID's code (`12.02`), a sealed area's or category's (`40-49`, `43`), or `new`. */
    val id: String,
    /** For `new`: the category's code and the new ID's name. */
    val category: String? = null,
    val name: String? = null,
    /**
     * The document's type and tags, from the lists the call offered, and its title and
     * correspondent, as they passed chiro's checks; absent in records from before the classifier
     * answered them, and for what it did not answer.
     */
    val type: String? = null,
    val tags: List<String>? = null,
    val title: String? = null,
    val correspondent: String? = null,
    /** The fields that held a value chiro dropped (`type`, `tags`, `title`, `correspondent`); the kept reply shows it. */
    val dropped: List<String>? = null,
)

/**
 * The audit log: append-only JSON Lines in `01 Chiro/audit/`, one file per UTC month. [sent] is
 * where the cloud classifier's calls keep what they sent and what came back for a while
 * (`.chiro/sent/`); without it, nothing is kept there.
 */
class AuditLog(
    private val dir: Path,
    private val clock: Clock = Clock.systemUTC(),
    private val sent: Path? = null,
) {
    @Synchronized
    fun append(record: AuditRecord): AuditRecord {
        dir.createDirectories()
        val now = clock.instant()
        val written = record.copy(v = 0, ts = DateTimeFormatter.ISO_INSTANT.format(now))
        val file = dir.resolve("${MONTH.format(now)}.jsonl")
        val text =
            buildString {
                if (needsNewline(file)) append('\n')
                append(json.encodeToString(AuditRecord.serializer(), written)).append('\n')
            }
        val options = arrayOf(StandardOpenOption.CREATE, StandardOpenOption.APPEND, StandardOpenOption.WRITE)
        FileChannel.open(file, *options).use { channel ->
            channel.write(ByteBuffer.wrap(text.toByteArray()))
            channel.force(false)
        }
        return written
    }

    /**
     * Keeps the exact text [request] released, beside the log in `released/<request>.txt`:
     * its SHA-256 is the record's `released_sha256`, so what went out can be
     * read and checked. Written before the record, so a record never names a missing copy.
     */
    @Synchronized
    fun release(
        request: String,
        text: String,
    ): Path {
        val file = dir.resolve(RELEASED).createDirectories().resolve("$request.txt")
        Files.write(file, text.toByteArray(Charsets.UTF_8))
        return file
    }

    /** The text [request] released, if a copy was kept. */
    fun released(request: String): String? =
        dir
            .resolve(RELEASED)
            .resolve("$request.txt")
            .takeIf { it.exists() }
            ?.let { Files.readString(it) }

    /**
     * Keeps the exact text a model call [request] sent in `.chiro/sent/<request>.txt`, for as long
     * as `keep_sent` says; the daily full scan prunes it ([pruneSent]). Its SHA-256 is the record's
     * `released_sha256`. Written before the record. A chat's calls give their client's id as [of]
     * and are kept in a folder of that name, so each chat's `keep_sent` prunes its own.
     */
    @Synchronized
    fun keep(
        request: String,
        text: String,
        of: String? = null,
    ): Path? = keepIn(request, "$request.txt", text, of)

    /**
     * Keeps the model's reply to [request] exactly as it came back, beside what it sent, in
     * `.chiro/sent/<request>.reply.txt`: kept and pruned as that is. Its SHA-256 is the
     * `answered` or `failed` record's `response_sha256`. Written before the record.
     */
    @Synchronized
    fun keepReply(
        request: String,
        text: String,
        of: String? = null,
    ): Path? = keepIn(request, "$request$REPLY", text, of)

    private fun keepIn(
        request: String,
        name: String,
        text: String,
        of: String?,
    ): Path? {
        val dir = sent ?: return null
        require(Ulid.PATTERN.matches(request)) { "not a request id: $request" }
        require(of == null || Ulid.PATTERN.matches(of)) { "not a client id: $of" }
        CacheDir.ensure(dir.parent)
        val file = (of?.let { dir.resolve(it) } ?: dir).createDirectories().resolve(name)
        Files.write(file, text.toByteArray(Charsets.UTF_8))
        return file
    }

    /** Where a text of [record]'s request named [name] may lie: in `.chiro/sent/`, or in its client's folder there. */
    private fun inSent(
        record: AuditRecord,
        name: String,
    ): List<Path> {
        val dir = sent ?: return emptyList()
        val client = record.by.removePrefix("client:").takeIf { it != record.by && Ulid.PATTERN.matches(it) }
        return listOfNotNull(dir.resolve(name), client?.let { dir.resolve(it).resolve(name) })
    }

    /**
     * What [record] sent, checked against its `released_sha256`: from `.chiro/sent/`,
     * else from `audit/released/` (the classifier kept it there before, and the gateway keeps the
     * answers that are not the vault's own text there). Null when no copy is kept for its kind of
     * request; [Kept.text] null when one would be but is no longer.
     */
    fun kept(record: AuditRecord): Kept? {
        val file = copyOf(record) ?: return if (keepsCopy(record)) Kept(null) else null
        val bytes = Files.readAllBytes(file)
        val matches = record.releasedSha256 != null && sha256(bytes) == record.releasedSha256
        return Kept(String(bytes, Charsets.UTF_8), matches)
    }

    /**
     * Whether a copy of what [record] sent lies on disk, without reading it: null when none is
     * kept for its kind of request, false when a classifier call's copy is gone.
     */
    fun isKept(record: AuditRecord): Boolean? =
        when {
            copyOf(record) != null -> true
            keepsCopy(record) -> false
            else -> null
        }

    private fun copyOf(record: AuditRecord): Path? {
        val request = record.request.takeIf { Ulid.PATTERN.matches(it) } ?: return null
        // A path is itself a list of its parts: it is added as one element.
        return (inSent(record, "$request.txt") + listOf(dir.resolve(RELEASED).resolve("$request.txt")))
            .firstOrNull { it.exists() }
    }

    /** A call to a model, the cloud classifier's or a chat's, that sent something: its text was kept, at least for a while. */
    private fun keepsCopy(record: AuditRecord): Boolean = record.tool in MODEL_CALLS && record.releasedSha256 != null

    /**
     * What came back for [record], an `answered` or `failed` record, checked against its
     * `response_sha256`. Null when no reply is recorded (none came, or the record is older than
     * keeping them); [Kept.text] null when the reply is no longer kept.
     */
    fun reply(record: AuditRecord): Kept? {
        val expected = record.responseSha256 ?: return null
        val file = replyOf(record) ?: return Kept(null)
        val bytes = Files.readAllBytes(file)
        return Kept(String(bytes, Charsets.UTF_8), sha256(bytes) == expected)
    }

    /** Whether the reply [record] names lies on disk, without reading it; null when it names none. */
    fun isReplyKept(record: AuditRecord): Boolean? = record.responseSha256?.let { replyOf(record) != null }

    private fun replyOf(record: AuditRecord): Path? {
        val request = record.request.takeIf { Ulid.PATTERN.matches(it) } ?: return null
        return inSent(record, "$request$REPLY").firstOrNull { it.exists() }
    }

    /** A kept text and whether its SHA-256 is the one the log recorded; [text] null once pruned. */
    data class Kept(
        val text: String?,
        val verified: Boolean = false,
    )

    fun read(): List<AuditRecord> =
        if (!dir.exists()) {
            emptyList()
        } else {
            dir.listDirectoryEntries("*.jsonl").sortedBy { it.name }.flatMap { file ->
                file.readLines().filter { it.isNotBlank() }.mapNotNull { line ->
                    runCatching { json.decodeFromString(AuditRecord.serializer(), line) }.getOrNull()
                }
            }
        }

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

        /** The folder beside the monthly logs that holds released texts. */
        const val RELEASED = "released"

        /** The folder in `.chiro/` that keeps what the classifier's calls sent. */
        const val SENT = "sent"

        /** What a reply's file in `.chiro/sent/` ends in, after its request's id. */
        const val REPLY = ".reply.txt"

        /** How many days `.chiro/sent/` keeps a text unless `clients.yaml` says otherwise. */
        const val KEEP_SENT_DAYS = 30

        private const val CLASSIFY = "classify"

        /** The records of calls chiro makes to a model itself: the cloud classifier's and a chat's. */
        private val MODEL_CALLS = setOf(CLASSIFY, "chat")

        /**
         * Removes texts in [dir] (`.chiro/sent/`, or a chat's folder in it), what was sent and what
         * came back alike, older than [days] days by when they were written; 0 removes them all.
         * Returns how many went.
         */
        fun pruneSent(
            dir: Path,
            days: Int,
            now: Instant,
        ): Int {
            if (!dir.exists()) return 0
            val cutoff = now.minus(Duration.ofDays(days.toLong().coerceAtLeast(0)))
            var removed = 0
            dir.listDirectoryEntries("*.txt").forEach { file ->
                val written = runCatching { Files.getLastModifiedTime(file).toInstant() }.getOrNull() ?: return@forEach
                if (days <= 0 || written.isBefore(cutoff)) {
                    if (runCatching { Files.deleteIfExists(file) }.getOrDefault(false)) removed++
                }
            }
            return removed
        }

        /**
         * Prunes the folders in [dir] that hold one chat's texts each, by the days [daysOf] gives
         * for the chat of that id, and removes a folder once it is empty. Returns how many texts went.
         */
        fun pruneSentOfChats(
            dir: Path,
            now: Instant,
            daysOf: (String) -> Int,
        ): Int {
            if (!dir.exists()) return 0
            var removed = 0
            dir.listDirectoryEntries().filter { it.isDirectory() && Ulid.PATTERN.matches(it.name) }.forEach { folder ->
                removed += pruneSent(folder, daysOf(folder.name), now)
                runCatching { if (folder.listDirectoryEntries().isEmpty()) Files.deleteIfExists(folder) }
            }
            return removed
        }

        internal fun sha256(bytes: ByteArray): String =
            MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

        private val MONTH = DateTimeFormatter.ofPattern("yyyy-MM").withZone(ZoneOffset.UTC)
    }
}
