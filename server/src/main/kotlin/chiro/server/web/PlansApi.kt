package chiro.server.web

import chiro.core.clients.ClientRegistry
import chiro.core.pii.InjectionWorker
import chiro.core.plan.AcceptEdit
import chiro.core.plan.Adopt
import chiro.core.plan.CreateFolder
import chiro.core.plan.CreateNote
import chiro.core.plan.EditNote
import chiro.core.plan.ExpiredPlan
import chiro.core.plan.ImportFile
import chiro.core.plan.Move
import chiro.core.plan.NewId
import chiro.core.plan.Ocr
import chiro.core.plan.Op
import chiro.core.plan.PairNotes
import chiro.core.plan.Plan
import chiro.core.plan.PlanEngine
import chiro.core.plan.PlanRejected
import chiro.core.plan.RemoveFolder
import chiro.core.plan.Rename
import chiro.core.plan.RenameFolder
import chiro.core.plan.Restore
import chiro.core.plan.RestoreFolder
import chiro.core.plan.SetMetadata
import chiro.core.plan.StalePlan
import chiro.core.plan.Trash
import chiro.core.plan.Unadopt
import chiro.core.plan.Unocr
import chiro.core.service.CloseGaps
import chiro.core.service.NotAnAttack
import chiro.core.vault.Document
import chiro.core.vault.Flags
import chiro.core.vault.Frontmatter
import chiro.core.vault.NotesMeta
import chiro.core.vault.VaultSnapshot
import io.ktor.http.HttpStatusCode
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import java.time.Instant
import java.time.LocalDate
import kotlin.io.path.readText

@Serializable
data class FieldChange(
    val key: String,
    val before: JsonElement? = null,
    val after: JsonElement? = null,
    val removed: Boolean = false,
)

@Serializable
data class OpView(
    val index: Int,
    val op: String,
    val doc: String? = null,
    val summary: String,
    val from: String? = null,
    val to: String? = null,
    val tierBefore: String? = null,
    val tierAfter: String? = null,
    val changes: List<FieldChange> = emptyList(),
    val noteBefore: String? = null,
    val noteAfter: String? = null,
    /** Trash, or a tier that gets looser: shown in red. */
    val danger: Boolean = false,
)

@Serializable
data class PlanView(
    val id: String,
    val by: String,
    val byName: String? = null,
    val byClient: Boolean,
    val title: String,
    val created: String,
    val expires: String,
    val risks: List<String>,
    val ops: List<OpView>,
    /** chiro's plan to flag documents `injection_suspect`: you can answer it "not an attack". */
    val flagsInjection: Boolean = false,
    /** Why the injection classifier flags them, where chiro kept it. */
    val why: List<InjectionWhy> = emptyList(),
)

/** Why the injection classifier flagged a document, for the owner only. */
@Serializable
data class InjectionWhy(
    val doc: String,
    val title: String? = null,
    /** A PDF's page (from 1); null for its notes or a document that is one text. */
    val page: Int? = null,
    val notes: Boolean = false,
    /** The classifier's score of that page, from 0 (harmless) to 1 (an attack). */
    val score: Double,
    /** The passage of about 40 words it rates highest, and that score. */
    val passage: String,
    val passageScore: Double,
    /** The passage reads like OCR noise or a table: often a false alarm. */
    val garbled: Boolean = false,
)

/** What chiro kept of why the classifier flagged [id], as the owner API shows it. */
internal fun injectionWhy(
    context: OwnerContext,
    id: String,
    title: String?,
): InjectionWhy? =
    InjectionWorker.evidence(context.vault.vault, id)?.let {
        InjectionWhy(id, title, it.page, it.notes, it.score, it.passage, it.passageScore, it.garbled)
    }

@Serializable
data class AppliedPlan(
    val plan: String,
    val by: String,
    val byName: String? = null,
    val ts: String,
    val summary: List<String>,
    val undoable: Boolean,
)

@Serializable
data class PlanHolder(
    val plan: PlanView? = null,
)

@Serializable
data class EditRequest(
    val title: String? = null,
    val date: String? = null,
    val correspondent: String? = null,
    val type: String? = null,
    val tags: List<String>? = null,
    /** A tier of the document's own; "" removes it. */
    val tier: String? = null,
    /** An ID folder to move it to. */
    val folder: String? = null,
    /** A new file name, extension included. */
    val name: String? = null,
)

@Serializable
data class NoteRequest(
    val body: String,
)

/** Several flagged documents answered "not an attack" at once: chiro's flag plans, documents, or both. */
@Serializable
data class NotAnAttackRequest(
    val plans: List<String> = emptyList(),
    val docs: List<String> = emptyList(),
)

/** An empty area, category or ID folder to delete. */
@Serializable
data class RemoveFolderRequest(
    val folder: String,
)

/** A folder to rename: its new name, number included, which keeps its number. */
@Serializable
data class RenameFolderRequest(
    val folder: String,
    val name: String,
)

/**
 * A new folder in [parent] ("" for a new area, an area for a category, a category for an ID),
 * named [name] with its number. [tier] null or "" lets it inherit.
 */
@Serializable
data class CreateFolderRequest(
    val parent: String = "",
    val name: String,
    val tier: String? = null,
)

@Serializable
data class NewNoteRequest(
    val folder: String,
    val title: String,
    val body: String = "",
)

/**
 * Plans: what waits for review, rendered by chiro; apply,
 * reject, undo; the owner's own edits, which are plans like any other (by `user`).
 */
internal fun Route.planRoutes(context: OwnerContext) {
    get("/plans") {
        val snapshot = context.snapshot()
        call.respond(
            context.vault
                .pendingPlans()
                .sortedBy { it.created }
                .map { planView(context, snapshot, it) },
        )
    }
    get("/plans/{id}") {
        val snapshot = context.snapshot()
        val plan =
            context.vault.plan(planId(call.parameters["id"])) ?: throw ApiException(HttpStatusCode.NotFound, GONE)
        call.respond(planView(context, snapshot, plan))
    }
    post("/plans/{id}/apply") {
        val id = planId(call.parameters["id"])
        context.vault.plan(id) ?: throw ApiException(HttpStatusCode.NotFound, GONE)
        val applied = applying { context.vault.applyPlan(id) }
        call.respond(Done(message = "Applied ${applied.events.size} change(s)." + droppedNote(applied.dropped.size)))
    }
    post("/plans/{id}/reject") {
        val id = planId(call.parameters["id"])
        context.vault.plan(id) ?: throw ApiException(HttpStatusCode.NotFound, GONE)
        context.vault.reject(id)
        call.respond(Done(message = "Rejected; nothing changed."))
    }
    // Every plan you made yourself, oldest first; a client's plan is applied only on its own.
    post("/plans/apply-mine") {
        val mine =
            context.vault
                .pendingPlans()
                .filter { !it.byClient }
                .sortedWith(compareBy({ it.created }, { it.id }))
        var applied = 0
        val dropped = mutableSetOf<String>()
        val failed = mutableListOf<String>()
        for (plan in mine) {
            // An earlier plan of these did all this one would do, and dropped it.
            if (plan.id in dropped) continue
            try {
                dropped +=
                    context.vault
                        .applyPlan(plan.id)
                        .dropped
                        .map { it.id }
                applied++
            } catch (e: Exception) {
                failed += "${plan.id.takeLast(6)}: ${(refusal(e) ?: e).message}"
            }
        }
        call.respond(
            Done(
                ok = failed.isEmpty(),
                message =
                    "Applied $applied of ${mine.size} plan(s)." + droppedNote(dropped.size) +
                        if (failed.isEmpty()) "" else " Not applied: ${failed.joinToString("; ")}",
            ),
        )
    }
    // Chiro's flag plan answered "not an attack": its documents are cleared, the plan dropped.
    post("/plans/{id}/not-an-attack") {
        val id = planId(call.parameters["id"])
        val plan = context.vault.plan(id) ?: throw ApiException(HttpStatusCode.NotFound, GONE)
        val docs = injectionFlagged(plan)
        if (docs.isEmpty()) {
            throw ApiException(HttpStatusCode.Conflict, "This is not chiro's plan to flag documents injection_suspect.")
        }
        call.respond(notAnAttack(context, emptyList(), planned = docs))
    }
    // Not an attack, several at once: the files you ticked, as one plan of yours with one undo. Each named
    // plan must be chiro's flag plan and each named document carry a flag you can clear; else nothing changes.
    post("/not-an-attack") {
        val request = call.receive<NotAnAttackRequest>()
        if (request.plans.isEmpty() && request.docs.isEmpty()) {
            throw ApiException(
                HttpStatusCode.BadRequest,
                "Pick the flag plans or the documents that are not an attack.",
            )
        }
        val fromPlans =
            request.plans.distinct().flatMap { id ->
                val plan =
                    context.vault.plan(planId(id))
                        ?: throw ApiException(
                            HttpStatusCode.NotFound,
                            "Plan $id is gone: it was applied, rejected or it expired.",
                        )
                injectionFlagged(plan).ifEmpty {
                    throw ApiException(
                        HttpStatusCode.Conflict,
                        "Plan $id is not chiro's plan to flag documents injection_suspect.",
                    )
                }
            }
        val snapshot = context.snapshot()
        val fromDocs =
            request.docs.distinct().map { id ->
                val document = context.document(snapshot, id)
                if (Flags.CLEARABLE.keys.none { it in document.meta.flags }) {
                    throw ApiException(
                        HttpStatusCode.Conflict,
                        "${document.fileName} is not flagged ${Flags.CLEARABLE.keys.joinToString(" or ")}.",
                    )
                }
                document.meta.id!!
            }
        call.respond(notAnAttack(context, fromDocs.distinct(), planned = fromPlans.distinct()))
    }
    post("/plans/reject-all") {
        val plans = context.vault.pendingPlans()
        plans.forEach { context.vault.reject(it.id) }
        call.respond(Done(message = "Rejected ${plans.size} plan(s)."))
    }
    post("/plans/{id}/undo") {
        val id = planId(call.parameters["id"])
        val plan =
            proposing {
                try {
                    context.vault.undo(id)
                } catch (e: IllegalArgumentException) {
                    throw ApiException(HttpStatusCode.Conflict, e.message ?: "There is nothing to undo.")
                }
            }
        call.respond(planView(context, context.snapshot(), plan))
    }
    get("/history") {
        val limit =
            call.request.queryParameters["limit"]
                ?.toIntOrNull()
                ?.coerceIn(1, 500) ?: 60
        val snapshot = context.snapshot()
        val docs = snapshot.documents.associateBy { it.meta.id }
        val clients = ClientRegistry.of(snapshot)
        call.respond(
            context.vault.appliedPlans().takeLast(limit).reversed().map { record ->
                AppliedPlan(
                    record.plan,
                    record.by,
                    byName(record.by, clients),
                    record.ts,
                    record.ops.map { describe(it, docs) },
                    record.inverse.isNotEmpty(),
                )
            },
        )
    }

    // The owner's own changes to a document: a plan, shown before it is applied.
    post("/documents/{id}/edit") {
        val snapshot = context.snapshot()
        val document = context.document(snapshot, call.parameters["id"].orEmpty())
        val request = call.receive<EditRequest>()
        val ops = editOps(context, snapshot, document, request)
        if (ops.isEmpty()) throw ApiException(HttpStatusCode.BadRequest, "There is nothing to change.")
        val plan = proposing { context.vault.propose(ops, by = "user") }
        call.respond(planView(context, context.snapshot(), plan))
    }
    post("/documents/{id}/trash") {
        val snapshot = context.snapshot()
        val document = context.document(snapshot, call.parameters["id"].orEmpty())
        val plan = proposing { context.vault.propose(listOf(Trash(document.meta.id!!)), by = "user") }
        call.respond(planView(context, context.snapshot(), plan))
    }
    post("/documents/{id}/restore") {
        val snapshot = context.snapshot()
        val document = context.document(snapshot, call.parameters["id"].orEmpty())
        val plan = proposing { context.vault.propose(listOf(Restore(document.meta.id!!)), by = "user") }
        call.respond(planView(context, context.snapshot(), plan))
    }
    post("/documents/{id}/notes") {
        val snapshot = context.snapshot()
        val document = context.document(snapshot, call.parameters["id"].orEmpty())
        val body = call.receive<NoteRequest>().body
        if (body.length > 1_000_000) {
            throw ApiException(
                HttpStatusCode.BadRequest,
                "The note is too long: it may have at most a million characters.",
            )
        }
        val plan = proposing { context.vault.propose(listOf(EditNote(document.meta.id!!, body)), by = "user") }
        call.respond(planView(context, context.snapshot(), plan))
    }
    // An empty folder, by a plan you see first; its folder note goes to the trash.
    post("/folders/remove") {
        val snapshot = context.snapshot()
        val folder = context.folder(snapshot, call.receive<RemoveFolderRequest>().folder)
        val plan = proposing { context.vault.propose(listOf(RemoveFolder(folder)), by = "user") }
        call.respond(planView(context, context.snapshot(), plan))
    }
    // An area, category or ID folder gets a new name after its number; a plan you see first.
    post("/folders/rename") {
        val snapshot = context.snapshot()
        val request = call.receive<RenameFolderRequest>()
        val folder = context.folder(snapshot, request.folder)
        val plan =
            proposing { context.vault.propose(listOf(RenameFolder(folder, folderName(request.name))), by = "user") }
        call.respond(planView(context, context.snapshot(), plan))
    }
    // A category's ID folders numbered from .01 again, closing its gaps; a plan you see first.
    post("/folders/close-gaps") {
        val snapshot = context.snapshot()
        val folder = context.folder(snapshot, call.receive<RemoveFolderRequest>().folder)
        val plan =
            proposing {
                val proposal = CloseGaps.propose(context.vault.vault, snapshot, folder, context.vault.pendingPlans())
                context.vault.propose(proposal.ops, by = "user", risks = proposal.risks)
            }
        call.respond(planView(context, context.snapshot(), plan))
    }
    // A new area, category or ID folder, with the number you choose; a plan you see first.
    post("/folders/create") {
        val snapshot = context.snapshot()
        val request = call.receive<CreateFolderRequest>()
        val parent =
            request.parent
                .trim()
                .trim('/')
                .takeIf { it.isNotEmpty() }
                ?.let { context.folder(snapshot, it) }
        val name = folderName(request.name)
        val tier = request.tier?.trim()?.ifEmpty { null }
        val policies = context.policies(snapshot)
        if (tier != null && !policies.isKnown(tier)) throw OwnerContext.noTier(policies, tier)
        val path = if (parent == null) name else "$parent/$name"
        val plan = proposing { context.vault.propose(listOf(CreateFolder(path, tier)), by = "user") }
        call.respond(planView(context, context.snapshot(), plan))
    }
    post("/notes") {
        val snapshot = context.snapshot()
        val request = call.receive<NewNoteRequest>()
        val folder = context.folder(snapshot, request.folder)
        val plan =
            proposing {
                context.vault.propose(listOf(CreateNote(folder, request.title.trim(), request.body)), by = "user")
            }
        call.respond(planView(context, context.snapshot(), plan))
    }
}

/** A folder's name as typed: one name, never a path. */
private fun folderName(name: String): String {
    val clean = name.trim()
    if (clean.isEmpty()) throw ApiException(HttpStatusCode.BadRequest, "A folder needs a name.")
    if ('/' in clean || '\\' in clean) throw ApiException(HttpStatusCode.BadRequest, "A folder's name has no / in it.")
    return clean
}

/** The operations an edit of [document] needs: changed metadata, a move, a rename. */
private fun editOps(
    context: OwnerContext,
    snapshot: VaultSnapshot,
    document: Document,
    r: EditRequest,
): List<Op> {
    val id = document.meta.id ?: throw ApiException(HttpStatusCode.Conflict, "The document has no notes file yet.")
    val meta = document.meta
    val set = LinkedHashMap<String, JsonElement>()
    val unset = mutableListOf<String>()

    fun text(
        key: String,
        value: String?,
        current: String?,
    ) {
        val v = value?.trim() ?: return
        if (v == (current ?: "")) return
        if (v.isEmpty()) unset += key else set[key] = JsonPrimitive(v)
    }
    text("title", r.title, meta.title)
    r.date?.trim()?.let { d ->
        if (d.isNotEmpty()) {
            runCatching { LocalDate.parse(d) }.getOrNull()
                ?: throw ApiException(HttpStatusCode.BadRequest, DATE)
        }
        if (d != (meta.date?.toString() ?: "")) {
            if (d.isEmpty()) {
                unset += "date"
            } else {
                set["date"] = JsonPrimitive(d)
                set["date_source"] = JsonPrimitive("document")
            }
        }
    }
    text("correspondent", r.correspondent, meta.correspondent)
    text("type", r.type, meta.type)
    r.tags?.let { tags ->
        val clean = tags.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        if (clean != meta.tags) {
            if (clean.isEmpty()) unset += "tags" else set["tags"] = JsonArray(clean.map { JsonPrimitive(it) })
        }
    }
    r.tier?.trim()?.let { t ->
        if (t != (meta.tier ?: "")) {
            if (t.isEmpty()) {
                unset += "tier"
            } else {
                val policies = context.policies(snapshot)
                if (!policies.isKnown(t)) throw OwnerContext.noTier(policies, t)
                set["tier"] = JsonPrimitive(t)
            }
        }
    }
    val ops = mutableListOf<Op>()
    if (set.isNotEmpty() || unset.isNotEmpty()) ops += SetMetadata(id, set, unset)
    r.folder?.trim()?.trim('/')?.takeIf { it.isNotEmpty() && it != document.location.folder }?.let {
        ops += Move(id, context.folder(snapshot, it))
    }
    r.name
        ?.trim()
        ?.takeIf { it.isNotEmpty() && it != document.fileName }
        ?.let { ops += Rename(id, it) }
    return ops
}

/** The documents [plan] flags `injection_suspect`, when it is chiro's plan for nothing else; else none. */
internal fun injectionFlagged(plan: Plan): List<String> {
    val docs = plan.ops.mapNotNull { (it as? SetMetadata)?.doc }.toSet()
    return if (plan.by == "chiro" &&
        plan.ops.isNotEmpty() &&
        plan.ops.all { NotAnAttack.flagsOnly(it, docs) }
    ) {
        docs.toList()
    } else {
        emptyList()
    }
}

/** Your decision that [docs] are no attack, applied at once. */
internal fun notAnAttack(
    context: OwnerContext,
    docs: List<String>,
    planned: List<String> = emptyList(),
): Done {
    val decided =
        applying {
            try {
                NotAnAttack.decide(context.vault, docs, planned)
            } catch (e: IllegalArgumentException) {
                throw ApiException(
                    HttpStatusCode.BadRequest,
                    e.message ?: "This document is not in the vault (any more).",
                )
            }
        }
    val n = (docs + planned).distinct().size
    return Done(
        message =
            "Not an attack: ${if (n == 1) "the document is" else "$n documents are"} cleared, and no check flags " +
                "${if (n == 1) "it" else "them"} again while the file stays the same. Undo it under Plans, applied.",
    )
}

/** What an apply says of the waiting plans it made moot and dropped; nothing when none. */
private fun droppedNote(n: Int): String =
    when (n) {
        0 -> ""
        1 -> " Another plan had nothing left to do and is gone."
        else -> " $n other plans had nothing left to do and are gone."
    }

/** Runs a proposal; a refusal becomes a 409 with the engine's reasons. */
internal inline fun <T> proposing(block: () -> T): T =
    try {
        block()
    } catch (e: PlanRejected) {
        throw ApiException(HttpStatusCode.Conflict, reasons(e))
    }

/**
 * The engine's reasons for the owner, who filled in a form and never saw its operations: without
 * the "operation N: " each starts with, each once, as sentences.
 */
internal fun reasons(e: PlanRejected): String = sentences(e.reasons.map { it.replace(PlanEngine.OPERATION, "") })

private inline fun <T> applying(block: () -> T): T =
    try {
        block()
    } catch (e: Exception) {
        throw refusal(e) ?: e
    }

/** Why a plan is not applied: it is out of date, it expired, or the engine refuses it; null for anything else. */
private fun refusal(e: Exception): ApiException? =
    when (e) {
        is StalePlan ->
            ApiException(
                HttpStatusCode.Conflict,
                "This plan is out of date: ${e.path} changed since it was made. Reject it, and make the change " +
                    "again if you still want it.",
            )
        is ExpiredPlan ->
            ApiException(
                HttpStatusCode.Gone,
                "This plan expired: a plan that is not applied within ${PlanEngine.MAX_AGE.toHours()} hours expires.",
            )
        is PlanRejected -> ApiException(HttpStatusCode.Conflict, reasons(e))
        else -> null
    }

/** A plan the owner names that is not there (any more). */
private const val GONE = "This plan is gone: it was applied, rejected or it expired."

/** How a date is written, the same in every form. */
internal const val DATE = "Write the date as YYYY-MM-DD."

private fun planId(value: String?): String =
    value?.takeIf { OwnerContext.ID.matches(it) } ?: throw ApiException(HttpStatusCode.NotFound, GONE)

private fun byName(
    by: String,
    clients: ClientRegistry,
): String? =
    when {
        by == "user" -> "you"
        by == "chiro" -> "chiro"
        by.startsWith("client:") -> clients.find(by.removePrefix("client:"))?.name?.let { "$it (client)" }
        // A device's change through a mirror that writes back.
        by.startsWith("mirror:") -> "mirror ${by.removePrefix("mirror:")}"
        else -> null
    }

/** chiro's rendering of [plan] for review: never a client's own words about it. */
internal fun planView(
    context: OwnerContext,
    snapshot: VaultSnapshot,
    plan: Plan,
): PlanView {
    val docs = snapshot.documents.associateBy { it.meta.id }
    val effects = plan.effects.groupBy { it.op }
    val ops =
        plan.ops.mapIndexed { i, op ->
            val own = effects[i].orEmpty()
            val first = own.firstOrNull()
            val document = op.target?.let { docs[it] }
            val raw = document?.meta?.raw.orEmpty()
            val changes =
                when (op) {
                    is SetMetadata ->
                        op.set.map { (k, v) -> FieldChange(k, raw[k]?.let(::toJson), v) } +
                            op.unset
                                .filter { it in raw && !it.startsWith(NotesMeta.SUGGESTED) }
                                .map { FieldChange(it, toJson(raw[it]), removed = true) }
                    is Adopt ->
                        op.set.filterKeys { !it.startsWith(NotesMeta.SUGGESTED) }.map { (k, v) ->
                            FieldChange(k, after = v)
                        }
                    is ImportFile -> op.set.map { (k, v) -> FieldChange(k, after = v) }
                    else -> emptyList()
                }
            val (noteBefore, noteAfter) =
                when (op) {
                    // Both trimmed: a device's Markdown keeps its blank line after the frontmatter.
                    is EditNote -> (document?.let { notesText(context, it) } ?: "") to op.body.trim()
                    is CreateNote -> "" to op.body
                    // The text an import's notes file starts with: a mail's, beside its original.
                    is ImportFile ->
                        op.text
                            ?.trim()
                            ?.ifEmpty { null }
                            ?.let { "" to it } ?: (null to null)
                    else -> null to null
                }
            val looser =
                first?.tierBefore != null &&
                    first.tierAfter != null &&
                    context.policies(snapshot).let { p -> p.rank(first.tierAfter!!) < p.rank(first.tierBefore!!) }
            OpView(
                index = i,
                op = name(op),
                doc = op.target?.takeIf { it in docs },
                summary =
                    if (op is SetMetadata) {
                        metadataSummary(op, document)
                    } else {
                        own.joinToString("; ") { it.summary }.ifEmpty { name(op).replace('_', ' ') }
                    },
                from = first?.from,
                to = first?.to,
                tierBefore = first?.tierBefore,
                tierAfter = first?.tierAfter,
                changes = changes,
                noteBefore = noteBefore,
                noteAfter = noteAfter,
                danger = op is Trash || op is RemoveFolder || looser || (op is RenameFolder && plan.risks.isNotEmpty()),
            )
        }
    val targets = plan.ops.mapNotNull { it.target }.distinct()
    val title =
        when {
            targets.size == 1 && docs[targets.single()] != null ->
                docs[targets.single()]!!.let { it.meta.title ?: it.fileName }
            targets.size == 1 -> plan.effects.firstOrNull()?.summary ?: "1 document"
            // A folder's own plan: no document in it.
            targets.isEmpty() && plan.ops.size == 1 && plan.ops[0] is RemoveFolder ->
                "Delete folder ${(plan.ops[0] as RemoveFolder).path.substringAfterLast('/')}"
            targets.isEmpty() && plan.ops.size == 1 && plan.ops[0] is RestoreFolder ->
                "Restore folder ${(plan.ops[0] as RestoreFolder).path.substringAfterLast('/')}"
            // A folder renamed or made.
            // A category's gaps closed.
            targets.isEmpty() && plan.ops.isNotEmpty() && plan.ops.all { it is RenameFolder && it.renumber } ->
                (plan.ops[0] as RenameFolder).let {
                    "Close the gaps in ${it.path.substringBeforeLast('/').substringAfterLast('/')}: " +
                        "${plan.ops.size} folder${if (plan.ops.size == 1) "" else "s"} renumbered"
                }
            targets.isEmpty() && plan.ops.size == 1 && plan.ops[0] is RenameFolder ->
                (plan.ops[0] as RenameFolder).let { "Rename folder ${it.path.substringAfterLast('/')} to ${it.name}" }
            targets.isEmpty() && plan.ops.size == 1 && plan.ops[0] is CreateFolder ->
                "Create folder ${(plan.ops[0] as CreateFolder).path.substringAfterLast('/')}"
            targets.isEmpty() -> plan.effects.firstOrNull()?.summary ?: "${plan.ops.size} changes"
            else -> "${targets.size} documents"
        }
    return PlanView(
        id = plan.id,
        by = plan.by,
        byName = byName(plan.by, ClientRegistry.of(snapshot)),
        byClient = plan.byClient,
        title = title,
        created = plan.created,
        expires =
            runCatching { Instant.parse(plan.created).plus(PlanEngine.MAX_AGE).toString() }
                .getOrDefault(plan.created),
        risks = plan.risks,
        flagsInjection = injectionFlagged(plan).isNotEmpty(),
        why =
            injectionFlagged(plan).mapNotNull { id ->
                injectionWhy(context, id, docs[id]?.let { it.meta.title ?: it.fileName })
            },
        ops = ops,
    )
}

/** "set title, date on X; clears the inbox suggestion": chiro's words, without the suggestion's many keys. */
private fun metadataSummary(
    op: SetMetadata,
    document: Document?,
): String {
    val keys = (op.set.keys + op.unset).distinct()
    val shown = keys.filterNot { it.startsWith(NotesMeta.SUGGESTED) || it == "status" }
    val name = document?.fileName ?: op.doc
    val inbox = keys.any { it.startsWith(NotesMeta.SUGGESTED) || it == "status" }
    return buildString {
        append(if (shown.isEmpty()) "change $name" else "set ${shown.joinToString()} on $name")
        if (inbox && op.unset.contains("status")) append("; clears the inbox state and suggestion")
        if (inbox && op.set.containsKey("status")) append("; puts it back in the inbox with its suggestion")
    }
}

/** The text an `edit_note` replaces: a Markdown document's body, or a notes file's `## Notes` section. */
private fun notesText(
    context: OwnerContext,
    document: Document,
): String? {
    val path = document.notesPath ?: return null
    val text =
        runCatching {
            context.vault.vault
                .resolve(path)
                .readText()
        }.getOrNull() ?: return null
    val body = runCatching { Frontmatter.parse(text)?.body }.getOrNull() ?: text
    if (document.kind == Document.Kind.MARKDOWN) return body.trim()
    val lines = body.lines()
    val start = lines.indexOfFirst { it.trim() == "## Notes" }
    if (start < 0) return ""
    val end = (start + 1 until lines.size).firstOrNull { lines[it].startsWith("## ") } ?: lines.size
    return lines.subList(start + 1, end).joinToString("\n").trim()
}

private fun name(op: Op): String =
    when (op) {
        is SetMetadata -> "set_metadata"
        is Move -> "move"
        is Rename -> "rename"
        is Trash -> "trash"
        is Restore -> "restore"
        is CreateNote -> "create_note"
        is EditNote -> "edit_note"
        is Adopt -> "adopt"
        is ImportFile -> "import"
        is Unadopt -> "unadopt"
        is Ocr -> "ocr"
        is Unocr -> "unocr"
        is PairNotes -> "pair"
        is NewId -> "new_id"
        is AcceptEdit -> "accept_edit"
        is CreateFolder -> "create_folder"
        is RemoveFolder -> "remove_folder"
        is RestoreFolder -> "restore_folder"
        is RenameFolder -> if (op.renumber) "renumber_folder" else "rename_folder"
        else -> op::class.simpleName ?: "op"
    }

/** One line for an applied operation, with the document's title as it is now. */
private fun describe(
    op: Op,
    docs: Map<String?, Document>,
): String {
    val title = op.target?.let { docs[it] }?.let { it.meta.title ?: it.fileName } ?: op.target ?: ""
    return when (op) {
        is Move -> "move $title to ${op.to.trimEnd('/').substringAfterLast('/')}"
        is Rename -> "rename $title to ${op.name}"
        is SetMetadata -> "set ${(op.set.keys + op.unset).filterNot {
            it.startsWith(
                NotesMeta.SUGGESTED,
            )
        }.joinToString()} on $title"
        is Trash -> "trash $title"
        is Restore -> "restore $title"
        is CreateNote -> "create note \"${op.title}\""
        is EditNote -> "edit the notes of $title"
        is ImportFile -> "import ${op.name}"
        is Adopt -> "adopt ${op.path.substringAfterLast('/')}"
        is CreateFolder -> "create folder ${op.path.substringAfterLast('/')}"
        is RemoveFolder -> "delete folder ${op.path.substringAfterLast('/')}"
        is RestoreFolder -> "restore folder ${op.path.substringAfterLast('/')}"
        is RenameFolder ->
            if (op.renumber) {
                "renumber folder ${op.path.substringAfterLast('/')} to ${op.name.substringBefore(' ')}"
            } else {
                "rename folder ${op.path.substringAfterLast('/')} to ${op.name}"
            }
        is Ocr -> "OCR $title"
        is Unocr -> "undo the OCR of $title"
        else -> "${name(op).replace('_', ' ')} $title"
    }
}
