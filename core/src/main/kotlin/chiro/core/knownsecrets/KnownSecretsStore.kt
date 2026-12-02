package chiro.core.knownsecrets

import chiro.core.config.DataDir
import chiro.core.config.Environment
import chiro.core.util.Ulid
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermissions
import kotlin.io.path.Path
import kotlin.io.path.exists
import kotlin.io.path.getLastModifiedTime
import kotlin.io.path.readBytes
import kotlin.io.path.readText
import kotlin.io.path.writeBytes

/** The list is configured but cannot be read: wrong key, a damaged file. Nothing is released then. */
class KnownSecretsUnavailable(
    message: String,
    cause: Throwable? = null,
) : IllegalStateException(message, cause)

/**
 * The known-secrets list on disk: an age file outside the vault, encrypted to the
 * server's own key. Only this class sees the plain list; it never writes it unencrypted.
 */
class KnownSecretsStore(
    val file: Path,
    private val identity: String,
) {
    /** The public half of the key, `age1…`: what the file is encrypted to. */
    val recipient: String = Age.recipientOf(identity)

    /** The list, or an empty one while the file does not exist yet. */
    fun load(): KnownSecrets {
        if (!file.exists()) return KnownSecrets.EMPTY
        val plain =
            try {
                Age.decrypt(file.readBytes(), identity)
            } catch (e: Exception) {
                throw KnownSecretsUnavailable(
                    "cannot decrypt $file with the configured key (${e.javaClass.simpleName})",
                    e,
                )
            }
        return try {
            KnownSecrets.parse(plain.toString(Charsets.UTF_8))
        } catch (e: IllegalArgumentException) {
            throw KnownSecretsUnavailable("$file: ${e.message}", e)
        }
    }

    /** Writes [secrets] with a new revision, encrypted, owner-only, replacing the file in one step. */
    fun save(secrets: KnownSecrets): KnownSecrets {
        val saved = KnownSecrets(secrets.entries, Ulid.next())
        val cipher = Age.encrypt(saved.render().toByteArray(Charsets.UTF_8), recipient)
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
        return saved
    }

    companion object {
        /** Where the list lives unless `CHIRO_SECRETS` says otherwise: chiro's data folder in its container. */
        const val DEFAULT_FILE = "/data/known-secrets.age"

        /**
         * The store the environment configures, or null when it configures none: the key from
         * `CHIRO_SECRETS_KEY` (the identity itself, e.g. from the instance's `.env`) or
         * `CHIRO_SECRETS_KEY_FILE` (a key file, e.g. a Docker secret), one of them; the list
         * at `CHIRO_SECRETS`, else `known-secrets.age` in the data folder, else
         * [DEFAULT_FILE]. A key that cannot be read, or both set, throws
         * [KnownSecretsUnavailable]: nothing that needs the list is sent then.
         */
        fun fromEnvironment(
            env: Map<String, String> = System.getenv(),
            file: Path? = null,
            keyFile: Path? = null,
        ): KnownSecretsStore? {
            val e = Environment.of(env)
            val keyText =
                when {
                    keyFile != null -> readKey(keyFile)
                    else -> {
                        e.problems["CHIRO_SECRETS_KEY"]?.let { throw KnownSecretsUnavailable(it) }
                        e["CHIRO_SECRETS_KEY"] ?: return null
                    }
                }
            val identity =
                try {
                    Age.identityIn(keyText).also { Age.recipientOf(it) }
                } catch (e: Exception) {
                    throw KnownSecretsUnavailable(
                        "the known-secrets key is not an age identity (${e.javaClass.simpleName})",
                        e,
                    )
                }
            val path =
                file ?: e["CHIRO_SECRETS"]?.let { Path(it) }
                    ?: DataDir.locate(env)?.resolve(DataDir.SECRETS)
                    ?: Path(DEFAULT_FILE)
            return KnownSecretsStore(path, identity)
        }

        private fun readKey(path: Path): String =
            try {
                path.readText()
            } catch (e: Exception) {
                throw KnownSecretsUnavailable(
                    "cannot read the known-secrets key file $path (${e.javaClass.simpleName})",
                    e,
                )
            }
    }
}

/**
 * The current list for a long-running server: read again whenever the file changes, so
 * `chiro secrets add` takes effect without a restart. Without a store, the list is empty.
 */
open class KnownSecretsSource(
    val store: KnownSecretsStore?,
    /** Why the configured list cannot be used at all (a key that is not one); [current] throws it. */
    private val broken: KnownSecretsUnavailable? = null,
) {
    private var stamp: Pair<Long, Long>? = null
    private var cached: KnownSecrets = KnownSecrets.EMPTY

    val configured: Boolean get() = store != null || broken != null

    /** Throws [KnownSecretsUnavailable] when the list is configured but cannot be read. */
    @Synchronized
    open fun current(): KnownSecrets {
        broken?.let { throw it }
        val s = store ?: return KnownSecrets.EMPTY
        val now = if (s.file.exists()) s.file.getLastModifiedTime().toMillis() to Files.size(s.file) else null
        if (now != null && now == stamp) return cached
        if (now == null) {
            stamp = null
            cached = KnownSecrets.EMPTY
            return cached
        }
        cached = s.load()
        stamp = now
        return cached
    }

    companion object {
        val NONE = KnownSecretsSource(null)

        /**
         * The list the environment configures (see [KnownSecretsStore.fromEnvironment]). A key that
         * cannot be read does not stop chiro: every use of the list fails instead, so nothing that
         * needs it is sent.
         */
        fun fromEnvironment(env: Map<String, String> = System.getenv()): KnownSecretsSource =
            try {
                KnownSecretsSource(KnownSecretsStore.fromEnvironment(env))
            } catch (e: KnownSecretsUnavailable) {
                KnownSecretsSource(null, e)
            }
    }
}
