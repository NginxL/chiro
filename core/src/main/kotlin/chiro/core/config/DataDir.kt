package chiro.core.config

import chiro.core.backup.Mounts
import chiro.core.vault.CacheDir
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.concurrent.ConcurrentHashMap
import kotlin.io.path.createDirectories
import kotlin.io.path.deleteIfExists
import kotlin.io.path.exists
import kotlin.io.path.isDirectory
import kotlin.io.path.isRegularFile
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.io.path.readText
import kotlin.io.path.writeText

/**
 * chiro's data folder: what belongs to this server and not to the archive. That is the
 * settings that name places on it, the known-secrets list, the keys and passwords set in the web app
 * (both encrypted with the master key, which is never here), who may sign in (passkeys, sessions,
 * the client CLI's keys), the setup's progress, the backups' status, and chiro's working folders
 * there (mirrors, imports, restic's cache, test restores). There is one per instance, and it is
 * never in backups.
 *
 * It is `CHIRO_DATA`, else `/data` when chiro can write it. A run without one (the CLI on a laptop,
 * a server started from Gradle, the tests) keeps this instance's own files in the vault's
 * `.chiro/`, as in earlier versions; its working folders then go elsewhere, each as its user says.
 */
object DataDir {
    const val VARIABLE = "CHIRO_DATA"
    const val DEFAULT = "/data"

    const val SETTINGS = "settings.json"
    const val AI_USAGE = "ai-usage.json"
    const val PASSKEYS = "passkeys"
    const val SESSIONS = "sessions"
    const val CLI_KEYS = "cli-keys"
    const val SETUP = "setup.json"
    const val BACKUP = "backup.json"

    /** How the mail accounts stand: what chiro has read of each folder, and the mails it has taken. */
    const val MAIL = "mail.json"

    /** Where a mail's files wait while chiro reads them; emptied at every start. */
    const val MAIL_STAGING = "mail"
    const val SECRETS = "known-secrets.age"

    /** The keys and passwords set in the web app, encrypted with the master key. */
    const val STORED_SECRETS = "secrets.age"
    const val MIRRORS = "mirrors"
    const val IMPORTS = "imports"
    const val CACHE_FOR_RESTIC = "restic-cache"
    const val RESTORE_CHECK = "restore-check"

    /** The backup settings' file before `settings.json`, which `BackupSettingsStore` folds in. */
    private const val OLD_SETTINGS = "backup-settings.json"

    /** Left in `.chiro/` by paired browsers before passkeys; nothing reads it. */
    private const val DEVICES = "devices"

    private const val CREDENTIALS = "credentials.json"
    private const val USER = "user"

    private val logger = System.getLogger("chiro.data")
    private val json = Json

    /** The vaults and data folders whose move has run in this process. */
    private val moved = ConcurrentHashMap.newKeySet<Pair<Path, Path>>()

    /**
     * The data folder: `CHIRO_DATA` (made when missing), else [default], when it is a folder chiro
     * can write and no part of the container's own layer ([inLayer]); null for a run without one.
     * The image has an empty `/data`: unmounted, what chiro kept there would go with the container.
     */
    fun locate(
        env: Map<String, String> = System.getenv(),
        default: Path = Path.of(DEFAULT),
        inLayer: (Path) -> Boolean = { Mounts.inContainerLayer(it) },
    ): Path? {
        val named = env[VARIABLE]?.trim()?.ifEmpty { null }
        val dir = named?.let { Path.of(it) } ?: default
        if (named != null) runCatching { dir.createDirectories() }
        return dir.takeIf { usable(it) && !inLayer(it) }
    }

    /** The folder the data folder would be: `CHIRO_DATA`, else `/data`; for messages about it. */
    fun named(env: Map<String, String> = System.getenv()): Path =
        Path.of(
            env[VARIABLE]?.trim()?.ifEmpty { null } ?: DEFAULT,
        )

    private fun usable(dir: Path): Boolean = Files.isDirectory(dir) && Files.isWritable(dir)

    /**
     * Where this instance's own files go: [data], else the vault's `.chiro/` for a run without one.
     * The first time in a process, it moves what an older chiro left in `.chiro/` into [data].
     */
    fun state(
        vault: Path,
        data: Path? = locate(),
    ): Path {
        if (data == null) return vault.resolve(CacheDir.NAME)
        val key = vault.toAbsolutePath().normalize() to data.toAbsolutePath().normalize()
        if (key !in moved) {
            synchronized(this) {
                if (key !in moved) {
                    try {
                        migrate(vault, data)
                        moved += key
                    } catch (e: Exception) {
                        // What moved is in the data folder; the rest moves at the next try.
                        logger.log(
                            System.Logger.Level.ERROR,
                            "Data folder: moving chiro's files from ${vault.resolve(CacheDir.NAME)} " +
                                "into $data broke off: ${e.message}",
                        )
                    }
                }
            }
        }
        return data
    }

    /** Makes [dir], the data folder or, for a run without one, the vault's `.chiro/` with its cache tag. */
    fun ensure(dir: Path): Path {
        val cache = dir.fileName?.toString() == CacheDir.NAME
        return if (cache) CacheDir.ensure(dir) else dir.createDirectories()
    }

    /** What [migrate] did: what it moved or removed, and what it had to leave where it was. */
    data class Moved(
        val moved: List<String> = emptyList(),
        val kept: List<String> = emptyList(),
    )

    /**
     * Moves the files an older chiro kept in the vault's `.chiro/` into [data]: the
     * passkeys, sessions and CLI keys, `setup.json`, `backup.json` and the backup settings, and
     * removes `.chiro/devices/`. Each file is copied under a temporary name, renamed into place,
     * and only then deleted, so a move that breaks off goes on at the next start. No passkey and no
     * session is lost: where both places hold one, the data folder's wins, and two sets of passkeys
     * with different user handles stay apart, with a warning.
     */
    fun migrate(
        vault: Path,
        data: Path,
    ): Moved {
        val cache = vault.resolve(CacheDir.NAME)
        if (!cache.isDirectory() || same(cache, data)) return Moved()
        val moved = mutableListOf<String>()
        val kept = mutableListOf<String>()
        for (name in listOf(SESSIONS, CLI_KEYS)) {
            if (folder(cache.resolve(name), data.resolve(name))) moved += "$name/"
        }
        passkeys(cache.resolve(PASSKEYS), data.resolve(PASSKEYS), moved, kept)
        for (name in listOf(SETUP, BACKUP, SETTINGS, OLD_SETTINGS)) {
            val from = cache.resolve(name)
            if (!from.isRegularFile()) continue
            val to = data.resolve(name)
            if (to.exists()) {
                from.deleteIfExists()
                moved += "$name (the data folder's kept)"
            } else {
                move(from, to)
                moved += name
            }
        }
        cache.resolve(DEVICES).takeIf { it.isDirectory() }?.let {
            it.toFile().deleteRecursively()
            moved += "$DEVICES/ (removed)"
        }
        if (moved.isNotEmpty()) {
            logger.log(
                System.Logger.Level.INFO,
                "Data folder: moved ${moved.joinToString()} from $cache into $data",
            )
        }
        kept.forEach { logger.log(System.Logger.Level.WARNING, "Data folder: $it") }
        return Moved(moved, kept)
    }

    /** Moves every file of [from] that [to] lacks; the others, and temporary files, are deleted. */
    private fun folder(
        from: Path,
        to: Path,
    ): Boolean {
        if (!from.isDirectory()) return false
        for (file in from.listDirectoryEntries()) {
            when {
                !file.isRegularFile() -> continue
                file.name.startsWith(".") || to.resolve(file.name).exists() -> file.deleteIfExists()
                else -> move(file, to.resolve(file.name))
            }
        }
        to.createDirectories()
        runCatching { Files.delete(from) }
        return true
    }

    /**
     * The owner's passkeys: moved when [to] has none; merged by credential id when both hold some
     * for the same user handle; left where they are, with a warning, when the handles differ, since
     * a passkey answers for the handle it was made with.
     */
    private fun passkeys(
        from: Path,
        to: Path,
        moved: MutableList<String>,
        kept: MutableList<String>,
    ) {
        if (!from.isDirectory()) return
        val fromUser = text(from.resolve(USER))
        val toUser = text(to.resolve(USER))
        if (fromUser != null && toUser != null && fromUser != toUser) {
            kept += "$from holds passkeys for another owner than $to; it stays there, is not read, and " +
                "those passkeys no longer sign in"
            return
        }
        val fromKeys = from.resolve(CREDENTIALS)
        val toKeys = to.resolve(CREDENTIALS)
        if (fromKeys.isRegularFile() && toKeys.isRegularFile()) {
            val merged = merge(toKeys.readText(), fromKeys.readText())
            if (merged == null) {
                kept += "$fromKeys or $toKeys cannot be read; $from stays there and is not read"
                return
            }
            val temp = toKeys.resolveSibling(".$CREDENTIALS.moving")
            temp.writeText(merged)
            Files.move(temp, toKeys, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            fromKeys.deleteIfExists()
        }
        folder(from, to)
        moved += "$PASSKEYS/"
    }

    /** [into]'s passkeys and those of [from] it lacks, by credential id; null when one cannot be read. */
    private fun merge(
        into: String,
        from: String,
    ): String? {
        fun read(text: String): List<JsonObject>? =
            runCatching { json.parseToJsonElement(text).jsonArray.map { it as JsonObject } }.getOrNull()
        val target = read(into) ?: return null
        val source = read(from) ?: return null

        fun id(o: JsonObject): String? = runCatching { o["id"]?.jsonPrimitive?.content }.getOrNull()
        val known = target.mapNotNull(::id).toSet()
        return json.encodeToString(JsonArray.serializer(), JsonArray(target + source.filter { id(it) !in known }))
    }

    /** Copies [from] under a temporary name beside [to], renames it into place, then deletes [from]. */
    private fun move(
        from: Path,
        to: Path,
    ) {
        to.parent?.createDirectories()
        val temp = to.resolveSibling(".${to.fileName}.moving")
        Files.copy(from, temp, StandardCopyOption.REPLACE_EXISTING)
        Files.move(temp, to, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        Files.delete(from)
    }

    private fun text(file: Path): String? =
        file
            .takeIf {
                it.isRegularFile()
            }?.let { runCatching { it.readText().trim() }.getOrNull() }

    private fun same(
        a: Path,
        b: Path,
    ): Boolean =
        runCatching { Files.isSameFile(a, b) }.getOrDefault(
            a.toAbsolutePath().normalize() == b.toAbsolutePath().normalize(),
        )
}
