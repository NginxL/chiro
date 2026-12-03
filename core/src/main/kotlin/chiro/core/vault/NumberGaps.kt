package chiro.core.vault

import chiro.core.init.StarterScheme
import java.nio.file.Path
import java.time.ZoneOffset

/**
 * Free numbers below the highest one in a category (its IDs) or in an area (its categories): left by
 * a folder that was deleted or moved, or never used. Johnny.Decimal allows them, and
 * many never use a number twice, so `chiro doctor` lists them as notices. `x0` and `.00` belong to
 * the folder above and are never a gap. The System area is chiro's and is left out.
 *
 * The starter structure keeps its numbers fixed whatever the setup's answers, so a new vault has
 * free category numbers by design: a business always gets 30-39, and an answer not given leaves
 * its number free for later. A category number the starter scheme defines for any answer is
 * therefore no gap while it is free, unless chiro deleted its folder (its note waits in the trash).
 * An area's `x9` is its catch-all (Sonstiges, Other) and does not count as its highest number, so
 * the numbers below it are no gap either. Free numbers a user leaves elsewhere still show.
 */
object NumberGaps {
    /** The free numbers of one category or area. */
    data class Gap(
        /** The category (for its IDs) or the area (for its categories), vault-relative. */
        val folder: String,
        /** `id` or `category`: the level whose numbers are free. */
        val level: String,
        /** The free numbers, lowest first: `21.03` or `23`. */
        val free: List<String>,
        /** The highest number that is taken. */
        val highest: String,
        /** Free numbers whose folder chiro removed, with the day: its note waits in the trash. */
        val trashed: Map<String, String> = emptyMap(),
    ) {
        /** "free below 21.09: 21.03 (deleted 2026-11-30, its note is in the trash), 21.05-21.07". */
        val message: String
            get() {
                val parts = mutableListOf<String>()
                var run = mutableListOf<String>()

                fun flush() {
                    if (run.isEmpty()) return
                    parts += if (run.size == 1) run.single() else "${run.first()}-${run.last()}"
                    run = mutableListOf()
                }
                var previous: Int? = null
                for (number in free) {
                    val day = trashed[number]
                    val value = number.substringAfterLast('.').toInt()
                    if (day != null) {
                        flush()
                        parts += "$number (deleted $day, its note is in the trash)"
                    } else {
                        if (previous != null && value != previous + 1) flush()
                        run += number
                    }
                    previous = if (day == null) value else null
                }
                flush()
                return "free below $highest: ${parts.joinToString(", ")}"
            }
    }

    /** Every gap in the vault at [root], from its folders on disk; [snapshot] says which numbers wait in the trash. */
    fun of(
        root: Path,
        snapshot: VaultSnapshot,
    ): List<Gap> {
        val folders = JohnnyDecimal.folders(root)
        val trashed =
            snapshot.trashedFolderNotes
                .filter { it.number != null && it.trashedAt != null }
                .groupBy { parentNumber(it.folder) to it.number!! }
                .mapValues { (_, notes) ->
                    notes
                        .maxOf { it.trashedAt!! }
                        .atOffset(ZoneOffset.UTC)
                        .toLocalDate()
                        .toString()
                }
        val gaps = mutableListOf<Gap>()
        val byParent = folders.groupBy { it.substringBeforeLast('/', "") }
        for (folder in folders) {
            val place = Location.of(folder)
            if (place.zone != Location.Zone.VAULT) continue
            val children = byParent[folder].orEmpty().map { Location.of(it) }
            when (place.level) {
                "area" -> {
                    val area = place.area!!
                    // x0 belongs to the area, and x9 is its catch-all: neither makes the numbers below it gaps.
                    val taken =
                        children.mapNotNull { it.category?.number }.filter { it % 10 != 0 && it % 10 != 9 }.toSet()
                    gap(
                        folder,
                        "category",
                        taken,
                        area.digit * 10 + 1,
                        { "%02d".format(it) },
                        trashed,
                        place.number!!,
                        kept = StarterScheme.categoryNumbers,
                    )?.let { gaps += it }
                }
                "category" -> {
                    val category = place.category!!
                    val taken = children.mapNotNull { it.id?.number }.toSet()
                    gap(folder, "id", taken, 1, { "%02d.%02d".format(category.number, it) }, trashed, place.number!!)
                        ?.let { gaps += it }
                }
            }
        }
        return gaps
    }

    /** The gaps as `chiro doctor` lists them: one notice per category or area. */
    fun problems(
        root: Path,
        snapshot: VaultSnapshot,
    ): List<Problem> = of(root, snapshot).map { Problem(Problem.Code.NUMBER_GAP, it.folder, it.message) }

    private fun gap(
        folder: String,
        level: String,
        taken: Set<Int>,
        first: Int,
        code: (Int) -> String,
        trashed: Map<Pair<String?, String>, String>,
        parent: String,
        /** Numbers that are no gap while free, unless chiro deleted their folder. */
        kept: Set<Int> = emptySet(),
    ): Gap? {
        val highest = taken.maxOrNull() ?: return null
        val free = (first until highest).filter { it !in taken && (it !in kept || (parent to code(it)) in trashed) }
        if (free.isEmpty()) return null
        val codes = free.map(code)
        return Gap(
            folder,
            level,
            codes,
            code(highest),
            codes.mapNotNull { c -> trashed[parent to c]?.let { c to it } }.toMap(),
        )
    }

    /** The number of the folder above [folder]: the area's for a category, the category's for an ID. */
    private fun parentNumber(folder: String): String? = Location.of(folder.substringBeforeLast('/', "")).number
}
