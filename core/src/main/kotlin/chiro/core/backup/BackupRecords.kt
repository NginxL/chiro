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

/** `backup.json` since several targets: one [BackupRecord] per target, by the target's id. */
@Serializable
private data class RecordsFile(
    val targets: Map<String, BackupRecord> = emptyMap(),
)

/**
 * How each target's backups stand, in one file that every target's schedule
 * writes its own part of. With one target, the file held one record; [adopt] gives it to the target
 * its repository became.
 */
class BackupRecords(
    val file: Path,
) {
    private val json =
        Json {
            ignoreUnknownKeys = true
            encodeDefaults = false
            explicitNulls = false
        }

    private fun read(): RecordsFile {
        val obj =
            file
                .takeIf { it.exists() }
                ?.let { runCatching { json.parseToJsonElement(it.readText()) as? JsonObject }.getOrNull() }
                ?: return RecordsFile()
        if ("targets" !in obj) return RecordsFile()
        return runCatching { json.decodeFromJsonElement(RecordsFile.serializer(), obj) }.getOrNull() ?: RecordsFile()
    }

    private fun write(records: RecordsFile) {
        DataDir.ensure(file.parent)
        val temp = file.resolveSibling(".${file.fileName}.tmp")
        temp.writeText(json.encodeToString(RecordsFile.serializer(), records))
        Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
    }

    @Synchronized
    fun get(id: String): BackupRecord = read().targets[id] ?: BackupRecord()

    @Synchronized
    fun update(
        id: String,
        change: (BackupRecord) -> BackupRecord,
    ): BackupRecord {
        val all = read()
        val next = change(all.targets[id] ?: BackupRecord())
        write(all.copy(targets = all.targets + (id to next)))
        return next
    }

    /** Forgets a target's status: it was removed, or now names another repository. */
    @Synchronized
    fun remove(id: String) {
        val all = read()
        if (id in all.targets) write(all.copy(targets = all.targets - id))
    }

    /**
     * The one record of a `backup.json` from the time of one target becomes [id]'s, once; false when the
     * file is not of that kind.
     */
    @Synchronized
    fun adopt(id: String): Boolean {
        val obj =
            file
                .takeIf { it.exists() }
                ?.let { runCatching { json.parseToJsonElement(it.readText()) as? JsonObject }.getOrNull() }
                ?: return false
        if ("targets" in obj || obj.isEmpty()) return false
        val record =
            runCatching { json.decodeFromJsonElement(BackupRecord.serializer(), obj) }.getOrNull() ?: BackupRecord()
        write(RecordsFile(mapOf(id to record)))
        return true
    }

    companion object {
        /** `backup.json` in chiro's data folder, else in the vault's `.chiro/` for a run without one. */
        fun of(vault: Path): BackupRecords = BackupRecords(DataDir.state(vault).resolve(DataDir.BACKUP))
    }
}
