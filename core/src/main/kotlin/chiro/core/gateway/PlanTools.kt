package chiro.core.gateway

import chiro.core.clients.ApiClient
import chiro.core.plan.CreateNote
import chiro.core.plan.EditNote
import chiro.core.plan.Move
import chiro.core.plan.Op
import chiro.core.plan.Rename
import chiro.core.plan.SetMetadata
import chiro.core.plan.Trash
import chiro.core.text.NoteText
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/**
 * What an AI client may write, and how it says so:
 * operations it proposes as a plan, which you review and apply. The plan engine checks policy
 * (no loosening, no flags, no folders); this object reads the client's arguments and checks
 * what only the gateway knows: what the client can see.
 */
internal object PlanTools {
    /** Operations a client may propose. */
    val OPS = listOf("set_metadata", "move", "rename", "create_note", "edit_note", "trash")

    const val MAX_OPS = 50
    const val MAX_TEXT = 100_000

    /** A placeholder from a redacted answer: never written back into the vault. */
    val PLACEHOLDER =
        Regex(
            """<(PERSON|ADDRESS|DATE_OF_BIRTH|PHONE|EMAIL|IBAN|TAX_ID|SOCIAL_SECURITY|ID_NUMBER|LICENSE_PLATE|SECRET)_\d+>""",
        )

    /** May [client] propose plans at all (`write_mode`)? */
    fun writes(client: ApiClient): Boolean = client.writeMode != chiro.core.clients.WriteMode.NONE

    class Invalid(
        message: String,
    ) : Exception(message)

    /** The operations in [args], or [Invalid] for anything malformed or not a client's to propose. */
    fun parse(args: JsonObject): List<Op> {
        val list = args["operations"] as? JsonArray ?: throw Invalid("operations is required: a list of operations")
        if (list.isEmpty()) throw Invalid("operations is empty")
        if (list.size > MAX_OPS) throw Invalid("at most $MAX_OPS operations in one plan")
        return list.mapIndexed { i, element ->
            val o = element as? JsonObject ?: throw Invalid("operation ${i + 1} is not an object")
            val kind = o.text("op") ?: throw Invalid("operation ${i + 1} has no op")
            val op =
                when (kind) {
                    "set_metadata" -> {
                        val set = (o["set"] as? JsonObject).orEmpty()
                        val unset =
                            (o["unset"] as? JsonArray)
                                ?.map {
                                    (it as? JsonPrimitive)?.contentOrNull
                                        ?: throw Invalid(
                                            "operation ${i + 1}: unset lists keys, e.g. [\"correspondent\"]",
                                        )
                                }.orEmpty()
                        if (set.isEmpty() &&
                            unset.isEmpty()
                        ) {
                            throw Invalid("operation ${i + 1}: set or unset something")
                        }
                        SetMetadata(o.need("id", i), set, unset)
                    }
                    "move" -> Move(o.need("id", i), o.need("to", i))
                    "rename" -> Rename(o.need("id", i), o.need("name", i))
                    "trash" -> Trash(o.need("id", i))
                    "create_note" -> CreateNote(o.need("folder", i), o.need("title", i), o.text("body").orEmpty())
                    "edit_note" -> EditNote(o.need("id", i), o.need("body", i))
                    else -> throw Invalid("operation ${i + 1}: \"$kind\" is not one of ${OPS.joinToString()}")
                }
            val written = writtenText(op)
            if (written.length > MAX_TEXT) throw Invalid("operation ${i + 1} writes more than $MAX_TEXT characters")
            if (PLACEHOLDER.containsMatchIn(written)) {
                throw Invalid(
                    "operation ${i + 1} writes a placeholder such as <PERSON_1> back; placeholders stand for data you never saw",
                )
            }
            formatted(op)
        }
    }

    /**
     * [op] with the text it writes into a note as Markdown that keeps its formatting and nothing
     * else ([NoteText.formatted]), as a text a client adds to the inbox. A client can be talked into
     * writing anything by what it reads, and the note program acts on a note: Obsidian's Templater
     * runs a `<% … %>` when a new note appears, Dataview a `dataviewjs` block, and a picture is
     * fetched. The owner approves the plan, but approving shows a text, not what a plugin will do
     * with it. The plan holds the text as it will be written, so the owner sees what they approve.
     *
     * The whole text: an edit sends the note's complete new text, the owner's own markup in it too
     * (a link into the vault, a tag, code), and that is written the same way. The note's title is
     * made safe where it is written ([chiro.core.plan.PlanEngine]): in its head and its heading.
     */
    private fun formatted(op: Op): Op =
        when (op) {
            is CreateNote -> op.copy(body = NoteText.formatted(op.body))
            is EditNote -> op.copy(body = NoteText.formatted(op.body))
            else -> op
        }

    /** Everything an operation would write into the vault. */
    private fun writtenText(op: Op): String =
        when (op) {
            is SetMetadata -> op.set.values.joinToString("\n") { flat(it) }
            is Rename -> op.name
            is CreateNote -> op.title + "\n" + op.body
            is EditNote -> op.body
            is Move -> op.to
            else -> ""
        }

    private fun flat(e: JsonElement): String =
        when (e) {
            is JsonPrimitive -> e.contentOrNull.orEmpty()
            is JsonArray -> e.joinToString("\n") { flat(it) }
            is JsonObject -> e.values.joinToString("\n") { flat(it) }
        }

    private fun JsonObject.text(name: String): String? = (this[name] as? JsonPrimitive)?.contentOrNull

    private fun JsonObject.need(
        name: String,
        i: Int,
    ): String = text(name)?.takeIf { it.isNotBlank() } ?: throw Invalid("operation ${i + 1} needs $name")

    private fun JsonObject?.orEmpty(): JsonObject = this ?: JsonObject(emptyMap())

    val SPECS: List<ToolSpec> =
        listOf(
            ToolSpec(
                Gateway.PLAN_CHANGES,
                "Propose changes",
                "Propose changes to the archive as a plan. Use it only when the user asks you to change " +
                    "something. Nothing changes until the user reviews the plan in chiro's web app and applies it; " +
                    "no client can apply one. Operations: set_metadata (id; set and/or unset: title, date, " +
                    "correspondent, type, tags, and tier only to a stricter one), move (id, to), rename (id, name), " +
                    "trash (id), create_note (folder, title, body), edit_note (id, body: the complete new text, " +
                    "which replaces a Markdown note's text or the user's notes on another document; only for one " +
                    "you can read in full). A note's headings, bold, italics, lists, task boxes, quotes, tables and " +
                    "links to web pages stay; code, HTML, pictures, embeds, links into the archive, tags and other " +
                    "markup show as plain characters, so write them as prose. That holds for the whole text of an " +
                    "edit, the user's own markup in it too: tell the user before you edit a note that has some. " +
                    "Returns the plan's id; get_plan says where it stands.",
                // No additionalProperties: false at the top: clients written for the earlier schema send a
                // `summary`, which chiro never read and still ignores.
                buildJsonObject {
                    put("type", "object")
                    putJsonObject("properties") {
                        putJsonObject("operations") {
                            put("type", "array")
                            put("maxItems", MAX_OPS)
                            putJsonObject("items") {
                                put("type", "object")
                                putJsonObject("properties") {
                                    putJsonObject("op") {
                                        put("type", "string")
                                        putJsonArray("enum") { OPS.forEach { add(JsonPrimitive(it)) } }
                                        put("description", "The operation")
                                    }
                                    putJsonObject("id") {
                                        put("type", "string")
                                        put("description", "The document's id (every operation but create_note)")
                                    }
                                    putJsonObject("set") {
                                        put("type", "object")
                                        put(
                                            "description",
                                            "set_metadata: keys and values, e.g. {\"title\": \"…\", \"tags\": [\"…\"]}",
                                        )
                                    }
                                    putJsonObject("unset") {
                                        put("type", "array")
                                        putJsonObject("items") { put("type", "string") }
                                        put("description", "set_metadata: keys to remove, e.g. [\"correspondent\"]")
                                    }
                                    putJsonObject("to") {
                                        put("type", "string")
                                        put("description", "move: an ID folder's path or code")
                                    }
                                    putJsonObject("name") {
                                        put("type", "string")
                                        put("description", "rename: the new file name")
                                    }
                                    putJsonObject("folder") {
                                        put("type", "string")
                                        put("description", "create_note: an ID folder's path or code")
                                    }
                                    putJsonObject("title") {
                                        put("type", "string")
                                        put("description", "create_note: the note's title")
                                    }
                                    putJsonObject("body") {
                                        put("type", "string")
                                        put(
                                            "description",
                                            "create_note: the note's Markdown text. edit_note: the complete new " +
                                                "text, which replaces the old one, so keep what should stay",
                                        )
                                    }
                                }
                                putJsonArray("required") { add(JsonPrimitive("op")) }
                                // Every field parse reads is listed above.
                                put("additionalProperties", false)
                            }
                        }
                    }
                    putJsonArray("required") { add(JsonPrimitive("operations")) }
                },
            ),
            ToolSpec(
                Gateway.GET_PLAN,
                "Plan status",
                "Where a plan you proposed stands: pending (waits for the user's review), applied, or gone " +
                    "(rejected, expired after 24 hours, or stale because a file changed).",
                buildJsonObject {
                    put("type", "object")
                    putJsonObject("properties") {
                        putJsonObject("plan") {
                            put("type", "string")
                            put("description", "The plan's id")
                        }
                    }
                    putJsonArray("required") { add(JsonPrimitive("plan")) }
                    put("additionalProperties", false)
                },
            ),
        )
}
