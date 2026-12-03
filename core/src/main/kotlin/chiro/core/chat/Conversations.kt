package chiro.core.chat

import chiro.core.ai.ChatMessage
import chiro.core.config.DataDir
import chiro.core.gateway.Reference
import chiro.core.util.Ulid
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.time.Clock
import java.time.Duration
import java.time.Instant
import kotlin.io.path.createDirectories
import kotlin.io.path.deleteIfExists
import kotlin.io.path.exists
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.io.path.readText

/**
 * One thing a conversation shows, in the order it happened: what you wrote, what the model
 * answered, a tool call it made and what chiro decided about it, or a note of chiro's own.
 */
@Serializable
data class ChatItem(
    /** [USER], [ANSWER], [TOOL] or [NOTE]. */
    val kind: String,
    /** For [USER], [ANSWER] and [NOTE]: the text. */
    val text: String = "",
    /**
     * For [USER]: the documents and folders attached to the question. Only what they point at is
     * kept, never a title: the page shows the one the owner reads now.
     */
    val attached: List<Reference> = emptyList(),
    /** For [TOOL]: the provider's id of the call, the tool and its arguments as the model gave them. */
    val call: String? = null,
    val tool: String? = null,
    val args: JsonObject? = null,
    /** For [TOOL]: what chiro decided (`released`, `redacted`, `approval_required`, `hidden`, `failed`, …); [RUNNING] until it has. */
    val decision: String? = null,
    /** For [TOOL]: the one document the call was about. */
    val doc: String? = null,
    /** For [TOOL]: how many documents a list named. */
    val results: Int? = null,
    /** For [TOOL]: the plan it proposed or asked about, and the approval request it waits for or used. */
    val plan: String? = null,
    val approval: String? = null,
    /** For [TOOL]: the request's id in the audit log. */
    val request: String? = null,
    /** For [NOTE]: [STOPPED], [FAILED] or [LIMIT]. */
    val note: String? = null,
    /**
     * For [TOOL]: the turn waits for your decision on [approval] now. Only a running turn says so:
     * what a conversation keeps is what the call ended with.
     */
    val waits: Boolean = false,
) {
    companion object {
        const val USER = "user"
        const val ANSWER = "answer"
        const val TOOL = "tool"
        const val NOTE = "note"
        const val RUNNING = "running"
        const val STOPPED = "stopped"
        const val FAILED = "failed"
        const val LIMIT = "limit"
    }
}

/**
 * A conversation of the Chat page: what it shows ([items]) and what the model gets again with the
 * next question ([messages]), which holds every document text the gateway released into it.
 */
@Serializable
data class Conversation(
    val id: String,
    /** The chat in `clients.yaml` it is with. */
    val client: String,
    val clientName: String,
    /** The start of your first question. */
    val title: String,
    val created: String,
    val updated: String,
    val items: List<ChatItem> = emptyList(),
    val messages: List<ChatMessage> = emptyList(),
    /** The tokens its model calls used so far, and how many calls there were. */
    val inputTokens: Long = 0,
    val outputTokens: Long = 0,
    val calls: Int = 0,
    /**
     * The provider its model ran at and the trust the gateway served it with, when it began: what
     * [messages] holds was released for that provider and that trust, and goes to no other.
     */
    val provider: String? = null,
    val trust: String? = null,
) {
    /**
     * Whether what was released into this conversation may go to [provider] as a client of
     * [trust]: to the provider it was released for, and never to a cloud model when it was
     * released for a local one.
     */
    fun mayGoTo(
        provider: String,
        trust: String,
    ): Boolean = messages.isEmpty() || (this.provider == provider && this.trust == trust)
}

/**
 * The Chat page's conversations: one JSON file each in chiro's data folder (`chat/`), which only
 * the owner's web app reads. They are not part of the vault: no client, no mirror and no backup of
 * the vault sees them. Each is removed some days after it was last written to ([prune]).
 */
class Conversations(
    private val dir: Path,
    private val clock: Clock = Clock.systemUTC(),
) {
    private val json =
        Json {
            ignoreUnknownKeys = true
            encodeDefaults = false
        }

    @Synchronized
    fun create(
        client: String,
        clientName: String,
        provider: String? = null,
        trust: String? = null,
    ): Conversation {
        val now = clock.instant()
        return save(
            Conversation(
                id = Ulid.next(now),
                client = client,
                clientName = clientName,
                title = "",
                created = now.toString(),
                updated = now.toString(),
                provider = provider,
                trust = trust,
            ),
        )
    }

    /** The conversation [id], or null when there is none (any more) or its file cannot be read. */
    @Synchronized
    fun get(id: String): Conversation? {
        if (!Ulid.PATTERN.matches(id)) return null
        val file = dir.resolve("$id.json").takeIf { it.exists() } ?: return null
        return runCatching { json.decodeFromString(Conversation.serializer(), file.readText()) }.getOrNull()
    }

    /** Every conversation, the one written to last first. */
    @Synchronized
    fun all(): List<Conversation> =
        files()
            .mapNotNull { get(it.name.removeSuffix(".json")) }
            .sortedByDescending { it.updated }

    /** [conversation] written, with now as when it was last written to. */
    @Synchronized
    fun save(conversation: Conversation): Conversation {
        val written = conversation.copy(updated = clock.instant().toString())
        dir.createDirectories()
        val file = dir.resolve("${written.id}.json")
        val temp = dir.resolve("${written.id}.json.tmp")
        Files.writeString(temp, json.encodeToString(Conversation.serializer(), written))
        Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        return written
    }

    @Synchronized
    fun remove(id: String): Boolean = Ulid.PATTERN.matches(id) && dir.resolve("$id.json").deleteIfExists()

    /** Removes every conversation; returns how many went. */
    @Synchronized
    fun removeAll(): Int = files().count { it.deleteIfExists() }

    /**
     * Removes the conversations last written to more than [days] days ago; [keep] are left (those
     * a turn is running in). Nothing goes at 0 days: they stay until they are removed. Returns how
     * many went.
     */
    @Synchronized
    fun prune(
        days: Int,
        keep: Set<String> = emptySet(),
    ): Int {
        if (days <= 0) return 0
        val cutoff = clock.instant().minus(Duration.ofDays(days.toLong()))
        return files().count { file ->
            val id = file.name.removeSuffix(".json")
            if (id in keep) return@count false
            // A file chiro cannot read is as old as the file itself.
            val written =
                get(id)?.updated?.let { runCatching { Instant.parse(it) }.getOrNull() }
                    ?: Files.getLastModifiedTime(file).toInstant()
            written.isBefore(cutoff) && file.deleteIfExists()
        }
    }

    private fun files(): List<Path> = if (dir.exists()) dir.listDirectoryEntries("*.json") else emptyList()

    companion object {
        const val FOLDER = "chat"

        /** `chat/` in chiro's data folder, else in the vault's `.chiro/`, for a run without one. */
        fun locate(
            vault: Path,
            data: Path? = DataDir.locate(),
        ): Path = DataDir.state(vault, data).resolve(FOLDER)

        /** The start of [text] as a conversation's title: one line, at most 80 characters. */
        fun title(text: String): String {
            val line = text.trim().replace(Regex("\\s+"), " ")
            return if (line.length <= 80) line else line.take(79).trimEnd() + "…"
        }
    }
}
