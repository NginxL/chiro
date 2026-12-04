package chiro.core.config

import chiro.core.knownsecrets.Age
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermissions
import java.time.Clock
import java.time.Instant
import kotlin.io.path.exists
import kotlin.io.path.getLastModifiedTime
import kotlin.io.path.readBytes
import kotlin.io.path.writeBytes

/** Where a secret's value comes from. */
enum class SecretSource {
    /** `NAME` or `NAME_FILE` in chiro's environment, which always wins. */
    ENVIRONMENT,

    /** Set in the web app, kept in the data folder's `secrets.age`. */
    APP,
}

/** A secret as the app may show it: where it comes from and when it changed, never its value. */
data class SecretState(
    val name: String,
    /** Null while nothing sets it. */
    val source: SecretSource? = null,
    /** `NAME` or `NAME_FILE`, for one from the environment. */
    val via: String? = null,
    /** When it was last set, for one from the web app. */
    val changed: Instant? = null,
    /** Why the environment's variable cannot be used: both forms set, a file that cannot be read. */
    val problem: String? = null,
    /** The web app holds a value for it too, which waits until the environment no longer sets it. */
    val shadowed: Boolean = false,
) {
    /** Whether a value is there to use. */
    val set: Boolean get() = source != null && problem == null
}

/** One value in `secrets.age`. It never prints. */
@Serializable
data class StoredSecret(
    val value: String,
    /** When it was set, as an ISO instant. */
    val changed: String,
) {
    val changedAt: Instant get() = runCatching { Instant.parse(changed) }.getOrDefault(Instant.EPOCH)

    override fun toString() = "StoredSecret(***, $changed)"
}

/** The names a secret may have, and which of them the web app may store. */
object SecretNames {
    /** chiro's master key: in the environment only, never stored. */
    const val MASTER_KEY = "CHIRO_SECRETS_KEY"

    /** An rclone remote's variable, `RCLONE_CONFIG_<REMOTE>_<OPTION>`: its type, or one of its options. */
    private val RCLONE = Regex("RCLONE_CONFIG_[A-Z0-9][A-Z0-9_]*_[A-Z0-9][A-Z0-9_]*")

    /** The most a name may have, an rclone variable's too. */
    private const val LONGEST_NAME = 160

    /** The most a value may hold, in UTF-8: a token or a service account's JSON fits many times over. */
    const val LONGEST_VALUE = 64 * 1024

    /**
     * Whether the web app may store [name]: every secret but the master key, by its fixed name or
     * its pattern, and an rclone remote's variables, which define the remote.
     */
    fun storable(name: String): Boolean =
        name.length <= LONGEST_NAME &&
            name != MASTER_KEY &&
            !name.endsWith("_FILE") &&
            (Environment.isSecret(name) || RCLONE.matches(name))

    /** A mail account's password: `CHIRO_MAIL_<ID>_PASSWORD`, the id in capitals with `_` for `-`. */
    fun mailPassword(id: String): String = "CHIRO_MAIL_${id.uppercase().replace('-', '_')}_PASSWORD"

    /** Why [value] cannot be stored, as a sentence without it; null when it can. */
    fun valueProblem(value: String): String? =
        when {
            value.isBlank() -> "A value is needed; to remove one, clear it."
            '\u0000' in value -> "The value holds a NUL character, which no variable can."
            value.toByteArray(Charsets.UTF_8).size > LONGEST_VALUE -> "The value is longer than 64 KiB."
            else -> null
        }
}

/**
 * chiro's master key: `CHIRO_SECRETS_KEY`, or the file `CHIRO_SECRETS_KEY_FILE` names, an age
 * identity. It encrypts the known-secrets list and the keys and passwords set in the web app. It
 * lives in the environment only: never in the data folder beside the files it opens, never in the
 * vault, which every backup and mirror carries.
 */
sealed interface MasterKey {
    /** An age identity that chiro can use. It never prints. */
    class Usable(
        val identity: String,
    ) : MasterKey {
        val recipient: String = Age.recipientOf(identity)

        override fun toString() = "MasterKey($recipient)"
    }

    data object Missing : MasterKey

    /** Set, but not usable: both forms, a file that cannot be read, or not an age identity. */
    data class Broken(
        val why: String,
    ) : MasterKey

    companion object {
        fun of(env: Environment): MasterKey {
            env.problems[SecretNames.MASTER_KEY]?.let { return Broken(it) }
            val text = env[SecretNames.MASTER_KEY] ?: return Missing
            return try {
                Usable(Age.identityIn(text))
            } catch (e: Exception) {
                Broken("${env.via(SecretNames.MASTER_KEY)} is not an age key (AGE-SECRET-KEY-1…)")
            }
        }
    }
}

/** The web app's values cannot be used or changed now; the message says what to do, never a value. */
class SecretsUnavailable(
    message: String,
) : IllegalStateException(message)

/**
 * The keys and passwords set in the web app: `secrets.age` in chiro's data folder, an age file
 * encrypted to the master key, owner-only, replaced in one step. It opens with the `age` tool too
 * (`age -d -i key.txt secrets.age`). Inside is JSON, `{"v":1,"secrets":{"NAME":{"value":…,"changed":…}}}`.
 */
class SecretStore(
    val file: Path,
) {
    @Serializable
    private data class Content(
        val v: Int = VERSION,
        val secrets: Map<String, StoredSecret> = emptyMap(),
    )

    fun exists(): Boolean = file.exists()

    /** The file's stamp, to read it again only when it changed; null while there is none. */
    internal fun stamp(): Pair<Long, Long>? =
        if (file.exists()) file.getLastModifiedTime().toMillis() to Files.size(file) else null

    /** The values, by name; none while the file does not exist. Throws [SecretsUnavailable] when it cannot be read. */
    fun read(key: MasterKey.Usable): Map<String, StoredSecret> {
        if (!file.exists()) return emptyMap()
        val plain =
            try {
                Age.decrypt(file.readBytes(), key.identity)
            } catch (e: Exception) {
                throw SecretsUnavailable(
                    "$file cannot be opened with ${SecretNames.MASTER_KEY}: it was made with another key, or is " +
                        "damaged. Put back the key it was made with and restart chiro. If that key is lost, so are " +
                        "the values: move the file aside, restart chiro, and set them again. Until then, none of " +
                        "them is used",
                )
            }
        val content =
            try {
                json.decodeFromString(Content.serializer(), plain.toString(Charsets.UTF_8))
            } catch (e: Exception) {
                throw SecretsUnavailable("$file opens, but does not hold what chiro writes there; none of it is used")
            }
        if (content.v > VERSION) {
            throw SecretsUnavailable("$file was written by a newer chiro; none of it is used until chiro is updated")
        }
        return content.secrets
    }

    /** Writes [secrets], encrypted, owner-only, replacing the file in one step. */
    fun write(
        key: MasterKey.Usable,
        secrets: Map<String, StoredSecret>,
    ) {
        val plain = json.encodeToString(Content.serializer(), Content(VERSION, secrets.toSortedMap()))
        val cipher = Age.encrypt(plain.toByteArray(Charsets.UTF_8), key.recipient)
        file.toAbsolutePath().parent?.let { Files.createDirectories(it) }
        val tmp = file.resolveSibling(".${file.fileName}.tmp")
        Files.deleteIfExists(tmp)
        try {
            Files.createFile(tmp, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")))
        } catch (_: UnsupportedOperationException) {
            Files.createFile(tmp)
        }
        tmp.writeBytes(cipher)
        Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
    }

    companion object {
        const val VERSION = 1
        private val json =
            Json {
                ignoreUnknownKeys = true
                encodeDefaults = true
            }
    }
}

/** How the web app's store stands, for the pages: whether values can be set, and what to do when not. */
data class StoreStatus(
    /** [READY], [NO_KEY], [LOCKED] or [NO_DATA_FOLDER]. */
    val state: String,
    /** What to do, as sentences; null when it is ready. */
    val message: String? = null,
    /** The file, for the Server page; null without a data folder. */
    val file: Path? = null,
) {
    val ready: Boolean get() = state == READY

    companion object {
        const val READY = "ready"
        const val NO_KEY = "no_key"
        const val LOCKED = "locked"
        const val NO_DATA_FOLDER = "no_data_folder"
    }
}

/** What [SecretResolver.set] did: `set` where none was stored, `replaced` where one was. */
enum class SecretChange(
    val wire: String,
) {
    SET("set"),
    REPLACED("replaced"),
    CLEARED("cleared"),
}

/**
 * The one place a secret is looked up by name. The environment comes first, as `NAME` or
 * `NAME_FILE`; a name it does not set takes the web app's value, from `secrets.age` in the data
 * folder. Fail closed: without a usable master key, or with a store it does not open, no value of
 * the store is used, not one, and nothing is written to it.
 */
class SecretResolver(
    /** The process's environment, read once. */
    val env: Environment,
    /** The web app's store; null for a run without a data folder. */
    val store: SecretStore?,
    private val clock: Clock = Clock.systemUTC(),
) {
    val key: MasterKey = MasterKey.of(env)

    private var stamp: Pair<Long, Long>? = null
    private var cached: Map<String, StoredSecret> = emptyMap()
    private var failure: String? = null

    /** The values the store holds, by name; none when it cannot be read ([status] says why). */
    @Synchronized
    fun stored(): Map<String, StoredSecret> {
        val s = store ?: return emptyMap()
        val k = key as? MasterKey.Usable ?: return emptyMap()
        val now = s.stamp()
        if (now != null && now == stamp) return cached
        stamp = now
        return try {
            s.read(k).also {
                cached = it
                failure = null
            }
        } catch (e: SecretsUnavailable) {
            cached = emptyMap()
            failure = e.message
            emptyMap()
        }
    }

    /** Whether values can be set in the app, and what to do when they cannot. */
    fun status(): StoreStatus {
        val s = store ?: return StoreStatus(StoreStatus.NO_DATA_FOLDER, NO_DATA_FOLDER)
        return when (val k = key) {
            is MasterKey.Missing ->
                if (s.exists()) {
                    StoreStatus(
                        StoreStatus.LOCKED,
                        "${s.file} holds keys and passwords that need chiro's master key, " +
                            "${SecretNames.MASTER_KEY}, which is not set. Put back the key it was made with and " +
                            "restart chiro. Until then, none of them is used.",
                        s.file,
                    )
                } else {
                    StoreStatus(StoreStatus.NO_KEY, NO_KEY, s.file)
                }
            is MasterKey.Broken ->
                StoreStatus(
                    StoreStatus.LOCKED,
                    "Chiro's master key cannot be used: ${k.why}. Until it is fixed, no key or password set in the " +
                        "web app is used, and none can be set.",
                    s.file,
                )
            is MasterKey.Usable -> {
                stored()
                failure?.let { StoreStatus(StoreStatus.LOCKED, "$it.", s.file) }
                    ?: StoreStatus(StoreStatus.READY, null, s.file)
            }
        }
    }

    /** The process's environment with the web app's values read in, for code that takes an [Environment]. */
    fun environment(): Environment = env.withStored(stored())

    /** The value of the secret [name] in use; null when nothing sets it or it cannot be used. */
    fun value(name: String): String? = environment()[name]

    /** Where the secret [name] stands; never its value. */
    fun state(name: String): SecretState = environment().state(name)

    /** Every value in use that may be stored, for masking what a tool or a service says. */
    fun values(): List<String> =
        environment()
            .let { e -> e.asMap.filterKeys { SecretNames.storable(it) || it == SecretNames.MASTER_KEY } }
            .values
            .filter { it.isNotBlank() }

    /**
     * Stores [value] for [name]: [SecretChange.SET] where none was, [SecretChange.REPLACED] where one
     * was. Throws [IllegalArgumentException] for a name that may not be stored or a value that
     * cannot be, and [SecretsUnavailable] while the store cannot be read or written.
     */
    @Synchronized
    fun set(
        name: String,
        value: String,
    ): SecretChange {
        require(SecretNames.storable(name)) { "$name is not a secret chiro keeps in the web app." }
        val clean = value.trimEnd('\n', '\r')
        SecretNames.valueProblem(clean)?.let { throw IllegalArgumentException(it) }
        val (s, k) = writable()
        val now = stored()
        val change = if (name in now) SecretChange.REPLACED else SecretChange.SET
        saved(s, k, now + (name to StoredSecret(clean, clock.instant().toString())))
        return change
    }

    /** Removes the web app's value for [name]; false when it held none. */
    @Synchronized
    fun clear(name: String): Boolean {
        val (s, k) = writable()
        val now = stored()
        if (name !in now) return false
        saved(s, k, now - name)
        return true
    }

    /** Writes [secrets] and keeps them as read: a change within the file's time stamp's resolution counts too. */
    private fun saved(
        s: SecretStore,
        k: MasterKey.Usable,
        secrets: Map<String, StoredSecret>,
    ) {
        s.write(k, secrets)
        cached = secrets
        stamp = s.stamp()
        failure = null
    }

    /** The store and the key, when values can be written; [SecretsUnavailable] with what to do otherwise. */
    private fun writable(): Pair<SecretStore, MasterKey.Usable> {
        val status = status()
        if (!status.ready) throw SecretsUnavailable(status.message ?: "Keys and passwords cannot be set here now.")
        return store!! to (key as MasterKey.Usable)
    }

    companion object {
        const val NO_DATA_FOLDER =
            "This chiro has no data folder, so keys and passwords come from its environment only. Mount one at " +
                "/data (or set CHIRO_DATA) to set them in the web app."

        const val NO_KEY =
            "To set keys and passwords in the web app, give chiro a master key: beside compose.yaml, run " +
                "docker compose exec -T chiro chiro keygen >> .env, then docker compose up -d. Keep a copy of " +
                "the key offline: the values set here cannot be read without it."

        /**
         * The resolver of this process: its environment, and `secrets.age` in its data folder, if it
         * has one.
         */
        fun fromEnvironment(
            env: Environment = Environment.current,
            data: Path? = DataDir.locate(env.asMap),
        ): SecretResolver = SecretResolver(env, data?.resolve(DataDir.STORED_SECRETS)?.let(::SecretStore))

        /** This process's resolver, made once. */
        val current: SecretResolver by lazy { fromEnvironment() }
    }
}
