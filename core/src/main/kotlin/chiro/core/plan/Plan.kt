package chiro.core.plan

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull

/** One change a plan makes. Documents are named by id, never by path. */
@Serializable
sealed interface Op {
    /** The document the operation changes. */
    val target: String?
}

@Serializable
@SerialName("set_metadata")
data class SetMetadata(
    val doc: String,
    val set: Map<String, JsonElement> = emptyMap(),
    val unset: List<String> = emptyList(),
) : Op {
    override val target get() = doc
}

/** Moves a document (and its notes file) into another folder, keeping its name if it is free. */
@Serializable
@SerialName("move")
data class Move(
    val doc: String,
    val to: String,
) : Op {
    override val target get() = doc
}

@Serializable
@SerialName("rename")
data class Rename(
    val doc: String,
    val name: String,
) : Op {
    override val target get() = doc
}

@Serializable
@SerialName("trash")
data class Trash(
    val doc: String,
) : Op {
    override val target get() = doc
}

/**
 * Brings a document back from the trash: to its `trashed_from` folder, or to [to]. chiro
 * fills [to] in when the plan is made, when that folder is gone and another has its number now, or
 * when it comes back under a category that has its number now.
 */
@Serializable
@SerialName("restore")
data class Restore(
    val doc: String,
    val to: String? = null,
) : Op {
    override val target get() = doc
}

/** A new Markdown document; [id] is assigned when the plan is made, so undo can name it. */
@Serializable
@SerialName("create_note")
data class CreateNote(
    val folder: String,
    val title: String,
    val body: String = "",
    val id: String? = null,
) : Op {
    override val target get() = id
}

/** Replaces a Markdown document's body, or a notes file's `## Notes` section. */
@Serializable
@SerialName("edit_note")
data class EditNote(
    val doc: String,
    val body: String,
) : Op {
    override val target get() = doc
}

/**
 * Gives a file without a notes file one (a new document): a new id, its hash,
 * and the frontmatter in [set]. Intake uses it for the inbox, with `status: inbox` and a
 * `suggestion`; [id] is assigned when the plan is made.
 */
@Serializable
@SerialName("adopt")
data class Adopt(
    val path: String,
    val set: Map<String, JsonElement> = emptyMap(),
    val id: String? = null,
) : Op {
    override val target get() = id
}

/**
 * Copies a file from outside the vault into an ID folder (or the inbox) and starts its notes file:
 * `chiro import`. The source is only read; its hash is part of the drift check.
 */
@Serializable
@SerialName("import")
data class ImportFile(
    /** Absolute path outside the vault. */
    val source: String,
    val folder: String,
    val name: String,
    val set: Map<String, JsonElement> = emptyMap(),
    val id: String? = null,
    /**
     * The `## Extracted text` its notes file starts with: the text of a file chiro cannot read in
     * place, which whoever hands the file over read from it (a mail's text, for its `.eml`).
     */
    val text: String? = null,
) : Op {
    override val target get() = id

    companion object {
        /** The most characters of [text]: a notes file is a note, not a store. */
        const val MAX_TEXT = 300_000
    }
}

/** Undoes [Adopt]: removes the notes file chiro wrote; the document file stays. */
@Serializable
@SerialName("unadopt")
data class Unadopt(
    val doc: String,
) : Op {
    override val target get() = doc
}

/**
 * Adds OCR text to a document. A scan: [pdf], the OCR'd PDF/A that
 * chiro made in `.chiro/ocr/` (or the same file waiting in the trash, when an undo is undone),
 * takes the scan's place, and the scan goes to the trash as its own entry, [trash]. An image:
 * [text] becomes its notes file's `## Extracted text`. Neither: OCR found no text, and only
 * `ocr: false` is written, so nobody tries again. [input] is the hash of the bytes OCR read; a
 * document that changed since is refused.
 */
@Serializable
@SerialName("ocr")
data class Ocr(
    val doc: String,
    val input: String,
    /** Vault-relative: `.chiro/ocr/<hash>.pdf`, or a file in `.trash/`. */
    val pdf: String? = null,
    val text: String? = null,
    /** The scan's trash entry; assigned when the plan is made. */
    val trash: String? = null,
    /** Flags the check of [pdf] calls for, added to the document's own. */
    val flags: List<String> = emptyList(),
) : Op {
    override val target get() = doc
}

/**
 * Undoes [Ocr]. The file in trash entry [from] comes back, and the OCR'd file it replaced goes
 * to the trash as entry [trash]. [set] and [unset] put `ocr` and `pages` back as they were;
 * [text] is the `## Extracted text` to restore ("" removes it, null leaves it alone).
 */
@Serializable
@SerialName("unocr")
data class Unocr(
    val doc: String,
    val from: String? = null,
    val trash: String? = null,
    val set: Map<String, JsonElement> = emptyMap(),
    val unset: List<String> = emptyList(),
    val text: String? = null,
) : Op {
    override val target get() = doc
}

/**
 * Re-pairs a notes file with its document: the notes file at [notes],
 * whose document was moved without it, goes beside [to], the file with the bytes its `sha256`
 * names, and `file` and the embed follow the name. One of chiro's own repairs: not undone, since
 * the next sync would only pair them again.
 */
@Serializable
@SerialName("pair")
data class PairNotes(
    val doc: String,
    val notes: String,
    val to: String,
) : Op {
    override val target get() = doc
}

/**
 * Gives the copy of a copied pair an id of its own: the notes file
 * (or Markdown document) at [notes] takes [id] in place of [from], which the original keeps;
 * [id] is assigned when the plan is made. Not undone: the copy would share an id again.
 */
@Serializable
@SerialName("new_id")
data class NewId(
    val notes: String,
    val from: String,
    val id: String? = null,
) : Op {
    override val target get() = id
}

/**
 * Accepts an outside edit: `sha256` names the bytes the document has
 * now, [flags] their check calls for are added to its own, and [pages], when given, is the new
 * page count. Not undone: the edit happened outside chiro; the old bytes come back from a backup.
 */
@Serializable
@SerialName("accept_edit")
data class AcceptEdit(
    val doc: String,
    val sha256: String,
    val flags: List<String> = emptyList(),
    val pages: Int? = null,
) : Op {
    override val target get() = doc
}

/**
 * A new area, category or ID folder with its folder note (before, ID folders only). Its
 * Johnny.Decimal number fits where it goes and names no other folder there. [tier] null writes no
 * `tier`, so the folder inherits what the folders above set; filing, import and the
 * web app pass null unless you choose a tier. The default stays `redacted`: a stored plan or undo
 * record without `tier` was written when chiro left out that default, and still means
 * it. Null is written as `tier: null`.
 */
@Serializable
@SerialName("create_folder")
data class CreateFolder(
    val path: String,
    val tier: String? = "redacted",
) : Op {
    override val target: String? get() = null
}

/**
 * Removes an empty area, category or ID folder: one that holds nothing but its
 * folder note and what the operating system writes there (`.DS_Store`, …), which is deleted. The
 * folder note goes to trash entry [trash], assigned when the plan is made.
 */
@Serializable
@SerialName("remove_folder")
data class RemoveFolder(
    val path: String,
    val trash: String? = null,
) : Op {
    override val target: String? get() = null
}

/**
 * Undoes [RemoveFolder]: the folder at [path] comes back, with its folder note from
 * trash entry [from] (without the `trashed_*` keys); null makes it without one, as it was.
 */
@Serializable
@SerialName("restore_folder")
data class RestoreFolder(
    val path: String,
    val from: String? = null,
) : Op {
    override val target: String? get() = null
}

/**
 * Renames an area, category or ID folder: [name] is its new name, which keeps its
 * Johnny.Decimal number (`42.01 Neu` for `42.01 Alt`); only the text after the number changes.
 * Everything below moves with it. Its folder note is renamed with it, and the note's first
 * heading too when it is the old name. The inverse names it back.
 *
 * With [renumber] it is the other way round: an ID folder gets another free number in
 * its category and keeps the text after it (`42.03 Alt` for `42.05 Alt`). Closing a category's gaps
 * is one plan of these.
 */
@Serializable
@SerialName("rename_folder")
data class RenameFolder(
    val path: String,
    val name: String,
    val renumber: Boolean = false,
) : Op {
    override val target: String? get() = null
}

/**
 * Names a folder note after its folder again: [from], the note's file
 * name since [folder] was renamed outside chiro, becomes `<folder name>.md`; frontmatter and body
 * stay as they are. One of chiro's own repairs: not undone, since the next sync would only name it
 * again.
 */
@Serializable
@SerialName("name_folder_note")
data class NameFolderNote(
    val folder: String,
    val from: String,
) : Op {
    override val target: String? get() = null
}

/** What an operation will do, as chiro works it out; reviews show this, never the client's own words. */
@Serializable
data class Effect(
    val op: Int,
    val doc: String?,
    val summary: String,
    val from: String? = null,
    val to: String? = null,
    val tierBefore: String? = null,
    val tierAfter: String? = null,
)

/** A reviewable set of operations: plan, review, approve, apply. */
@Serializable
data class Plan(
    val id: String,
    /** `user`, `client:<id>`, `mirror:<name>`, `rule:<name>` or `chiro`. */
    val by: String,
    val created: String,
    val ops: List<Op>,
    /** Hash of every file the plan touches, as it was when the plan was made: the drift check. */
    val before: Map<String, String>,
    val effects: List<Effect> = emptyList(),
    /** Things the reviewer should look at first: a looser tier, a held document, a bulk change. */
    val risks: List<String> = emptyList(),
) {
    val byClient: Boolean get() = by.startsWith("client:") || by.startsWith("mirror:")

    /**
     * Whether [other] is the same change as this plan: the same operations by the same
     * [by], made against the same files ([before]). The ids chiro gives a new note, an adopted or
     * imported file, a new id or a trash entry when a plan is made do not count; risks and
     * effects follow from the rest.
     */
    fun sameChange(other: Plan): Boolean =
        by == other.by && before == other.before && ops.map { it.unminted() } == other.ops.map { it.unminted() }
}

/** [this] without the ids [PlanEngine.propose] gives where the caller left them out. */
private fun Op.unminted(): Op =
    when (this) {
        is CreateNote -> copy(id = null)
        is Adopt -> copy(id = null)
        is ImportFile -> copy(id = null)
        is NewId -> copy(id = null)
        is Ocr -> copy(trash = null)
        is Unocr -> copy(trash = null)
        is RemoveFolder -> copy(trash = null)
        else -> this
    }

class PlanRejected(
    val reasons: List<String>,
) : Exception("plan rejected: ${reasons.joinToString("; ")}")

class StalePlan(
    val path: String,
) : Exception("plan is stale: $path changed since it was made; plan again")

class ExpiredPlan(
    val id: String,
) : Exception("plan $id expired before it was approved")

internal val planJson =
    Json {
        classDiscriminator = "op"
        encodeDefaults = false
        ignoreUnknownKeys = true
    }

internal fun JsonElement.toYamlValue(): Any? =
    when (this) {
        is JsonNull -> null
        is JsonPrimitive -> if (isString) content else booleanOrNull ?: longOrNull ?: doubleOrNull ?: content
        is JsonArray -> map { it.toYamlValue() }
        is JsonObject -> mapValues { it.value.toYamlValue() }
    }

internal fun Any?.toJsonElement(): JsonElement =
    when (this) {
        null -> JsonNull
        is Boolean -> JsonPrimitive(this)
        is Number -> JsonPrimitive(this)
        is List<*> -> JsonArray(map { it.toJsonElement() })
        is Map<*, *> -> JsonObject(entries.associate { (k, v) -> k.toString() to v.toJsonElement() })
        else -> JsonPrimitive(toString())
    }
