package chiro.core.owner

import chiro.core.clients.Tokens
import chiro.core.config.DataDir
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.SecureRandom
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.Base64
import kotlin.io.path.createDirectories
import kotlin.io.path.deleteIfExists
import kotlin.io.path.exists
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.io.path.readText
import kotlin.io.path.writeText

/**
 * One of the owner's passkeys: what chiro keeps to check a WebAuthn assertion. The
 * public key, never a secret: [credential] is the authenticator's attested credential data
 * (AAGUID, credential id, COSE public key), base64url, as WebAuthn defines its bytes.
 */
@Serializable
data class Passkey(
    /** The credential id, base64url. */
    val id: String,
    val name: String,
    val credential: String,
    /** The authenticator's signature counter as last seen; many passkeys keep it at 0. */
    val counter: Long = 0,
    val uvInitialized: Boolean = true,
    val backupEligible: Boolean? = null,
    val backupState: Boolean? = null,
    val created: String,
    val lastUsed: String? = null,
)

/** A signed-in browser: a passkey assertion made it, and it ends on its own. */
@Serializable
data class OwnerSessionRecord(
    /** The start of the token's hash, as the app lists and ends it. */
    val id: String = "",
    /** The passkey that signed it in. */
    val passkey: String,
    val passkeyName: String,
    val created: String,
    val lastUsed: String,
    /** What the browser said it is, shortened, so the owner tells sessions apart. */
    val agent: String = "",
)

/**
 * The owner's passkeys, one-time enrollment codes and signed-in sessions, in
 * `passkeys/` and `sessions/` of chiro's data folder: a passkey belongs to this
 * server's https name, not to the archive, and deleting the vault's cache signs nobody out. A run
 * without a data folder keeps them in `.chiro/`. Only public keys and hashes of tokens are kept.
 */
class Passkeys(
    private val root: Path,
    private val clock: Clock = Clock.systemUTC(),
) {
    private val dir = root.resolve("passkeys")
    private val sessions = root.resolve("sessions")
    private val credentials = dir.resolve("credentials.json")
    private val json = Json { ignoreUnknownKeys = true }

    /** The WebAuthn user handle of this instance's owner: random, made once. */
    @Synchronized
    fun userHandle(): ByteArray {
        val file = dir.resolve("user")
        if (file.exists()) return B64.decode(file.readText().trim())
        val handle = ByteArray(32).also { RANDOM.nextBytes(it) }
        dir.createDirectories()
        write(file, B64E.encodeToString(handle))
        return handle
    }

    fun all(): List<Passkey> =
        if (!credentials.exists()) {
            emptyList()
        } else {
            runCatching { json.decodeFromString(ListSerializer(Passkey.serializer()), credentials.readText()) }
                .getOrDefault(emptyList())
        }

    fun get(id: String): Passkey? = all().firstOrNull { it.id == id }

    @Synchronized
    fun add(passkey: Passkey) {
        require(get(passkey.id) == null) { "this passkey is enrolled already" }
        save(all() + passkey)
    }

    /** After a sign-in: the counter the authenticator reported, and when. */
    @Synchronized
    fun used(
        id: String,
        counter: Long,
    ) {
        save(all().map { if (it.id == id) it.copy(counter = counter, lastUsed = now()) else it })
    }

    /**
     * Removes the passkey whose id is [id] or starts with it (at least 8 characters), and ends the
     * sessions it signed in; null when none or several fit.
     */
    @Synchronized
    fun remove(id: String): Passkey? {
        val wanted = id.trim()
        if (wanted.length < 8) return null
        val found = all().filter { it.id == wanted || it.id.startsWith(wanted) }
        val passkey = found.singleOrNull() ?: return null
        save(all().filterNot { it.id == passkey.id })
        endSessions(passkey.id)
        return passkey
    }

    /** A link's code that enrolls one passkey named [name], once, within ten minutes. */
    @Synchronized
    fun enrollCode(name: String): String {
        val code = secret()
        dir.createDirectories()
        write(
            dir.resolve("enroll-" + Tokens.sha256(code)),
            clock.instant().plus(ENROLL_TTL).toString() + "\n" + name.replace('\n', ' ').trim().take(60),
        )
        return code
    }

    /** The name an enrollment [code] was made for while it is valid; null for a wrong, used or old one. */
    @Synchronized
    fun enrollment(code: String): String? {
        if (code.isBlank() || code.length > 200) return null
        val file = dir.resolve("enroll-" + Tokens.sha256(code))
        if (!file.exists()) return null
        val lines = file.readText().lines()
        val until = runCatching { Instant.parse(lines.first().trim()) }.getOrNull()
        if (until == null || !until.isAfter(clock.instant())) {
            file.deleteIfExists()
            return null
        }
        return lines.getOrElse(1) { "" }.trim()
    }

    /** Spends an enrollment code once its passkey is stored. */
    @Synchronized
    fun spend(code: String) {
        if (code.isNotBlank() && code.length <= 200) dir.resolve("enroll-" + Tokens.sha256(code)).deleteIfExists()
    }

    /** A new session for [passkey]: the token for the browser's cookie. */
    @Synchronized
    fun startSession(
        passkey: Passkey,
        agent: String = "",
    ): String {
        val token = secret()
        sessions.createDirectories()
        val now = now()
        write(
            sessions.resolve(Tokens.sha256(token)),
            json.encodeToString(
                OwnerSessionRecord.serializer(),
                OwnerSessionRecord("", passkey.id, passkey.name, now, now, agent.take(80)),
            ),
        )
        return token
    }

    /**
     * The session whose cookie holds [token], while it lives: [MAX_AGE] from its sign-in and
     * [IDLE] since its last request. Notes its use at most once a minute.
     */
    @Synchronized
    fun session(token: String?): OwnerSessionRecord? {
        if (token.isNullOrBlank() || token.length > 200) return null
        val file = sessions.resolve(Tokens.sha256(token))
        if (!file.exists()) return null
        val record = runCatching { json.decodeFromString(OwnerSessionRecord.serializer(), file.readText()) }.getOrNull()
        val now = clock.instant()
        val created = record?.let { runCatching { Instant.parse(it.created) }.getOrNull() }
        val last = record?.let { runCatching { Instant.parse(it.lastUsed) }.getOrNull() }
        if (record == null ||
            created == null ||
            last == null ||
            Duration.between(created, now) > MAX_AGE ||
            Duration.between(last, now) > IDLE ||
            get(record.passkey) == null
        ) {
            file.deleteIfExists()
            return null
        }
        val seen =
            if (Duration.between(last, now) >= Duration.ofMinutes(1)) {
                record
                    .copy(
                        lastUsed = now.toString(),
                    ).also { write(file, json.encodeToString(OwnerSessionRecord.serializer(), it)) }
            } else {
                record
            }
        return seen.copy(id = file.name.take(12))
    }

    /** Every live session, newest first. */
    fun sessions(): List<OwnerSessionRecord> {
        if (!sessions.exists()) return emptyList()
        val now = clock.instant()
        return sessions
            .listDirectoryEntries()
            .filter { !it.name.startsWith(".") }
            .mapNotNull { f ->
                runCatching {
                    json.decodeFromString(OwnerSessionRecord.serializer(), f.readText())
                }.getOrNull()?.copy(id = f.name.take(12))
            }.filter { s ->
                Duration.between(Instant.parse(s.created), now) <= MAX_AGE &&
                    Duration.between(Instant.parse(s.lastUsed), now) <= IDLE
            }.sortedByDescending { it.created }
    }

    /** Ends the session whose cookie holds [token]. */
    @Synchronized
    fun endSession(token: String) {
        if (token.isNotBlank() && token.length <= 200) sessions.resolve(Tokens.sha256(token)).deleteIfExists()
    }

    /** Ends the session listed as [id] (the start of its hash); false when none or several fit. */
    @Synchronized
    fun endSessionById(id: String): Boolean {
        if (!Regex("^[0-9a-f]{12}$").matches(id) || !sessions.exists()) return false
        val found = sessions.listDirectoryEntries().filter { it.name.startsWith(id) }
        return found.singleOrNull()?.deleteIfExists() == true
    }

    /** Ends every session, or those of [passkey]; how many. */
    @Synchronized
    fun endSessions(passkey: String? = null): Int {
        if (!sessions.exists()) return 0
        var ended = 0
        for (f in sessions.listDirectoryEntries().filter { !it.name.startsWith(".") }) {
            val record =
                runCatching {
                    json.decodeFromString(
                        OwnerSessionRecord.serializer(),
                        f.readText(),
                    )
                }.getOrNull()
            if (passkey == null || record == null || record.passkey == passkey) {
                if (f.deleteIfExists()) ended++
            }
        }
        return ended
    }

    private fun save(list: List<Passkey>) {
        dir.createDirectories()
        write(credentials, json.encodeToString(ListSerializer(Passkey.serializer()), list))
    }

    private fun write(
        file: Path,
        text: String,
    ) {
        val tmp = file.resolveSibling(".${file.name}.tmp")
        tmp.writeText(text)
        Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
    }

    private fun now() = clock.instant().toString()

    companion object {
        /** How long a session lives from its sign-in, and without a request. */
        val MAX_AGE: Duration = Duration.ofDays(14)
        val IDLE: Duration = Duration.ofDays(3)
        val ENROLL_TTL: Duration = Duration.ofMinutes(10)

        private val RANDOM = SecureRandom()
        private val B64 = Base64.getUrlDecoder()
        private val B64E = Base64.getUrlEncoder().withoutPadding()

        /** The passkeys of the instance whose vault is [vault] and whose data folder is [data]. */
        fun of(
            vault: Path,
            clock: Clock = Clock.systemUTC(),
            data: Path? = DataDir.locate(),
        ) = Passkeys(DataDir.state(vault, data), clock)

        private fun secret(): String = B64E.encodeToString(ByteArray(32).also { RANDOM.nextBytes(it) })
    }
}
