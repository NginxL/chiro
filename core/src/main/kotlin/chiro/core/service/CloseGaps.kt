package chiro.core.service

import chiro.core.mirror.MirrorRegistry
import chiro.core.plan.Plan
import chiro.core.plan.PlanRejected
import chiro.core.plan.RenameFolder
import chiro.core.vault.JohnnyDecimal
import chiro.core.vault.Location
import chiro.core.vault.VaultSnapshot
import java.nio.file.Path

/**
 * Closing the gaps of a category: its ID folders get consecutive numbers from `.01`, in
 * the order they have, as one plan of `rename_folder` with `renumber`, lowest first, so every
 * number is free when it is taken. Never a number that a folder deleted from the category still
 * holds in the trash: restoring goes by number, so that number stays free, and a
 * folder that has it keeps it.
 */
object CloseGaps {
    /** The plan's operations, the risks it shows, and the numbers it leaves free for the trash. */
    data class Proposal(
        val ops: List<RenameFolder>,
        val risks: List<String>,
        /** Numbers a deleted folder holds in the trash, with what holds them. */
        val held: Map<String, String>,
    )

    /**
     * What closing the gaps of [category] in the vault at [root] takes; refused, with the reasons,
     * when it is not a category, when it has nothing to close, or while a waiting plan in [pending]
     * touches it.
     */
    fun propose(
        root: Path,
        snapshot: VaultSnapshot,
        category: String,
        pending: List<Plan>,
    ): Proposal {
        val place = Location.of(category)
        val cat =
            place.category?.takeIf { place.level == "category" && place.zone == Location.Zone.VAULT }
                ?: throw PlanRejected(listOf("only a category's ID folders are renumbered"))
        val folders =
            JohnnyDecimal
                .folders(root)
                .filter { it.substringBeforeLast('/', "") == category && Location.of(it).id != null }
                .sortedBy { Location.of(it).id!!.number }
        if (folders.isEmpty()) throw PlanRejected(listOf("${name(category)} has no ID folders"))
        folders.groupBy { Location.of(it).id!!.number }.values.firstOrNull { it.size > 1 }?.let { twins ->
            throw PlanRejected(
                listOf("${twins.joinToString(" and ") { name(it) }} have the same number; one number names one folder"),
            )
        }
        // A waiting plan made against these paths would be stale, or file into another folder.
        val touching =
            pending.filter { plan ->
                (plan.before.keys + plan.effects.flatMap { listOfNotNull(it.from, it.to) })
                    .any { it.trim('/') == category || it.startsWith("$category/") }
            }
        if (touching.isNotEmpty()) {
            throw PlanRejected(
                listOf(
                    "${if (touching.size == 1) "a waiting plan touches" else "${touching.size} waiting plans touch"} " +
                        "${name(category)} (${touching.joinToString { it.id.takeLast(6) }}): apply or reject " +
                        "${if (touching.size == 1) "it" else "them"} first",
                ),
            )
        }
        val held = held(snapshot, folders, cat.number)
        val pinned = folders.filter { Location.of(it).id!!.code in held }.toSet()
        val taken = (held.keys + pinned.map { Location.of(it).id!!.code }).toSet()
        val free = (1..99).map { "%02d.%02d".format(cat.number, it) }.filter { it !in taken }.iterator()
        val ops = mutableListOf<RenameFolder>()
        val changes = mutableListOf<String>()
        for (folder in folders) {
            if (folder in pinned) continue
            val id = Location.of(folder).id!!
            val number = free.next()
            if (number == id.code) continue
            ops += RenameFolder(folder, "$number ${id.name}", renumber = true)
            changes += "${id.code} → $number"
        }
        if (ops.isEmpty()) {
            throw PlanRejected(
                listOf(
                    if (held.isEmpty()) {
                        "${name(category)} has no gaps to close"
                    } else {
                        "${name(category)} has no gaps to close: ${held.keys.sorted().joinToString()} " +
                            "stay free while the trash holds what was deleted from there"
                    },
                ),
            )
        }
        val risks =
            buildList {
                val numbers = changes.joinToString(", ")
                add("numbers change: $numbers. Labels, paper and notes that name the old numbers no longer match")
                add("links in Markdown notes that name the old folders are not changed")
                if (MirrorRegistry.of(snapshot).mirrors.any { it.syncs }) {
                    add("mirrors move these folders on every device at their next sync")
                }
                if (held.isNotEmpty()) {
                    add(
                        "${held.keys.sorted().joinToString()} stay${if (held.size == 1) "s" else ""} free: " +
                            "${held.values.distinct().joinToString("; ")} in the trash, and restoring goes by number",
                    )
                }
            }
        return Proposal(ops, risks, held)
    }

    /**
     * The numbers of [category]'s IDs that the trash holds: a deleted folder's note there, which
     * comes back with its number, or a document trashed from a folder that is gone, whose name no
     * folder of the category has now, which is restored by number. A document whose folder
     * is still there, or that a folder's name finds after renumbering, holds nothing.
     */
    private fun held(
        snapshot: VaultSnapshot,
        folders: List<String>,
        category: Int,
    ): Map<String, String> {
        val names = folders.map { Location.of(it).id!!.name }.toSet()
        val held = sortedMapOf<String, String>()
        for (note in snapshot.trashedFolderNotes) {
            val id = Location.of(note.folder).id?.takeIf { it.category == category } ?: continue
            if (note.folder in folders) continue
            held.putIfAbsent(id.code, "the note of ${name(note.folder)}")
        }
        for (doc in snapshot.documents.filter { it.location.zone == Location.Zone.TRASH }) {
            val from = doc.meta.trashedFrom?.trim('/') ?: continue
            val home = from.split('/').take(3).joinToString("/")
            val id = Location.of(home).id?.takeIf { it.category == category } ?: continue
            if (home in folders || id.name in names) continue
            held.putIfAbsent(id.code, "documents from ${name(home)}")
        }
        return held
    }

    private fun name(path: String) = path.substringAfterLast('/')
}
