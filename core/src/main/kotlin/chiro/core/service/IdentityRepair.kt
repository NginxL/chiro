package chiro.core.service

import chiro.core.intake.FromName
import chiro.core.journal.Journal
import chiro.core.ocr.OcrCheck
import chiro.core.plan.AcceptEdit
import chiro.core.plan.Adopt
import chiro.core.plan.NameFolderNote
import chiro.core.plan.NewId
import chiro.core.plan.Op
import chiro.core.plan.PairNotes
import chiro.core.policy.Policies
import chiro.core.policy.TierResolver
import chiro.core.text.TextExtractor
import chiro.core.vault.Document
import chiro.core.vault.Flags
import chiro.core.vault.FolderNote
import chiro.core.vault.Location
import chiro.core.vault.OrphanNotes
import chiro.core.vault.VaultSnapshot
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import java.nio.file.Path

/**
 * The identity repairs chiro makes by itself, as `chiro`, on every sync:
 *
 * - a copied pair: the copy, the one not where the id was last seen, gets an id of its own;
 * - a document without its notes file, and an orphaned notes file elsewhere with its `sha256`:
 *   the notes file goes beside the document;
 * - a file without a notes file in an ID folder, with no orphan of its bytes anywhere: a new
 *   document, `source: external`, its title (and date and correspondent) from its file name;
 * - bytes changed outside chiro: `sha256` follows them, with the flags their check calls for.
 *   Not when a full scan found them changed under the same size and modification time, which is
 *   damage, not an edit ([VaultSnapshot.rot]).
 *
 * - a folder note left under an earlier name of its folder, renamed outside chiro: named after
 *   the folder again.
 *
 * What does not fit one of these exactly (several candidates, the trash, the System area) is
 * left alone for `chiro doctor`. The inbox's new files are intake's.
 */
class IdentityRepair(
    private val root: Path,
    private val snapshot: VaultSnapshot,
    /** Where the document with this id was last seen, by the state chiro kept or the journal. */
    private val lastPath: (String) -> String?,
) {
    fun ops(): List<Op> {
        val withId = snapshot.documents.filter { it.meta.id != null }.groupBy { it.meta.id!! }
        val duplicated = withId.filterValues { it.size > 1 }
        // A file whose bytes an orphan names is that orphan's document, paired or not: never new.
        val claimed = snapshot.orphans.mapNotNull { it.meta.sha256 }.toSet()
        return newIds(duplicated) + pairs(withId.keys) + adoptions(claimed) + edits(duplicated.keys) + folderNotes()
    }

    /**
     * Folder notes left under an earlier name of their folder, named after it again.
     * Named, a note's tier counts in full and may open the folder up; chiro does that only when the
     * note's name has the folder's Johnny.Decimal number, so only the text after it changed. A note
     * from a folder with another number (renumbered, moved, or a note dragged in) is named only
     * when that opens nothing up; the rest is the owner's call, which `chiro doctor` asks for.
     */
    private fun folderNotes(): List<Op> {
        val policies = Policies.of(snapshot)
        return snapshot.folderNotes.values
            .filter { it.lost }
            .filter { note -> sameNumber(note) || !opensUp(note, policies) }
            .map { NameFolderNote(it.folder, it.lostName!!) }
    }

    private fun opensUp(
        note: FolderNote,
        policies: Policies?,
    ): Boolean {
        if (policies == null) return false

        fun tier(counted: FolderNote) =
            TierResolver(policies, snapshot.folderNotes + (note.folder to counted)).folderTier(note.folder)
        return policies.rank(tier(note.copy(lostName = null))) < policies.rank(tier(note))
    }

    /** The copies of copied pairs; nothing when no copy is at the id's last known path. */
    private fun newIds(duplicated: Map<String, List<Document>>): List<Op> =
        duplicated.flatMap { (id, documents) ->
            val original = lastPath(id)?.let { path -> documents.singleOrNull { it.path == path } }
            if (original == null) {
                emptyList()
            } else {
                documents.filter { it !== original }.mapNotNull { copy -> copy.notesPath?.let { NewId(it, id) } }
            }
        }

    /** Orphaned notes files, each with the one unpaired file its `sha256` names. */
    private fun pairs(ids: Set<String>): List<Op> {
        val orphans = snapshot.orphans.filter { it.meta.id != null && it.meta.sha256 != null && it.meta.id !in ids }
        val byHash = unpaired().groupBy { snapshot.hashes.getValue(it.path) }
        return orphans.groupBy { it.meta.sha256!! }.flatMap { (hash, notes) ->
            match(notes, byHash[hash].orEmpty())
                .filter { (orphan, _) -> orphan.location.zone in PAIRED_ZONES }
                .map { (orphan, file) -> PairNotes(orphan.meta.id!!, orphan.path, file.path) }
        }
    }

    /** One orphan and one file, or each orphan with the one file of its `file` name. */
    private fun match(
        notes: List<OrphanNotes>,
        files: List<Document>,
    ): List<Pair<OrphanNotes, Document>> {
        if (notes.size == 1 && files.size == 1) return listOf(notes.single() to files.single())
        return notes
            .mapNotNull { orphan -> files.singleOrNull { it.fileName == orphan.meta.file }?.let { orphan to it } }
            .groupBy { it.second }
            .values
            .filter { it.size == 1 }
            .map { it.single() }
    }

    /** Files without a notes file, outside the System area and the trash, hashed. */
    private fun unpaired(): List<Document> =
        snapshot.documents.filter {
            it.kind == Document.Kind.FILE &&
                it.notesPath == null &&
                it.location.zone in PAIRED_ZONES &&
                snapshot.hashes[it.path] != null
        }

    /** New files in ID folders that no orphan claims. */
    private fun adoptions(claimed: Set<String>): List<Op> =
        unpaired()
            .filter { it.location.zone == Location.Zone.VAULT && it.location.id != null }
            .filter { snapshot.hashes.getValue(it.path) !in claimed }
            .map { Adopt(it.path, external(it)) }

    /** What a new file's name says, and the flags its check calls for. */
    private fun external(document: Document): Map<String, JsonElement> =
        buildMap {
            put("source", JsonPrimitive("external"))
            val name = FromName.parse(document.fileName.substringBeforeLast('.'))
            var title = name.title
            if (name.date != null) {
                put("date", JsonPrimitive(name.date.toString()))
                put("date_source", JsonPrimitive("document"))
                // `YYYY-MM-DD Correspondent - Title`.
                val dash = title.indexOf(" - ")
                if (dash > 0) {
                    put("correspondent", JsonPrimitive(title.substring(0, dash).trim()))
                    title = title.substring(dash + 3).trim()
                }
            }
            if (title.isNotBlank()) put("title", JsonPrimitive(title))
            putAll(Flags.metadata(flagsOf(document)))
        }

    /** Documents whose bytes changed outside chiro, except damage and copies still sharing an id. */
    private fun edits(duplicated: Set<String>): List<Op> =
        snapshot.documents.mapNotNull { document ->
            val id = document.meta.id ?: return@mapNotNull null
            val hash = snapshot.hashes[document.path] ?: return@mapNotNull null
            if (document.kind != Document.Kind.FILE || document.notesPath == null) return@mapNotNull null
            if (document.location.zone !in PAIRED_ZONES || id in duplicated) return@mapNotNull null
            if (hash == document.meta.sha256 || document.path in snapshot.rot) return@mapNotNull null
            val pages = (document.meta.raw["pages"] as? Number)?.toInt()
            val now = pages?.let { OcrCheck.pdf(root.resolve(document.path))?.pages }
            AcceptEdit(
                id,
                hash,
                flagsOf(document).filter { it !in document.meta.flags },
                now?.takeIf { it != pages },
            )
        }

    private fun flagsOf(document: Document): List<String> =
        runCatching { TextExtractor(root).read(document).flags }.getOrDefault(emptyList())

    companion object {
        /** Where chiro pairs and repairs: filed documents and the inbox, never the trash or the System area. */
        private val PAIRED_ZONES = setOf(Location.Zone.VAULT, Location.Zone.INBOX)

        /** Where the journal of the vault in [snapshot] last saw each document, for a reader without chiro's state. */
        fun lastPathsFromJournal(snapshot: VaultSnapshot): (String) -> String? {
            val dir =
                snapshot.systemFiles
                    .firstOrNull { it.endsWith("/policies.yaml") }
                    ?.let { snapshot.root.resolve(it.substringBeforeLast('/')).resolve("journal") }
                    ?: return { null }
            val paths by lazy {
                Journal(dir).read().fold(mutableMapOf<String, String>()) { last, event ->
                    val id = event.doc
                    val path = event.to ?: event.path
                    if (id != null && path != null) last[id] = path
                    last
                }
            }
            return { paths[it] }
        }

        /**
         * Whether a note left under an earlier name of its folder has the folder's
         * Johnny.Decimal number: the folder kept its number and only the text after it changed.
         */
        fun sameNumber(note: FolderNote): Boolean {
            fun number(name: String) = name.substringBefore(' ', "").takeIf { it.isNotEmpty() && it[0].isDigit() }
            val folder = number(note.folder.substringAfterLast('/')) ?: return false
            return number(note.lostName?.removeSuffix(".md") ?: return false) == folder
        }

        /** One line on what [op] repairs, for `chiro doctor`. */
        fun describe(op: Op): String =
            when (op) {
                is PairNotes -> "pairs ${op.notes} with ${op.to}"
                is NewId -> "gives ${op.notes}, a copy of ${op.from}, an id of its own"
                is Adopt -> "starts a notes file for ${op.path} (source: external)"
                is AcceptEdit -> "accepts the outside edit of ${op.doc}: sha256 ${op.sha256.take(12)}…"
                is NameFolderNote -> "names ${op.folder}/${op.from} after its folder"
                else -> op.toString()
            }
    }
}
