package chiro.core.vault

import java.time.Instant
import java.time.LocalDate

/** Where a file sits in the vault, by Johnny.Decimal level. */
data class Location(
    /** Vault-relative folder, `/`-separated; "" for the vault root. */
    val folder: String,
    val area: JdFolder.Area? = null,
    val category: JdFolder.Category? = null,
    val id: JdFolder.Id? = null,
    val zone: Zone = Zone.VAULT,
) {
    enum class Zone {
        /** Anywhere a filed document may live. */
        VAULT,

        /** `00-09 System/02 …`: received, not reviewed. */
        INBOX,

        /** `00-09 System` outside the inbox: chiro's own files. */
        SYSTEM,

        /** `.trash/`. */
        TRASH,
    }

    /** Every folder from the area down to this one, e.g. ["10-19 A", "10-19 A/11 B", "10-19 A/11 B/11.01 C"]. */
    val chain: List<String>
        get() = folder.split('/').filter { it.isNotEmpty() }.runningReduce { acc, s -> "$acc/$s" }

    /**
     * The Johnny.Decimal number this folder itself has: "40-49" for an area, "42"
     * for a category, "42.01" for an ID folder. Null for any other folder: the vault root, a folder
     * inside an ID folder, one whose name has no number of its level, and the System area.
     */
    val number: String?
        get() {
            if (zone != Zone.VAULT) return null
            return when (folder.count { it == '/' }) {
                0 -> area?.number
                1 -> category?.let { "%02d".format(it.number) }
                2 -> id?.code
                else -> null
            }
        }

    /** The level of this folder itself: `area`, `category` or `id`, as [number] has it; null for any other. */
    val level: String?
        get() =
            number?.let {
                when (folder.count { c -> c == '/' }) {
                    0 -> "area"
                    1 -> "category"
                    else -> "id"
                }
            }

    companion object {
        /** Works out the Johnny.Decimal level and zone of a vault-relative folder. */
        fun of(folder: String): Location {
            if (folder.isEmpty()) return Location(folder)
            val segments = folder.split('/')
            if (segments[0] == ".trash") return Location(folder, zone = Zone.TRASH)

            val area = JohnnyDecimal.area(segments[0]) ?: return Location(folder)
            if (area.digit == 0) {
                val inbox = segments.size > 1 && segments[1].startsWith("02 ")
                return Location(folder, area = area, zone = if (inbox) Zone.INBOX else Zone.SYSTEM)
            }
            val category = segments.getOrNull(1)?.let { JohnnyDecimal.category(it, area) }
            val id = if (category != null) segments.getOrNull(2)?.let { JohnnyDecimal.id(it, category) } else null
            return Location(folder, area, category, id)
        }
    }
}

/** The chiro-owned frontmatter keys of a notes file or Markdown document. */
data class NotesMeta(
    val raw: Map<String, Any?>,
) {
    val version: Int? get() = (raw["chiro"] as? Number)?.toInt()
    val id: String? get() = raw["id"] as? String
    val file: String? get() = raw["file"] as? String
    val sha256: String? get() = raw["sha256"] as? String
    val title: String? get() = raw["title"]?.toString()
    val date: LocalDate? get() = (raw["date"] as? String)?.let { runCatching { LocalDate.parse(it) }.getOrNull() }
    val correspondent: String? get() = raw["correspondent"]?.toString()
    val type: String? get() = raw["type"] as? String
    val tags: List<String> get() = (raw["tags"] as? List<*>)?.map { it.toString() } ?: emptyList()
    val tier: String? get() = raw["tier"] as? String
    val hold: Hold? get() = Hold.of(raw["hold"])
    val flags: List<String> get() = (raw["flags"] as? List<*>)?.map { it.toString() } ?: emptyList()

    /** The SHA-256 of the bytes you decided are no attack (`injection_cleared`). */
    val injectionCleared: String? get() = raw[Flags.INJECTION_CLEARED] as? String

    /** The SHA-256 of the bytes whose hidden text you decided is no attack (`hidden_text_cleared`). */
    val hiddenTextCleared: String? get() = raw[Flags.HIDDEN_TEXT_CLEARED] as? String
    val status: String? get() = raw["status"] as? String
    val source: String? get() = raw["source"] as? String

    /** `true`: chiro added OCR text; `false`: it ran OCR and found none; null: not OCR'd. */
    val ocr: Boolean? get() = raw["ocr"] as? Boolean
    val signed: Boolean get() = raw["signed"] == true

    /** chiro's inbox suggestion, keyed without the `suggested_` prefix. */
    val suggestion: Map<String, Any?>
        get() = raw.filterKeys { it.startsWith(SUGGESTED) }.mapKeys { it.key.removePrefix(SUGGESTED) }

    val trashedAt: Instant? get() = (raw[TRASHED_AT] as? String)?.let { runCatching { Instant.parse(it) }.getOrNull() }
    val trashedFrom: String? get() = raw[TRASHED_FROM]?.toString()

    companion object {
        /** Prefix of the inbox suggestion's keys: `suggested_path`, `suggested_title`, … */
        const val SUGGESTED = "suggested_"

        /** Every key a suggestion can have, so filing can clear them all. */
        val SUGGESTION_KEYS =
            listOf(
                "path",
                "new_folder",
                "title",
                "date",
                "correspondent",
                "type",
                "tags",
                "tier",
                "by",
                "classifier_type",
                "classifier_title",
                "classifier_correspondent",
                "classifier_tags",
                "rules_type",
                "rules_title",
                "rules_correspondent",
            ).map { SUGGESTED + it }

        const val TRASHED_AT = "trashed_at"
        const val TRASHED_FROM = "trashed_from"
        const val TRASHED_BY = "trashed_by"
        const val TRASHED_PLAN = "trashed_plan"

        /** In the trash only: the document whose earlier file this is, kept when OCR replaced it. */
        const val REPLACED_BY = "replaced_by"

        /** Set when a document is trashed, removed when it is restored. */
        val TRASH_KEYS = listOf(TRASHED_AT, TRASHED_FROM, TRASHED_BY, TRASHED_PLAN, REPLACED_BY)
    }
}

/** `hold: true` or `hold: <date>`. */
sealed interface Hold {
    fun activeOn(day: LocalDate): Boolean

    data object Always : Hold {
        override fun activeOn(day: LocalDate) = true
    }

    data class Until(
        val date: LocalDate,
    ) : Hold {
        override fun activeOn(day: LocalDate) = !day.isAfter(date)
    }

    companion object {
        fun of(value: Any?): Hold? =
            when (value) {
                true -> Always
                is String -> runCatching { Until(LocalDate.parse(value)) }.getOrNull()
                else -> null
            }
    }
}

/** Settings a folder note sets for everything below it. */
data class FolderNote(
    val folder: String,
    val raw: Map<String, Any?>,
    /**
     * The note's file name when it is not `<folder name>.md`: a note left under an earlier name of
     * the folder, which was renamed outside chiro. It counts as the folder's note, but
     * its `tier` only tightens, until chiro names it after the folder again.
     */
    val lostName: String? = null,
) {
    val lost: Boolean get() = lostName != null

    /** Vault-relative path of the note's file. */
    val path: String get() = "$folder/${lostName ?: fileName(folder)}"

    val tier: String? get() = raw["tier"] as? String
    val trashRetentionDays: Int? get() = (raw["trash_retention_days"] as? Number)?.toInt()
    val backupExcluded: Boolean get() = raw["backup"] == "exclude"
    val hold: Hold? get() = Hold.of(raw["hold"])

    /**
     * `ocr: off`: no OCR for the documents here and below. `ocr: false` means
     * the same: Obsidian shows `ocr` as a checkbox, since notes files use it as one.
     */
    val ocrOff: Boolean
        get() =
            when (val value = raw["ocr"]) {
                false -> true
                is String -> value.trim().equals("off", ignoreCase = true)
                else -> false
            }

    /**
     * `search: metadata`: the documents here and below are found by their metadata only, never
     * by their text. Meant for books and other long texts.
     */
    val searchMetadata: Boolean
        get() = (raw["search"] as? String)?.trim()?.equals("metadata", ignoreCase = true) == true

    /**
     * `injection: patterns`: documents below are read by the injection patterns only, not by the
     * classifier. Meant for books and other long texts you trust; the
     * default is `full`.
     */
    val injectionPatterns: Boolean
        get() = (raw["injection"] as? String)?.trim()?.equals("patterns", ignoreCase = true) == true

    companion object {
        /** The name a folder note has: `<folder name>.md`. */
        fun fileName(folder: String) = "${folder.substringAfterLast('/')}.md"

        /**
         * Whether [frontmatter] is a folder note's: chiro's (`chiro:`), without the `id` every
         * document's frontmatter has.
         */
        fun isFolderNoteFrontmatter(frontmatter: Map<String, Any?>) = "chiro" in frontmatter && "id" !in frontmatter
    }
}

/**
 * The folder note of a folder chiro removed: `.trash/<YYYY-MM-DD>_<entry>/<folder
 * name>.md`, with the `trashed_*` keys of a trashed document; [note] is the note as it was, for the
 * folder it came from (`trashed_from`). No document: it has no `id`.
 */
data class TrashedFolderNote(
    /** Vault-relative path of the note in the trash. */
    val path: String,
    val note: FolderNote,
) {
    /** The folder it came from. */
    val folder: String get() = note.folder

    /** The trash entry's id: the ULID after the date in its folder's name. */
    val entry: String get() = path.substringBeforeLast('/').substringAfterLast('/').substringAfter('_')

    /** The folder's Johnny.Decimal number at its level: "40-49", "42" or "42.01". */
    val number: String? get() = Location.of(folder).number
    val trashedAt: Instant? get() = NotesMeta(note.raw).trashedAt
    val trashedBy: String? get() = note.raw[NotesMeta.TRASHED_BY]?.toString()

    companion object {
        /**
         * Whether [name], with [frontmatter], in a trash entry is a trashed folder note: a folder
         * note's frontmatter (`chiro`, no `id`) with `trashed_from`, named after that folder.
         */
        fun matches(
            name: String,
            frontmatter: Map<String, Any?>,
        ): Boolean {
            val from = frontmatter[NotesMeta.TRASHED_FROM] as? String ?: return false
            return FolderNote.isFolderNoteFrontmatter(frontmatter) && name == FolderNote.fileName(from.trimEnd('/'))
        }
    }
}

/** One document: a file with its notes file, or a Markdown document carrying its own frontmatter. */
data class Document(
    /** Vault-relative path of the document file. */
    val path: String,
    /** Vault-relative path of its notes file; equal to [path] for a Markdown document. */
    val notesPath: String?,
    val location: Location,
    val meta: NotesMeta,
    val kind: Kind,
) {
    enum class Kind { FILE, MARKDOWN }

    val fileName get() = path.substringAfterLast('/')
}

/** Something `chiro doctor` reports. */
data class Problem(
    val code: Code,
    val path: String,
    val message: String,
) {
    enum class Code {
        FOLDER_NAME,
        OUTSIDE_ID,
        NAME_NOT_NFC,
        NAME_TOO_LONG,
        NAME_FORBIDDEN_CHARACTER,
        NAME_CASE_COLLISION,
        MISSING_NOTES_FILE,
        ORPHANED_NOTES_FILE,
        FILE_MISMATCH,
        HASH_MISMATCH,
        DUPLICATE_ID,
        DUPLICATE_CONTENT,
        BAD_FRONTMATTER,
        NO_FRONTMATTER,
        TIER_LOOSENING,
        UNKNOWN_TIER,

        /**
         * An ID folder note whose `tier` is the default tier, below a folder that sets a more open
         * one: what chiro wrote into new ID folders in earlier versions. A notice.
         */
        TIER_PINNED,

        UNEXPECTED_SYSTEM_FILE,
        MISSING_EMBED,
        PROPERTY_NOT_OBSIDIAN,

        /** A PDF whose check finds hidden text, JavaScript or hidden instructions its `flags` miss. */
        FLAGS_MISSING,

        /** Frontmatter or a system file that fails the format's JSON schemas. */
        SCHEMA_VIOLATION,

        /** `.chiro/` without a valid `CACHEDIR.TAG`. */
        MISSING_CACHEDIR_TAG,

        /** A folder note left under an earlier name of its folder. */
        LOST_FOLDER_NOTE,

        /** Free numbers below the highest in a category or an area. A notice. */
        NUMBER_GAP,
    }
}
