package chiro.core.backup

import chiro.core.config.DataDir
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText

/**
 * When backups run, how long snapshots stay, and how often they are checked: one
 * rhythm for every target.
 */
@Serializable
data class BackupSchedule(
    /** `03:00`, or several. */
    val times: List<String> = listOf("03:00"),
    /** Snapshots kept per span; all null keeps every snapshot. */
    val keepDaily: Int? = 7,
    val keepWeekly: Int? = 5,
    val keepMonthly: Int? = 12,
    val keepYearly: Int? = 5,
    /** Days between test restores and repository checks; 0 turns one off. */
    val restoreDays: Int = 30,
    val checkDays: Int = 7,
) {
    /** What [times] and the counts are wrong in, each as a sentence; empty when they fit. */
    fun problems(): List<String> {
        val problems = mutableListOf<String>()
        runCatching { BackupConfig.parseTimes(times.joinToString(",")) }.onFailure { problems += "time: ${it.message}" }
        val counts = listOfNotNull(keepDaily, keepWeekly, keepMonthly, keepYearly)
        if (counts.any { it < 0 }) problems += "a count of snapshots below 0"
        if (counts.isNotEmpty() && counts.all { it == 0 }) problems += "keeps no snapshot at all"
        if (restoreDays < 0 || checkDays < 0) problems += "days below 0"
        return problems
    }

    /** The counts as restic's `forget` policy; null keeps every snapshot. */
    val keep: BackupConfig.Keep?
        get() =
            if (listOf(keepDaily, keepWeekly, keepMonthly, keepYearly).all { it == null }) {
                null
            } else {
                BackupConfig.Keep(keepDaily ?: 0, keepWeekly ?: 0, keepMonthly ?: 0, keepYearly ?: 0)
            }
}

/**
 * The backups as the owner sets them in the web app: the targets, and one schedule
 * for all of them. Kept in chiro's data folder, not in the vault, since a target names a place on
 * this server.
 */
@Serializable
data class BackupSettings(
    val targets: List<BackupTarget> = emptyList(),
    val schedule: BackupSchedule = BackupSchedule(),
)

/** The `backup` part from the time of one target: one repository. Read once, at start, to move it over. */
@Serializable
private data class SingleRepositorySettings(
    val enabled: Boolean = false,
    val repository: String = "",
    val times: List<String> = listOf("03:00"),
    val keepDaily: Int? = 7,
    val keepWeekly: Int? = 5,
    val keepMonthly: Int? = 12,
    val keepYearly: Int? = 5,
    val restoreDays: Int = 30,
    val checkDays: Int = 7,
) {
    val schedule get() = BackupSchedule(times, keepDaily, keepWeekly, keepMonthly, keepYearly, restoreDays, checkDays)
}

/**
 * Where [BackupSettings] are kept: the `backup` part of `/data/settings.json`, the one
 * file for this server's settings; every other part of it stays as it is. The old
 * `/data/backup-settings.json` is moved into it once, at start, and a part with one
 * repository becomes one target ([migrate]).
 */
class BackupSettingsStore(
    val file: Path,
) {
    private val json =
        Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
            prettyPrint = true
        }

    private fun all(): JsonObject =
        file
            .takeIf { it.exists() }
            ?.let { runCatching { json.parseToJsonElement(it.readText()) as? JsonObject }.getOrNull() }
            ?: JsonObject(emptyMap())

    /** The settings; a part with one repository (an older file) read as its one target. */
    @Synchronized
    fun get(): BackupSettings? = all()[KEY]?.let { read(it).first }

    /** The settings in [element], and when they had one repository, that repository's address. */
    private fun read(element: kotlinx.serialization.json.JsonElement): Pair<BackupSettings?, String?> {
        val obj = element as? JsonObject ?: return null to null
        if ("repository" !in obj && "enabled" !in obj) {
            return runCatching { json.decodeFromJsonElement(BackupSettings.serializer(), obj) }.getOrNull() to null
        }
        val old =
            runCatching { json.decodeFromJsonElement(SingleRepositorySettings.serializer(), obj) }.getOrNull()
                ?: return null to null
        val target = BackupTarget.fromAddress(old.repository, old.enabled)
        return BackupSettings(listOfNotNull(target), old.schedule) to old.repository.trim().ifEmpty { null }
    }

    @Synchronized
    fun save(settings: BackupSettings) {
        val next = JsonObject(all() + (KEY to json.encodeToJsonElement(BackupSettings.serializer(), settings)))
        Files.createDirectories(file.parent)
        val temp = file.resolveSibling(".${file.fileName}.tmp")
        temp.writeText(json.encodeToString(JsonObject.serializer(), next))
        Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
    }

    /**
     * Once, at start: the old `backup-settings.json` beside [file] moves into it (when [file] has no
     * backup settings yet; the old file goes either way), and a `backup` part with one repository
     * becomes one target. Returns what happened, for the log, and the id of the target
     * the one repository became, whose status moves with it.
     */
    @Synchronized
    fun migrate(
        log: (String) -> Unit = {},
        warn: (String) -> Unit = {},
    ): String? {
        val old = file.resolveSibling(OLD)
        if (old.exists()) {
            val text = runCatching { old.readText() }.getOrNull()
            if (all()[KEY] == null && text != null) {
                runCatching { json.parseToJsonElement(text) as JsonObject }.getOrNull()?.let {
                    Files.createDirectories(file.parent)
                    val next = JsonObject(all() + (KEY to it))
                    file.writeText(json.encodeToString(JsonObject.serializer(), next))
                    log("Backups: moved $OLD into ${file.fileName}")
                }
            }
            Files.deleteIfExists(old)
        }
        val part = all()[KEY] ?: return null
        val (settings, address) = read(part)
        if (address == null || settings == null) return null
        save(settings)
        val target = settings.targets.singleOrNull()
        if (target == null) {
            val b2 =
                if (address.trim().startsWith("b2:")) {
                    " (Backblaze B2: an S3 target with its S3 endpoint)"
                } else {
                    ""
                }
            warn("Backups: $address is a kind of target chiro no longer offers; add a target on the Backups page$b2")
        } else {
            log("Backups: ${BackupConfig.display(address)} is now the target '${target.id}'")
        }
        return target?.id
    }

    companion object {
        private const val KEY = "backup"

        /** The older settings file, before `/data/settings.json`. */
        const val OLD = "backup-settings.json"

        /**
         * `settings.json` in chiro's data folder, else in the vault's `.chiro/`, for a run without
         * one.
         */
        fun locate(
            vault: Path,
            data: Path? = DataDir.locate(),
        ): Path = DataDir.state(vault, data).resolve(DataDir.SETTINGS)
    }
}

/** A disk or share mounted into chiro's container, where a repository could go. */
@Serializable
data class BackupPlace(
    val path: String,
    val free: Long,
    val total: Long,
    val writable: Boolean,
)

/**
 * What chiro sees of the server's disks: the folders mounted into its container, from
 * `/proc/self/mountinfo`. A container sees only what was mounted when it started, so a disk is
 * mounted once (a line under `volumes` in compose.override.yaml), and picked here.
 */
object Mounts {
    /** Mount points that are chiro's own or the system's, never a place for backups. */
    private val SYSTEM =
        listOf("/proc", "/sys", "/dev", "/etc", "/run", "/vault", "/data", "/import", "/tmp", "/app", "/opt")

    private val MOUNTINFO = Path.of("/proc/self/mountinfo")

    /** Each line's mount point and file system type; empty where there is no `/proc` (macOS). */
    fun read(
        text: String? = runCatching { MOUNTINFO.takeIf { it.exists() }?.readText() }.getOrNull(),
    ): List<Pair<String, String>> =
        text
            ?.lineSequence()
            ?.mapNotNull { line ->
                val fields = line.split(' ')
                val dash = fields.indexOf("-")
                if (fields.size < 5 || dash < 0 || dash + 1 >= fields.size) return@mapNotNull null
                unescape(fields[4]) to fields[dash + 1]
            }?.toList()
            .orEmpty()

    /**
     * File systems in memory: a folder on one is on no disk. A disk that is not mounted on a NAS
     * whose root lives in RAM leaves its mount point on `rootfs` or a `tmpfs`.
     */
    private val MEMORY = setOf("tmpfs", "ramfs", "rootfs", "devtmpfs")

    /** Mount points a backup could go to, with their free space; none in memory. */
    fun places(mounts: List<Pair<String, String>> = read()): List<BackupPlace> =
        mounts
            .filter { it.second !in MEMORY }
            .map { it.first }
            .filter { point -> point != "/" && SYSTEM.none { point == it || point.startsWith("$it/") } }
            .distinct()
            .sorted()
            .mapNotNull { point ->
                val path = Path.of(point)
                if (!Files.isDirectory(path)) return@mapNotNull null
                val store = runCatching { Files.getFileStore(path) }.getOrNull() ?: return@mapNotNull null
                BackupPlace(point, store.usableSpace, store.totalSpace, Files.isWritable(path))
            }

    /** Whether chiro runs in a container: its root is an overlay (Docker's). */
    fun inContainer(mounts: List<Pair<String, String>> = read()): Boolean =
        mounts.lastOrNull { it.first == "/" }?.second == "overlay"

    /**
     * Whether [path] would lie on the container's own file system: no mount covers it, and the root
     * is an overlay (Docker's). Then a repository there would go with the container; outside a
     * container (no overlay root), the root is a real disk and this is false.
     */
    fun inContainerLayer(
        path: Path,
        mounts: List<Pair<String, String>> = read(),
    ): Boolean {
        if (!inContainer(mounts)) return false
        val target = path.toAbsolutePath().normalize().toString()
        val covering =
            mounts
                .map { it.first }
                .filter { it != "/" && (target == it || target.startsWith("$it/")) }
        return covering.isEmpty()
    }

    /**
     * Why [path] is no place for a repository, or null where it lies on a disk, and where
     * chiro cannot tell (no `/proc`, as on macOS). A folder is on no disk when it would lie on the
     * container's own layer ([inContainerLayer]), or on a file system in memory: there a disk that
     * is not mounted would get the repository in its stead, and it would go with a restart.
     */
    fun notOnDisk(
        path: Path,
        mounts: List<Pair<String, String>> = read(),
    ): String? {
        if (inContainerLayer(path, mounts)) {
            return "$path is on no mounted disk: the repository would live inside the container and go with it. " +
                "Mount a disk there first (a line under volumes in compose.override.yaml), then docker compose up -d"
        }
        val target = path.toAbsolutePath().normalize().toString()
        val covering = mounts.filter { (point, _) -> point == "/" || target == point || target.startsWith("$point/") }
        // The deepest mount point covers it; of several there, mountinfo lists the one on top last.
        val deepest = covering.maxOfOrNull { it.first.length } ?: return null
        val (point, type) = covering.last { it.first.length == deepest }
        if (type !in MEMORY) return null
        return "$path is on no disk: $point lies in the server's memory ($type), as where a disk is not mounted. " +
            "Mount the disk, then restart chiro"
    }

    /** mountinfo escapes spaces and a few others as octal: `\040`. */
    private fun unescape(s: String) =
        Regex("\\\\([0-7]{3})").replace(s) {
            it.groupValues[1]
                .toInt(8)
                .toChar()
                .toString()
        }
}
