package chiro.server.web

import chiro.core.approval.ApprovalRequest
import chiro.core.intake.Filing
import chiro.core.intake.ImportMapping
import chiro.core.intake.Importer
import chiro.core.intake.Inbox
import chiro.core.vault.JohnnyDecimal
import chiro.core.vault.Location
import chiro.server.nextStep
import chiro.server.recordDecision
import io.ktor.http.HttpStatusCode
import io.ktor.server.request.receive
import io.ktor.server.request.receiveChannel
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.utils.io.jvm.javaio.toInputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import java.nio.file.Files
import java.time.LocalDate

@Serializable
data class Suggestion(
    val folder: String? = null,
    val newFolder: Boolean = false,
    val title: String? = null,
    val date: String? = null,
    val correspondent: String? = null,
    val type: String? = null,
    val tags: List<String> = emptyList(),
    val by: String? = null,
)

@Serializable
data class InboxDoc(
    val doc: DocSummary,
    /** It has its notes file and suggestion; a file that just came in has neither for a moment. */
    val adopted: Boolean,
    val suggestion: Suggestion? = null,
    val ocr: Boolean? = null,
    val pages: Int? = null,
    val size: Long? = null,
)

@Serializable
data class InboxAnswer(
    val documents: List<InboxDoc>,
    /** Every ID folder, for the folder field. */
    val folders: List<String>,
    /** Every category, where a new ID may go. */
    val categories: List<String>,
    val tiers: List<String>,
)

@Serializable
data class FileRequest(
    val folder: String,
    val title: String,
    val date: String,
    val correspondent: String? = null,
    val type: String? = null,
    val tags: List<String> = emptyList(),
    /** The tier of a new ID folder; null: it inherits its category's. */
    val folderTier: String? = null,
)

@Serializable
data class FileAnswer(
    val plan: PlanView,
    /** Applied at once; false when the plan has risks and waits for you. */
    val applied: Boolean,
    val message: String? = null,
)

@Serializable
data class DecideRequest(
    val action: String,
)

@Serializable
data class ApprovalView(
    val id: String,
    val client: String,
    val clientName: String,
    val doc: String,
    val docTitle: String? = null,
    val pages: String? = null,
    val tier: String,
    val reasons: List<String>,
    val redacted: Boolean,
    val created: String,
    val expires: String,
    val status: String,
    val scope: String? = null,
    val decided: String? = null,
    val flagged: Boolean,
    /** Exactly what the client would get, while the request waits. */
    val payload: String? = null,
    /** `read`, a document's text, or `reveal`, values in clear. */
    val kind: String = ApprovalRequest.READ,
    /** For `reveal`: the placeholders whose values it would show. */
    val placeholders: List<String>? = null,
    /** For `reveal`: the client's trust, `cloud` or `local`. */
    val trust: String? = null,
    /** Whether "this client for an hour" may be chosen: never for flagged documents or values in clear. */
    val hourAllowed: Boolean = true,
)

/** The inbox and the approval requests: what waits for the owner. */
internal fun Route.inboxRoutes(context: OwnerContext) {
    get("/inbox") {
        val snapshot = context.snapshot()
        val policies = context.policies(snapshot)
        val resolver = context.resolver(snapshot)
        val documents =
            snapshot.documents
                .filter { it.location.zone == Location.Zone.INBOX }
                .sortedBy { it.path }
                .map { d ->
                    val s = d.meta.suggestion
                    InboxDoc(
                        doc = summary(d, resolver),
                        adopted = d.notesPath != null && d.meta.id != null,
                        suggestion =
                            s.takeIf { it.isNotEmpty() }?.let {
                                // Made before its folder was renamed: the folder with its number now.
                                val folder =
                                    it["path"]?.toString()?.let { p ->
                                        JohnnyDecimal.current(context.vault.vault, p)
                                    }
                                Suggestion(
                                    folder = folder,
                                    newFolder =
                                        it["new_folder"] == true &&
                                            folder?.let { f -> !Files.isDirectory(context.vault.vault.resolve(f)) } !=
                                            false,
                                    title = it["title"]?.toString(),
                                    date = it["date"]?.toString(),
                                    correspondent = it["correspondent"]?.toString(),
                                    type = it["type"]?.toString(),
                                    tags = (it["tags"] as? List<*>)?.map { t -> t.toString() }.orEmpty(),
                                    by = it["by"]?.toString(),
                                )
                            },
                        ocr = d.meta.ocr,
                        pages = (d.meta.raw["pages"] as? Number)?.toInt(),
                        size = runCatching { Files.size(context.vault.vault.resolve(d.path)) }.getOrNull(),
                    )
                }
        val folders = folderPaths(snapshot)
        call.respond(
            InboxAnswer(
                documents,
                folders.filter { Location.of(it).id != null },
                folders.filter { Location.of(it).let { l -> l.category != null && l.id == null } },
                policies.tiers.dropLast(0).map { it.id },
            ),
        )
    }
    // Capture: a file from the browser or the phone's camera into the inbox.
    post("/inbox/upload") {
        val name = captureName(call.request.queryParameters["name"].orEmpty())
        // Reading the file, its check and the plan take seconds for a large PDF: never on the event loop.
        val answer = withContext(Dispatchers.IO) { capture(context, call, name) }
        call.respond(answer)
    }
    post("/inbox/intake") {
        val adopted = withContext(Dispatchers.IO) { Inbox(context.vault, context.classifier()).intake() }
        call.respond(Done(message = if (adopted.isEmpty()) "No new files." else "Read ${adopted.size} new file(s)."))
    }
    post("/inbox/accept-all") {
        val plan = proposing { Inbox(context.vault).acceptAll() }
        call.respond(PlanHolder(plan?.let { planView(context, context.snapshot(), it) }))
    }
    post("/inbox/{id}/file") {
        val snapshot = context.snapshot()
        val document = context.document(snapshot, call.parameters["id"].orEmpty())
        if (document.location.zone != Location.Zone.INBOX) {
            throw ApiException(HttpStatusCode.Conflict, "${document.fileName} is not in the inbox any more.")
        }
        val r = call.receive<FileRequest>()
        val folder = r.folder.trim().trim('/')
        if (folder.isEmpty() || folder.split('/').any { it.isBlank() || it == "." || it == ".." }) {
            throw ApiException(HttpStatusCode.BadRequest, "Pick a folder to file the document in.")
        }
        val date =
            runCatching { LocalDate.parse(r.date.trim()) }.getOrNull()
                ?: throw ApiException(HttpStatusCode.BadRequest, DATE)
        if (r.title.isBlank()) throw ApiException(HttpStatusCode.BadRequest, "A document needs a title.")
        val policies = context.policies(snapshot)
        r.folderTier?.let { if (!policies.isKnown(it)) throw OwnerContext.noTier(policies, it) }
        val filing =
            Filing(
                folder = folder,
                title = r.title.trim(),
                date = date,
                correspondent = r.correspondent?.trim()?.ifEmpty { null },
                type = r.type?.trim()?.ifEmpty { null },
                tags =
                    r.tags
                        .map { it.trim() }
                        .filter { it.isNotEmpty() }
                        .distinct(),
                createFolder = !Files.isDirectory(context.vault.vault.resolve(folder)),
            ).let { base -> r.folderTier?.let { base.copy(folderTier = it) } ?: base }
        val plan =
            proposing {
                try {
                    Inbox(context.vault).file(document.meta.id!!, filing)
                } catch (e: IllegalArgumentException) {
                    throw ApiException(HttpStatusCode.Conflict, e.message ?: "The document could not be filed.")
                }
            }
        // The form was the review; a plan with risks (a looser tier, a held document) waits for a second look.
        if (plan.risks.isNotEmpty()) {
            return@post call.respond(FileAnswer(planView(context, context.snapshot(), plan), applied = false))
        }
        val view = planView(context, context.snapshot(), plan)
        context.vault.apply(plan.id)
        call.respond(
            FileAnswer(view, applied = true, message = "Filed “${filing.title}” in ${folder.substringAfterLast('/')}."),
        )
    }

    get("/approvals") {
        val snapshot = context.snapshot()
        val docs = snapshot.documents.associateBy { it.meta.id }
        call.respond(
            context.approvals.recent().map { r ->
                ApprovalView(
                    id = r.id,
                    client = r.client,
                    clientName = r.clientName,
                    doc = r.doc,
                    docTitle = docs[r.doc]?.let { it.meta.title ?: it.fileName },
                    pages = r.pages,
                    tier = r.tier,
                    reasons = r.reasons,
                    redacted = r.redacted,
                    created = r.created,
                    expires = r.expires,
                    status = r.status,
                    scope = r.scope,
                    decided = r.decided,
                    flagged = r.flagged,
                    payload = if (r.status == ApprovalRequest.PENDING) context.approvals.payload(r.id) else null,
                    kind = r.kind,
                    placeholders = r.placeholders,
                    trust = r.trust,
                    hourAllowed = r.hourAllowed,
                )
            },
        )
    }
    post("/approvals/{id}") {
        val id = call.parameters["id"].orEmpty()
        val (approve, scope) =
            when (call.receive<DecideRequest>().action) {
                "once" -> true to ApprovalRequest.ONCE
                "hour" -> true to ApprovalRequest.HOUR
                "deny" -> false to ApprovalRequest.ONCE
                else -> throw ApiException(HttpStatusCode.BadRequest, "Approve once, approve for an hour, or deny.")
            }
        val decided =
            try {
                context.approvals.decide(id, approve, scope)
            } catch (e: IllegalArgumentException) {
                throw ApiException(HttpStatusCode.Conflict, e.message ?: "The request could not be decided.")
            }
        recordDecision(context.vault, decided)
        val what =
            when {
                !approve -> "Denied."
                scope == ApprovalRequest.HOUR -> "Approved ${decided.clientName} for an hour."
                decided.reveal -> "Approved these values, once."
                else -> "Approved this request."
            }
        // A denied client is told no and gets nothing; only an approval gives it something on its next try.
        call.respond(Done(message = "$what ${nextStep(decided)}"))
    }
}

@Serializable
data class CaptureAnswer(
    val id: String? = null,
    val name: String,
    /** The folder chiro suggests for it, if any. */
    val folder: String? = null,
    /** What the import's check found (flags), shown with it. */
    val notes: List<String> = emptyList(),
    val message: String,
)

/** At most this much per captured file. */
private const val MAX_CAPTURE = 200L shl 20

private val CAPTURE_TYPES =
    setOf("pdf", "png", "jpg", "jpeg", "heic", "heif", "webp", "tif", "tiff", "gif", "txt", "md")

/** What `POST /inbox/upload` does: the file received into a staging folder, imported into the inbox. */
private suspend fun capture(
    context: OwnerContext,
    call: io.ktor.server.application.ApplicationCall,
    name: String,
): CaptureAnswer {
    val root = context.imports.root.also { Files.createDirectories(it) }
    val staging = Files.createTempDirectory(root, "capture-")
    try {
        val file = staging.resolve(name)
        val size = receiveFile(call, file, MAX_CAPTURE)
        if (size == 0L) throw ApiException(HttpStatusCode.BadRequest, "The file is empty.")
        val hash = ImportSessions.sha256(file)
        val snapshot = context.snapshot()
        snapshot.hashes.entries.firstOrNull { it.value == hash }?.let { (path, _) ->
            val there = snapshot.documents.firstOrNull { it.path == path }
            throw ApiException(
                HttpStatusCode.Conflict,
                "chiro has this file already: ${there?.meta?.title ?: path.substringAfterLast('/')}" +
                    if (there?.location?.zone == Location.Zone.INBOX) ", in the inbox." else ".",
            )
        }
        // The import engine's way into the inbox: a suggestion from the text, flags from the check, a plan.
        val importer = Importer(context.vault, staging, ImportMapping(), classifier = context.classifier())
        val preview = importer.preview()
        val item =
            preview.items.singleOrNull()
                ?: throw ApiException(
                    HttpStatusCode.UnprocessableEntity,
                    preview.skipped.values
                        .firstOrNull()
                        ?.let { "chiro does not take this file: $it" } ?: "chiro does not take this kind of file.",
                )
        val plans = proposing { importer.propose(preview) }
        plans.forEach { context.vault.apply(it.id) }
        context.vault.sync()
        val doc =
            context.vault.snapshot
                ?.documents
                ?.firstOrNull { it.location.zone == Location.Zone.INBOX && it.fileName == item.name }
        return CaptureAnswer(
            id = doc?.meta?.id,
            name = item.name,
            folder = item.suggestion?.folder,
            notes = item.warnings,
            message =
                "In the inbox: ${item.name}" +
                    (item.suggestion?.folder?.let { ", suggested for ${it.substringAfterLast('/')}." } ?: "."),
        )
    } finally {
        staging.toFile().deleteRecursively()
    }
}

/** The file's own name, as the browser gives it: no folder, no hidden file, a type chiro files. */
private fun captureName(raw: String): String {
    val name =
        chiro.core.vault.FileNames
            .nfc(raw.replace('\\', '/').substringAfterLast('/'))
            .trim()
    val ext = name.substringAfterLast('.', "").lowercase()
    if (name.isEmpty() || name.startsWith(".") || name.length > 200 || name.any { it.isISOControl() }) {
        throw ApiException(
            HttpStatusCode.BadRequest,
            "The file needs a name of at most 200 characters that does not start with a dot.",
        )
    }
    if (ext !in CAPTURE_TYPES) {
        throw ApiException(
            HttpStatusCode.UnsupportedMediaType,
            "chiro takes PDFs, images and text files, not .$ext files.",
        )
    }
    return name
}

/** Streams the request's body into [file], at most [max] bytes; how many it wrote. */
private suspend fun receiveFile(
    call: io.ktor.server.application.ApplicationCall,
    file: java.nio.file.Path,
    max: Long,
): Long {
    var written = 0L
    call.receiveChannel().toInputStream().use { input ->
        Files.newOutputStream(file).use { out ->
            val buffer = ByteArray(1 shl 16)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                written += n
                if (written >
                    max
                ) {
                    throw ApiException(HttpStatusCode.PayloadTooLarge, "A file may have at most ${max shr 20} MiB.")
                }
                out.write(buffer, 0, n)
            }
        }
    }
    return written
}

/** Every folder of the filed area that exists on disk: areas, categories and IDs. */
internal fun folderPaths(snapshot: chiro.core.vault.VaultSnapshot): List<String> {
    val folders = sortedSetOf<String>()
    snapshot.folderNotes.keys
        .filter { Location.of(it).zone == Location.Zone.VAULT }
        .forEach { folders += Location.of(it).chain }
    snapshot.documents
        .filter { it.location.zone == Location.Zone.VAULT }
        .forEach { folders += it.location.chain }
    return folders.filter { Files.isDirectory(snapshot.root.resolve(it)) }
}
