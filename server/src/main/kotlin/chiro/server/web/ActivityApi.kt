package chiro.server.web

import chiro.core.chat.ChatAgent
import chiro.core.classify.ClassifierView
import chiro.core.classify.CloudClassifier
import chiro.core.intake.Suggester
import chiro.core.journal.AuditLog
import chiro.core.journal.AuditRecord
import chiro.core.journal.ClassifyAnswer
import chiro.core.util.Ulid
import chiro.core.vault.Document
import chiro.core.vault.Location
import chiro.core.vault.VaultSnapshot
import io.ktor.http.HttpStatusCode
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.RoutingContext
import io.ktor.server.routing.get
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

/**
 * One request of a client in the audit log, as the Clients page shows it.
 * A cloud classifier call's records (what it sent, then what came back or why nothing did) come as
 * one entry; so does your decision on one of the client's approval requests, `by: user`.
 */
@Serializable
data class ActivityEntry(
    val ts: String,
    val request: String,
    val tool: String,
    /** For a classifier call: `answered` or `failed` once one is recorded, else `released`. */
    val decision: String,
    /** `user` for your decision on one of its approval requests; null for the client's own request. */
    val by: String? = null,
    val doc: String? = null,
    val docTitle: String? = null,
    val tier: String? = null,
    val results: Int? = null,
    val pages: String? = null,
    val approval: String? = null,
    val error: String? = null,
    /** The tool's arguments as the client gave them: data, never markup. */
    val args: JsonObject? = null,
    val reasons: List<String>? = null,
    /** For your decision: `once` or `hour`. */
    val scope: String? = null,
    val plan: String? = null,
    /** A classifier call: its model and what went out. */
    val model: String? = null,
    val files: Int? = null,
    val examples: Int? = null,
    val excerpts: Int? = null,
    val folders: Int? = null,
    /** A classifier call: each document it was about, what came back for it, and where it is now. */
    val documents: List<ClassifiedDoc>? = null,
    /** Whether what it sent can be read: false once pruned; null when nothing is kept for such a request. */
    val kept: Boolean? = null,
    /**
     * A classifier call: whether what came back can be read, as the model wrote it: false once
     * pruned; null when no reply is in the log (none came, or the call is older than keeping them).
     */
    val replyKept: Boolean? = null,
    /** A classifier call that got a reply: why the model stopped, and the tokens the call used. */
    val stopReason: String? = null,
    val inputTokens: Long? = null,
    val outputTokens: Long? = null,
)

/**
 * A document a classifier call was about. Where it is now is worked out when shown, never stored:
 * [taken] compares it with the answer.
 */
@Serializable
data class ClassifiedDoc(
    val id: String,
    /** Its title now; null when the vault no longer has it. */
    val title: String? = null,
    /** Where it is now: `inbox`, `filed`, `trash` or `gone`. */
    val now: String,
    /** Its ID folder now, when filed, as `12.02 Stadtwerke`. */
    val folder: String? = null,
    /** What the model answered: `id`, `sealed` (chiro then picked the ID inside) or `new`; null for no answer. */
    val kind: String? = null,
    /** The answer's code: `12.02`, `40-49`, `43`; for `new`, its category's. */
    val code: String? = null,
    /** The folder the code names now, as `12.02 Stadtwerke`; null when none does. */
    val folderName: String? = null,
    /** For `new`: the name the model gave the new ID. */
    val newName: String? = null,
    /** The answer was the rules' pick. */
    val agreed: Boolean = false,
    /** Whether it is filed where the answer said; null while it waits in the inbox, or without an answer. */
    val taken: Boolean? = null,
    /** What the model answered beside the folder, as it passed chiro's checks; none in older records. */
    val type: String? = null,
    val tags: List<String> = emptyList(),
    val answeredTitle: String? = null,
    val correspondent: String? = null,
    /** Fields whose value chiro dropped: not in the lists offered, or holding a placeholder. */
    val dropped: List<String> = emptyList(),
)

/**
 * What a request sent, or what came back from a model chiro called itself, from the copy chiro keeps, checked
 * against the SHA-256 the log recorded: `verified`, `mismatch` (the text is given all the same, to
 * read with care) or `gone`. Plain text, whatever it holds.
 */
@Serializable
data class KeptText(
    val request: String,
    val check: String,
    val text: String? = null,
    val sha256: String? = null,
)

/**
 * A client's requests in the audit log, what one of them sent and, for a call to the classifier's
 * or a chat's model, what came back: for the owner only. No MCP client, mirror or notes file gets any of it.
 */
internal fun Route.activityRoutes(context: OwnerContext) {
    get("/clients/{id}/activity") {
        val id = clientId(call.parameters["id"])
        val limit =
            call.request.queryParameters["limit"]
                ?.toIntOrNull()
                ?.coerceIn(1, 500) ?: 50
        val audit = context.vault.audit()
        val records = audit?.read().orEmpty().filter { belongsTo(it, id) }
        val requests =
            records
                .groupBy { it.request }
                .values
                .toList()
                .takeLast(limit)
                .reversed()
        val snapshot = context.snapshot()
        val folders = FolderNames(snapshot)
        val docs = snapshot.documents.filter { it.meta.id != null }.associateBy { it.meta.id!! }
        call.respond(
            requests.map { group ->
                val first = group.first()
                if (first.tool == CloudClassifier.TOOL) {
                    classifyEntry(
                        group,
                        docs,
                        folders,
                        audit?.isKept(
                            group.firstOrNull { it.releasedSha256 != null } ?: first,
                        ),
                        group.lastOrNull { it.responseSha256 != null }?.let { audit?.isReplyKept(it) },
                    )
                } else if (first.tool == ChatAgent.TOOL) {
                    modelCallEntry(
                        group,
                        audit?.isKept(group.firstOrNull { it.releasedSha256 != null } ?: first),
                        group.lastOrNull { it.responseSha256 != null }?.let { audit?.isReplyKept(it) },
                    )
                } else {
                    entry(first, docs, audit?.isKept(first))
                }
            },
        )
    }
    get("/clients/{id}/activity/{request}/sent") {
        val (audit, records) = ownRequest(context)
        val record = records.firstOrNull { it.releasedSha256 != null } ?: records.first()
        val kept =
            audit.kept(record)
                ?: throw ApiException(HttpStatusCode.NotFound, "chiro keeps no copy of what this request sent.")
        call.respond(keptText(record.request, kept, record.releasedSha256))
    }
    get("/clients/{id}/activity/{request}/reply") {
        val (audit, records) = ownRequest(context)
        val outcome =
            records.lastOrNull { it.responseSha256 != null } ?: throw ApiException(HttpStatusCode.NotFound, NO_REPLY)
        val kept = audit.reply(outcome) ?: throw ApiException(HttpStatusCode.NotFound, NO_REPLY)
        call.respond(keptText(outcome.request, kept, outcome.responseSha256))
    }
}

/**
 * The audit log and the records of the request in the path, when it is the client's own: never
 * another client's, nor your decisions.
 */
private fun RoutingContext.ownRequest(context: OwnerContext): Pair<AuditLog, List<AuditRecord>> {
    val id = clientId(call.parameters["id"])
    val request =
        call.parameters["request"]?.takeIf { Ulid.PATTERN.matches(it) }
            ?: throw ApiException(HttpStatusCode.NotFound, NO_REQUEST)
    val audit = context.vault.audit() ?: throw ApiException(HttpStatusCode.NotFound, NO_REQUEST)
    val records = audit.read().filter { it.request == request && it.by == "client:$id" }
    if (records.isEmpty()) throw ApiException(HttpStatusCode.NotFound, NO_REQUEST)
    return audit to records
}

private fun keptText(
    request: String,
    kept: AuditLog.Kept,
    sha256: String?,
) = KeptText(
    request = request,
    check =
        when {
            kept.text == null -> "gone"
            kept.verified -> "verified"
            else -> "mismatch"
        },
    text = kept.text,
    sha256 = sha256,
)

/** The client's own requests, and your decisions on its approval requests; nothing of any other client. */
private fun belongsTo(
    record: AuditRecord,
    id: String,
): Boolean = record.by == "client:$id" || (record.by == "user" && record.tool == "approve" && record.client == id)

private fun entry(
    r: AuditRecord,
    docs: Map<String, Document>,
    kept: Boolean?,
) = ActivityEntry(
    ts = r.ts,
    request = r.request,
    tool = r.tool,
    decision = r.decision,
    by = r.by.takeIf { it == "user" },
    doc = r.doc,
    docTitle = r.doc?.let { docs[it] }?.let { it.meta.title ?: it.fileName },
    tier = r.tier,
    results = r.results,
    pages = r.pages,
    approval = r.approval,
    error = r.error,
    args = r.args,
    reasons = r.reasons,
    scope = r.scope,
    plan = r.plan,
    kept = kept,
)

/**
 * A call to a chat's model as one entry: that the conversation's new part was sent, and what came
 * back or why nothing did. Which documents it read is in the chat's other requests, the tool calls.
 */
private fun modelCallEntry(
    group: List<AuditRecord>,
    kept: Boolean?,
    replyKept: Boolean?,
): ActivityEntry {
    val sent = group.firstOrNull { it.releasedSha256 != null }
    val outcome = group.lastOrNull { it.decision == ChatAgent.ANSWERED || it.decision == ChatAgent.FAILED }
    val first = sent ?: group.first()
    return ActivityEntry(
        ts = first.ts,
        request = first.request,
        tool = first.tool,
        decision = outcome?.decision ?: first.decision,
        error = outcome?.error,
        model = first.model,
        kept = if (sent != null) kept else null,
        replyKept = replyKept,
        stopReason = outcome?.stopReason,
        inputTokens = outcome?.inputTokens,
        outputTokens = outcome?.outputTokens,
    )
}

/** A classifier call's records as one entry: what was sent, and what came back or why nothing did. */
private fun classifyEntry(
    group: List<AuditRecord>,
    docs: Map<String, Document>,
    folders: FolderNames,
    kept: Boolean?,
    replyKept: Boolean?,
): ActivityEntry {
    val sent = group.firstOrNull { it.releasedSha256 != null }
    val outcome = group.lastOrNull { it.decision == CloudClassifier.ANSWERED || it.decision == CloudClassifier.FAILED }
    val first = sent ?: group.first()
    val answers =
        outcome
            ?.answers
            .orEmpty()
            .filter { it.doc != null }
            .associateBy { it.doc!! }
    val ids = (first.docs.orEmpty() + answers.keys).distinct()
    return ActivityEntry(
        ts = first.ts,
        request = first.request,
        tool = first.tool,
        decision = outcome?.decision ?: first.decision,
        error = outcome?.error,
        model = first.model,
        files = first.files,
        examples = first.examples,
        excerpts = first.excerpts,
        folders = first.folders,
        documents = ids.map { classified(it, docs[it], answers[it], folders) }.takeIf { it.isNotEmpty() },
        kept = if (sent != null) kept else null,
        replyKept = replyKept,
        stopReason = outcome?.stopReason,
        inputTokens = outcome?.inputTokens,
        outputTokens = outcome?.outputTokens,
    )
}

private fun classified(
    id: String,
    document: Document?,
    answer: ClassifyAnswer?,
    folders: FolderNames,
): ClassifiedDoc {
    val zone = document?.location?.zone
    val chain = document?.location?.chain.orEmpty()
    val filed = document != null && zone == Location.Zone.VAULT && document.location.id != null
    val kind =
        when {
            answer == null -> null
            answer.id == NEW -> "new"
            answer.id.contains('.') -> "id"
            else -> "sealed"
        }
    val code = if (kind == "new") answer?.category else answer?.id
    val taken =
        when {
            answer == null || !filed -> null
            kind == "id" -> ClassifierView.code(chain[2]) == answer.id
            kind == "sealed" -> chain.any { ClassifierView.code(it) == answer.id }
            else ->
                ClassifierView.code(chain[1]) == answer.category &&
                    chain[2].substringAfterLast('/').substringAfter(' ').equals(answer.name?.trim(), ignoreCase = true)
        }
    return ClassifiedDoc(
        id = id,
        title = document?.let { it.meta.title ?: it.fileName },
        now =
            when (zone) {
                null -> "gone"
                Location.Zone.INBOX -> "inbox"
                Location.Zone.TRASH -> "trash"
                else -> "filed"
            },
        folder = if (filed) chain[2].substringAfterLast('/') else null,
        kind = kind,
        code = code,
        folderName = code?.let { folders[it] },
        newName = answer?.name.takeIf { kind == "new" },
        agreed = answer != null && answer.chosen == answer.id && kind != "new",
        taken = taken,
        type = answer?.type,
        tags = answer?.tags.orEmpty(),
        answeredTitle = answer?.title,
        correspondent = answer?.correspondent,
        dropped = answer?.dropped.orEmpty(),
    )
}

/** Johnny.Decimal code → the folder's name now (`12.02` → `12.02 Stadtwerke`), for every folder the vault has. */
private class FolderNames(
    snapshot: VaultSnapshot,
) {
    private val names: Map<String, String> =
        Suggester
            .folders(snapshot)
            .map { Location.of(it) }
            .filter { it.zone == Location.Zone.VAULT }
            .flatMap { it.chain }
            .distinct()
            .associate { ClassifierView.code(it) to it.substringAfterLast('/') }

    operator fun get(code: String): String? = names[code]
}

private const val NEW = "new"

/** A client request that the audit log does not hold. */
private const val NO_REQUEST = "chiro has no record of this request."

/** A request whose records name no reply: none came, or the call is older than keeping them. */
private const val NO_REPLY = "The audit log holds no reply to this request."
