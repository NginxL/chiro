package chiro.core.intake

import chiro.core.classify.CloudClassifier
import chiro.core.service.VaultService
import chiro.core.text.NoteText
import chiro.core.vault.FileNames
import chiro.core.vault.Location
import chiro.core.vault.VaultScanner
import java.nio.file.Files
import java.nio.file.Path

/**
 * One file into the inbox, the way the web app's capture takes it: staged in a folder of its own
 * outside the vault, refused when chiro has its bytes already, then imported by the import engine,
 * so it gets the same suggestion, checks and flags as any import. The web app's upload, a client's
 * upload link and a client's text all come in here.
 */
class Capture(
    private val service: VaultService,
    /** Where files wait while they are read: outside the vault. */
    private val root: Path,
    /** The opt-in cloud classifier, as the inbox's intake uses it; null keeps every suggestion local. */
    private val classifier: () -> CloudClassifier? = { null },
) {
    /** Why a file was not taken. */
    enum class Reason {
        NAME,
        TYPE,
        EMPTY,
        TOO_LARGE,
        DUPLICATE,
        NOT_TAKEN,
    }

    class Refused(
        val reason: Reason,
        message: String,
    ) : Exception(message)

    /** A file in the inbox: its id, its name there, the folder chiro suggests, and what the checks found. */
    data class Captured(
        val id: String?,
        val name: String,
        val folder: String?,
        val notes: List<String>,
        val message: String,
    )

    /**
     * Runs [block] with a new, empty staging folder, and deletes the folder afterwards. [block]
     * writes the file into it and hands it to [take].
     */
    inline fun <T> staged(block: (Path) -> T): T {
        val folder = newStaging()
        try {
            return block(folder)
        } finally {
            folder.toFile().deleteRecursively()
        }
    }

    /** A new staging folder below [root]; [staged] deletes it. */
    fun newStaging(): Path = Files.createTempDirectory(root.also { Files.createDirectories(it) }, "capture-")

    /**
     * The file [name] in [staging] imported into the inbox: by [by] in plans and the journal,
     * with `source` [origin] in its notes (`import` when null), and with what the caller [given]
     * knows of it, such as the flags its own checks call for.
     */
    fun take(
        staging: Path,
        name: String,
        by: String = "user",
        origin: String? = null,
        given: Importer.Given? = null,
    ): Captured {
        val file = staging.resolve(name)
        if (!Files.isRegularFile(file) || Files.size(file) == 0L) throw Refused(Reason.EMPTY, "The file is empty.")
        val hash = VaultScanner.sha256(file)
        val snapshot = service.snapshot ?: service.sync().let { service.snapshot!! }
        snapshot.hashes.entries.firstOrNull { it.value == hash }?.let { (path, _) ->
            val there = snapshot.documents.firstOrNull { it.path == path }
            throw Refused(
                Reason.DUPLICATE,
                "chiro has this file already: ${there?.meta?.title ?: path.substringAfterLast('/')}" +
                    if (there?.location?.zone == Location.Zone.INBOX) ", in the inbox." else ".",
            )
        }
        // The import engine's way into the inbox: a suggestion from the text, flags from the check, a plan.
        val importer =
            Importer(
                service,
                staging,
                ImportMapping(),
                classifier = classifier(),
                by = by,
                origin = origin,
                given = given?.let { mapOf(FileNames.nfc(name) to it) }.orEmpty(),
            )
        val preview = importer.preview()
        val item =
            preview.items.singleOrNull()
                ?: throw Refused(
                    Reason.NOT_TAKEN,
                    preview.skipped.values
                        .firstOrNull()
                        ?.let { "chiro does not take this file: $it" } ?: "chiro does not take this kind of file.",
                )
        importer.propose(preview).forEach { service.apply(it.id) }
        service.sync()
        val doc =
            service.snapshot
                ?.documents
                ?.firstOrNull { it.location.zone == Location.Zone.INBOX && it.fileName == item.name }
        return Captured(
            id = doc?.meta?.id,
            name = item.name,
            folder = item.suggestion?.folder,
            notes = item.warnings,
            message =
                "In the inbox: ${item.name}" +
                    (item.suggestion?.folder?.let { ", suggested for ${it.substringAfterLast('/')}." } ?: "."),
        )
    }

    companion object {
        /** At most this much per captured file. */
        const val MAX = 200L shl 20

        /** What chiro takes into the inbox this way: PDFs, images and text. */
        val TYPES = setOf("pdf", "png", "jpg", "jpeg", "heic", "heif", "webp", "tif", "tiff", "gif", "txt", "md")

        /**
         * The file's own name, as a browser or a client gives it: no folder, no hidden file, a type
         * chiro files, and nothing in it that opens a template command ([NoteText.inert]).
         */
        fun name(raw: String): String {
            val name = FileNames.nfc(raw.replace('\\', '/').substringAfterLast('/')).trim()
            val ext = name.substringAfterLast('.', "").lowercase()
            if (name.isEmpty() || name.startsWith(".") || name.length > 200 || name.any { it.isISOControl() }) {
                throw Refused(
                    Reason.NAME,
                    "The file needs a name of at most 200 characters that does not start with a dot.",
                )
            }
            if (ext !in TYPES) {
                throw Refused(Reason.TYPE, "chiro takes PDFs, images and text files, not .$ext files.")
            }
            // The name goes into the notes file, as `file`, as the title and in the embed.
            return NoteText.inert(name)
        }

        /** The refusal for a file past [max] bytes. */
        fun tooLarge(max: Long = MAX) = Refused(Reason.TOO_LARGE, "A file may have at most ${max shr 20} MiB.")
    }
}
