package chiro.server.web

import chiro.core.clients.Tokens
import chiro.core.config.DataDir
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.SecureRandom
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.Base64
import kotlin.io.path.deleteIfExists
import kotlin.io.path.exists
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.io.path.readText
import kotlin.io.path.writeText

/** A client CLI's import key as the web app lists it. */
@Serializable
data class CliKey(
    val id: String,
    val name: String,
    val created: String,
    val expires: String,
    /** The owner's session that allowed it. */
    val allowedBy: String,
)

/** A CLI that asked to connect and waits for the owner to type its code. */
@Serializable
data class PendingConnect(
    val code: String,
    val name: String,
    val from: String,
    val requested: String,
    val expires: String,
)

/**
 * Import keys for the client CLI, granted like a TV signs in: the CLI asks for a
 * connection and shows a code, the owner types it into the web app, and the CLI's next poll gets
 * the key, once. A key opens the import routes only, for twelve hours; chiro keeps its SHA-256 in
 * `cli-keys/` of its data folder, beside the owner's passkeys.
 */
class CliKeys(
    private val dir: Path,
    private val clock: Clock = Clock.systemUTC(),
) {
    private class Waiting(
        val code: String,
        val name: String,
        val from: String,
        val pollSha256: String,
        val requested: Instant,
        val expires: Instant,
        @Volatile var key: String? = null,
        @Volatile var allowedBy: String? = null,
    )

    private val waiting = LinkedHashMap<String, Waiting>()

    /** A new connection: the code to show, and the secret only the CLI holds, to poll with. */
    @Synchronized
    fun connect(
        name: String,
        from: String,
    ): Pair<PendingConnect, String> {
        prune()
        // A few CLIs at a time at most: whoever floods the endpoint pushes out only its own codes.
        while (waiting.size >= MAX_WAITING) waiting.remove(waiting.keys.first())
        val code = code()
        val poll = secret()
        val now = clock.instant()
        val w = Waiting(code, name.take(60), from.take(60), Tokens.sha256(poll), now, now.plus(CODE_TTL))
        waiting[code] = w
        return pending(w) to poll
    }

    /** The connections that wait for a code, newest first. */
    @Synchronized
    fun pending(): List<PendingConnect> {
        prune()
        return waiting.values
            .filter { it.key == null }
            .reversed()
            .map(::pending)
    }

    /** The owner allows the CLI showing [code]: its key is made and waits for the CLI's poll. */
    @Synchronized
    fun allow(
        code: String,
        allowedBy: String,
    ): PendingConnect? {
        prune()
        val w = waiting[normal(code)]?.takeIf { it.key == null } ?: return null
        val key = KEY_PREFIX + secret()
        val now = clock.instant()
        Files.createDirectories(dir)
        write(
            dir.resolve(Tokens.sha256(key)),
            JSON.encodeToString(
                CliKey.serializer(),
                CliKey("", w.name, now.toString(), now.plus(KEY_TTL).toString(), allowedBy),
            ),
        )
        w.key = key
        w.allowedBy = allowedBy
        return pending(w)
    }

    /** The owner turns [code] down. */
    @Synchronized
    fun deny(code: String): Boolean = waiting.remove(normal(code)) != null

    /**
     * The CLI's poll: the key once it is allowed (then the connection is gone), `PENDING` while it
     * waits, null when [poll] fits no connection (wrong, expired, denied or fetched already).
     */
    @Synchronized
    fun poll(poll: String): String? {
        prune()
        if (poll.isBlank() || poll.length > 200) return null
        val hash = Tokens.sha256(poll)
        val w = waiting.values.firstOrNull { Tokens.sameHash(it.pollSha256, hash) } ?: return null
        val key = w.key ?: return PENDING
        waiting.remove(w.code)
        return key
    }

    /** The key's entry when [key] is a live import key. */
    fun authenticate(key: String?): CliKey? {
        if (key == null || !key.startsWith(KEY_PREFIX) || key.length > 200) return null
        val file = dir.resolve(Tokens.sha256(key))
        if (!file.exists()) return null
        val entry = read(file) ?: return null
        if (!Instant.parse(entry.expires).isAfter(clock.instant())) {
            file.deleteIfExists()
            return null
        }
        return entry.copy(id = file.name.take(12))
    }

    fun keys(): List<CliKey> =
        if (!dir.exists()) {
            emptyList()
        } else {
            dir
                .listDirectoryEntries()
                .filter { !it.name.startsWith(".") }
                .mapNotNull { f ->
                    read(f)?.copy(id = f.name.take(12))?.takeIf { Instant.parse(it.expires).isAfter(clock.instant()) }
                }.sortedBy { it.created }
        }

    @Synchronized
    fun revoke(id: String): Boolean {
        if (!Regex("^[0-9a-f]{12}$").matches(id) || !dir.exists()) return false
        val found = dir.listDirectoryEntries().filter { it.name.startsWith(id) }
        if (found.size != 1) return false
        return found.single().deleteIfExists()
    }

    private fun prune() {
        val now = clock.instant()
        waiting.values.removeIf { !it.expires.isAfter(now) }
    }

    private fun pending(w: Waiting) =
        PendingConnect(w.code, w.name, w.from, w.requested.toString(), w.expires.toString())

    private fun read(file: Path): CliKey? =
        runCatching {
            JSON.decodeFromString(CliKey.serializer(), file.readText())
        }.getOrNull()

    private fun write(
        file: Path,
        text: String,
    ) {
        val tmp = file.resolveSibling(".${file.name}.tmp")
        tmp.writeText(text)
        Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
    }

    companion object {
        const val KEY_PREFIX = "chiro_imp_"
        const val PENDING = "pending"
        private const val MAX_WAITING = 5
        private val CODE_TTL = Duration.ofMinutes(10)
        val KEY_TTL: Duration = Duration.ofHours(12)
        private val JSON = Json { ignoreUnknownKeys = true }
        private val RANDOM = SecureRandom()

        /** No 0/O, 1/I/L: a code you read off a terminal and type. */
        private const val ALPHABET = "23456789ABCDEFGHJKMNPQRSTUVWXYZ"

        fun of(
            vault: Path,
            data: Path? = DataDir.locate(),
        ) = CliKeys(DataDir.state(vault, data).resolve(DataDir.CLI_KEYS))

        private fun code(): String {
            val chars = (1..8).map { ALPHABET[RANDOM.nextInt(ALPHABET.length)] }.joinToString("")
            return chars.take(4) + "-" + chars.drop(4)
        }

        /** `kq7m3xhd` → `KQ7M-3XHD`. */
        fun normal(code: String): String {
            val clean = code.uppercase().filter { it in ALPHABET }
            return if (clean.length == 8) clean.take(4) + "-" + clean.drop(4) else code.uppercase()
        }

        private fun secret(): String =
            Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32).also { RANDOM.nextBytes(it) })
    }
}
