package chiro.cli

import chiro.core.journal.JournalEvent
import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.CliktError
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.types.path
import java.time.LocalDate

/** `chiro trash`: what the trash holds and when it goes; purging it by hand. */
class TrashCommand : CliktCommand(name = "trash") {
    override fun help(context: Context) =
        "List the trash; --purge and --empty delete from it for good.\n\n" +
            "It lists each document with the day the daily purge deletes it. --purge deletes for good what is due " +
            "now, as the daily purge would; --empty deletes for good every document that is not held, and wants " +
            "--yes."

    private val vault by vaultArgument()
    private val purge by option("--purge", help = "Delete for good what the daily purge would take, now").flag()
    private val empty by option("--empty", help = "Delete for good everything in the trash that is not held").flag()
    private val yes by option("--yes", help = "With --empty: really delete; without it, --empty only lists").flag()

    override fun run() {
        if (purge && empty) throw CliktError("Give --purge or --empty, not both.", statusCode = 2)
        if (yes && !empty) throw CliktError("--yes goes with --empty.", statusCode = 2)
        val service = service(vault)
        val today = LocalDate.now(service.zone)
        val entries = service.trash(today)
        // The notes of deleted folders: the purge takes each after the last document from its folder.
        val folders = service.trashedFolders(today)
        if (entries.isEmpty() && folders.isEmpty()) {
            echo("The trash is empty.")
            return
        }
        if (purge || (empty && yes)) {
            val purged = service.purgeTrash(today, by = "user", everything = empty)
            val documents = purged.count { it.type == JournalEvent.DOCUMENT_PURGED }
            val folders = purged.count { it.type == JournalEvent.FOLDER_PURGED }
            echo(
                "Deleted ${plural(documents, "document")} for good" +
                    (if (folders > 0) " and the notes of ${plural(folders, "trashed folder")}" else "") +
                    "; ${entries.size - documents} stay in the trash.",
            )
            return
        }
        if (folders.isNotEmpty()) {
            echo("${plural(folders.size, "trashed folder")} in the trash, by their folder note:")
            for (folder in folders) {
                val day =
                    when {
                        folder.held -> "held"
                        folder.documents > 0 -> "with docs"
                        folder.purgeOn == null -> "?"
                        folder.due(today) -> "due"
                        else -> folder.purgeOn.toString()
                    }
                echo("  ${day.padEnd(10)}  ${folder.note.folder}")
            }
        }
        if (entries.isEmpty()) return
        echo("${plural(entries.size, "document")} in the trash:")
        for (entry in entries) {
            val day =
                when {
                    entry.held -> "held"
                    entry.purgeOn == null -> "?"
                    entry.due(today) -> "due"
                    else -> entry.purgeOn.toString()
                }
            val from =
                entry.document.meta.trashedFrom
                    ?.let { "  (from $it)" } ?: ""
            echo("  ${day.padEnd(10)}  ${entry.document.path}$from")
        }
        val held = entries.count { it.held }
        when {
            empty ->
                echo(
                    "chiro trash --empty --yes deletes ${entries.size - held} of them for good" +
                        if (held > 0) "; $held held stay." else ".",
                )
            entries.any { it.due(today) } ->
                echo("The daily purge deletes those due for good; chiro trash --purge does it now.")
        }
    }
}
