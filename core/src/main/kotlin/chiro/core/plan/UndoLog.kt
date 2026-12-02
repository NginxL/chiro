package chiro.core.plan

import kotlinx.serialization.Serializable
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.time.Clock
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.io.path.readLines

/** One applied plan with what undoes it (undo log). */
@Serializable
data class UndoRecord(
    val v: Int = 0,
    val ts: String,
    val plan: String,
    val by: String,
    val ops: List<Op>,
    /** In the order they must run to undo the plan. */
    val inverse: List<Op>,
    val before: Map<String, String>,
)

/** `01 Chiro/undo/YYYY-MM.jsonl`: append-only, one record per applied plan. */
class UndoLog(
    private val dir: Path,
    private val clock: Clock = Clock.systemUTC(),
) {
    @Synchronized
    fun append(record: UndoRecord) {
        dir.createDirectories()
        val file = dir.resolve("${MONTH.format(clock.instant())}.jsonl")
        val line = planJson.encodeToString(UndoRecord.serializer(), record) + "\n"
        Files.writeString(file, line, StandardOpenOption.CREATE, StandardOpenOption.APPEND, StandardOpenOption.WRITE)
    }

    fun find(planId: String): UndoRecord? = all().lastOrNull { it.plan == planId }

    fun all(): List<UndoRecord> =
        if (!dir.exists()) {
            emptyList()
        } else {
            dir.listDirectoryEntries("*.jsonl").sortedBy { it.name }.flatMap { file ->
                file.readLines().filter { it.isNotBlank() }.mapNotNull {
                    runCatching { planJson.decodeFromString(UndoRecord.serializer(), it) }.getOrNull()
                }
            }
        }

    companion object {
        private val MONTH = DateTimeFormatter.ofPattern("yyyy-MM").withZone(ZoneOffset.UTC)
    }
}

/** Plans waiting for review, in `.chiro/plans/` (a cache: a lost plan is the same as an expired one). */
class PlanStore(
    private val dir: Path,
) {
    fun save(plan: Plan) {
        dir.createDirectories()
        dir.resolve("${plan.id}.json").toFile().writeText(planJson.encodeToString(Plan.serializer(), plan))
    }

    fun load(id: String): Plan? =
        dir
            .resolve("$id.json")
            .takeIf {
                it.exists()
            }?.let { planJson.decodeFromString(Plan.serializer(), it.toFile().readText()) }

    fun delete(id: String) {
        dir.resolve("$id.json").toFile().delete()
    }

    fun pending(): List<Plan> =
        if (!dir.exists()) {
            emptyList()
        } else {
            dir.listDirectoryEntries("*.json").mapNotNull {
                runCatching { load(it.name.removeSuffix(".json")) }.getOrNull()
            }
        }
}
