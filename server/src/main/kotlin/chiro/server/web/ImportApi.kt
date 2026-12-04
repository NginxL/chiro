package chiro.server.web

import chiro.core.intake.ImportMapping
import chiro.core.intake.ImportPreview
import chiro.core.intake.Importer
import chiro.core.journal.JournalEvent
import chiro.core.ocr.OcrCheck
import chiro.core.ocr.OcrException
import chiro.core.ocr.OcrResult
import chiro.core.ocr.VaultOcr
import chiro.core.plan.PlanRejected
import chiro.core.policy.Policies
import chiro.core.service.VaultService
import chiro.core.vault.FrontmatterWriter
import io.ktor.http.HttpStatusCode
import io.ktor.server.plugins.origin
import io.ktor.server.request.receive
import io.ktor.server.request.receiveChannel
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import io.ktor.utils.io.readRemaining
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.io.readByteArray
import kotlinx.serialization.Serializable
import java.nio.file.Path

@Serializable
data class NewImport(
    val name: String = "",
    /** `server`: the server's import folder instead of an upload. */
    val source: String? = null,
)

/** The server's import folder, if it has one. */
@Serializable
data class ImportFolder(
    val path: String? = null,
)

@Serializable
data class ManifestRequest(
    val files: List<ManifestFile>,
)

@Serializable
data class ImportStatus(
    val id: String,
    val name: String,
    val created: String,
    val updated: String,
    val by: String,
    val state: String,
    val files: Int,
    val bytes: Long,
    val received: Long,
    /** SHA-256 of the manifest, so a CLI run again finds its session. */
    val digest: String? = null,
    /** Blobs still incomplete: what an upload has to send, from where. */
    val missing: List<BlobState> = emptyList(),
    val ignored: Map<String, String> = emptyMap(),
    val job: JobStatus? = null,
    val plans: List<String> = emptyList(),
    val message: String? = null,
    /** It reads the server's import folder. */
    val server: Boolean = false,
)

/** The import mapping (`map`, `skip`, `folders`), as YAML text or as its parts. */
@Serializable
data class MappingRequest(
    val yaml: String? = null,
    val map: Map<String, String> = emptyMap(),
    val skip: List<String> = emptyList(),
    val folders: Map<String, FolderSettingsEntry> = emptyMap(),
    /** For start: OCR scans and images while planning (as `chiro import` does). */
    val ocr: Boolean = true,
    /** For start: let the opt-in cloud classifier review the inbox's suggestions. */
    val cloud: Boolean = true,
    /**
     * When the import makes the vault: `source` (its Johnny.Decimal folders) or
     * `starter`; by default the source's when it has any.
     */
    val structure: String? = null,
    /** When the import makes the vault: `de` or `en`, default `de`. */
    val language: String? = null,
)

@Serializable
data class FolderSettingsEntry(
    val tier: String? = null,
    val ocrOff: Boolean = false,
    val searchMetadata: Boolean = false,
)

@Serializable
data class TargetCount(
    val folder: String,
    val files: Int,
    val newFolder: Boolean,
)

@Serializable
data class SourceFolder(
    val folder: String,
    val files: Int,
    /** Where its files go: a vault folder, or `inbox` for those that have no place. */
    val target: String,
)

@Serializable
data class OcrNeed(
    val path: String,
    val need: String,
    val pages: Int,
    val offBy: String? = null,
)

@Serializable
data class FolderSettingView(
    val folder: String,
    val settings: String,
    /** What a start writes into the folder note: what is not there yet, tightening only. */
    val writes: String? = null,
)

@Serializable
data class ImportPreviewView(
    val files: Int,
    val targets: List<TargetCount>,
    val sources: List<SourceFolder>,
    val skipped: Map<String, String>,
    val inbox: Int,
    val inboxWithFolder: Int,
    val inboxByCategory: Map<String, Int>,
    val ocr: List<OcrNeed>,
    val ocrPages: Int,
    val ocrOff: List<OcrNeed>,
    val warnings: List<String>,
    val settings: List<FolderSettingView>,
    val errors: List<String> = emptyList(),
    /** While the folder holds no vault: how a start makes it. */
    val newVault: NewVaultView? = null,
)

@Serializable
data class ConnectRequest(
    val name: String = "",
)

@Serializable
data class ConnectAnswer(
    val code: String,
    val poll: String,
    val expires: String,
    /** Seconds between polls. */
    val interval: Int,
    /** Where the owner types the code. */
    val url: String,
)

@Serializable
data class PollRequest(
    val poll: String,
)

@Serializable
data class KeyAnswer(
    val key: String,
    val expires: String,
)

@Serializable
data class CodeRequest(
    val code: String,
)

/** The client CLI's connection: its two open routes, before it holds a key. */
internal fun Route.cliConnectRoutes(context: OwnerContext) {
    post("/api/cli/connect") {
        val name =
            call
                .receive<ConnectRequest>()
                .name
                .replace(Regex("[\\p{Cntrl}]"), " ")
                .trim()
                .ifEmpty { "chiro CLI" }
        val (pending, poll) = context.cliKeys.connect(name, call.request.origin.remoteHost)
        call.noStore()
        call.respond(ConnectAnswer(pending.code, poll, pending.expires, 3, "${base(call, context)}/connect"))
    }
    post("/api/cli/token") {
        call.noStore()
        when (val answer = context.cliKeys.poll(call.receive<PollRequest>().poll)) {
            null ->
                call.respond(
                    HttpStatusCode.Gone,
                    ApiError(
                        "This connection is gone: it was turned down, it expired, or its key was fetched already.",
                    ),
                )
            CliKeys.PENDING ->
                call.respond(
                    HttpStatusCode.Accepted,
                    ApiError("Waiting for the owner to enter the code in the web app."),
                )
            else ->
                call.respond(
                    KeyAnswer(
                        answer,
                        java.time.Instant
                            .now()
                            .plus(CliKeys.KEY_TTL)
                            .toString(),
                    ),
                )
        }
    }
}

/** The owner's side of CLI connections, and the import sessions. */
internal fun Route.importRoutes(context: OwnerContext) {
    get("/cli/pending") { call.respond(context.cliKeys.pending()) }
    post("/cli/allow") {
        val me = call.owner
        val allowed =
            context.cliKeys.allow(call.receive<CodeRequest>().code, "${me.name} (${me.device})")
                ?: throw ApiException(
                    HttpStatusCode.NotFound,
                    "No connection waits with this code. Start the import in the CLI again for a new one.",
                )
        org.slf4j.LoggerFactory.getLogger("chiro.owner").info(
            "Browser {} ({}) allowed an import key for \"{}\" from {}",
            me.device,
            me.name,
            allowed.name,
            allowed.from,
        )
        call.respond(Done(message = "Allowed “${allowed.name}”: it gets an import key for 12 hours."))
    }
    post("/cli/deny") {
        context.cliKeys.deny(call.receive<CodeRequest>().code)
        call.respond(Done(message = "Turned down."))
    }
    get("/cli/keys") { call.respond(context.cliKeys.keys()) }
    delete("/cli/keys/{id}") {
        if (!context.cliKeys.revoke(
                call.parameters["id"].orEmpty(),
            )
        ) {
            throw ApiException(HttpStatusCode.NotFound, "There is no such import key.")
        }
        call.respond(Done(message = "Revoked: the key opens nothing any more."))
    }

    get("/imports") {
        context.imports.clean(
            context.vault
                .pendingPlans()
                .map { it.id }
                .toSet(),
        )
        val me = call.owner
        call.respond(
            context.imports
                .all()
                .filter { mine(it, me) }
                .map { status(context, it) },
        )
    }
    get("/imports/folder") { call.respond(ImportFolder(context.imports.folder?.toString())) }
    post("/imports") {
        val request = call.receive<NewImport>()
        val by = call.owner.let { "${it.name} (${it.device})" }
        val session =
            when (request.source) {
                null, "upload" -> context.imports.create(request.name, by)
                // The server's folder is the owner's to read: an import key uploads, nothing else.
                "server" ->
                    if (call.owner.device.startsWith("key:")) {
                        throw ApiException(
                            HttpStatusCode.Forbidden,
                            "An import key only uploads. Only the owner's browser reads the server's folder.",
                        )
                    } else {
                        context.imports.createFromFolder(by)
                    }
                else -> throw ApiException(
                    HttpStatusCode.BadRequest,
                    "An import comes from an upload or the server's folder.",
                )
            }
        call.respond(status(context, session))
    }
    get("/imports/{id}") { call.respond(status(context, session(context, call.parameters["id"], call.owner))) }
    put("/imports/{id}/manifest") {
        val id = session(context, call.parameters["id"], call.owner).id
        val files = call.receive<ManifestRequest>().files
        call.respond(status(context, context.imports.manifest(id, files)))
    }
    put("/imports/{id}/blobs/{sha}") {
        val id = session(context, call.parameters["id"], call.owner).id
        val sha = call.parameters["sha"].orEmpty().lowercase()
        val offset = call.request.queryParameters["offset"]?.toLongOrNull() ?: 0
        val bytes = call.receiveChannel().readRemaining(ImportSessions.MAX_CHUNK.toLong() + 1).readByteArray()
        if (bytes.size > ImportSessions.MAX_CHUNK) {
            throw ApiException(
                HttpStatusCode.PayloadTooLarge,
                "A chunk may have at most ${ImportSessions.MAX_CHUNK shr 20} MiB.",
            )
        }
        call.respond(context.imports.append(id, sha, offset, bytes))
    }
    post("/imports/{id}/preview") {
        val session = session(context, call.parameters["id"], call.owner)
        val request = call.receive<MappingRequest>()
        val mapping = mappingOf(request)
        if (!context.imports.complete(
                session,
            )
        ) {
            throw ApiException(HttpStatusCode.Conflict, INCOMPLETE)
        }
        // Reading every source file takes seconds to minutes: never on the event loop.
        val preview =
            withContext(Dispatchers.IO) {
                val source = context.imports.assemble(session)
                onTarget(context, source, request) { vault, made -> preview(vault, source, mapping, made) }
            }
        call.respond(preview)
    }
    post("/imports/{id}/start") {
        val session = session(context, call.parameters["id"], call.owner)
        val request = call.receive<MappingRequest>()
        val mapping = mappingOf(request)
        if (session.state !=
            ImportSession.OPEN
        ) {
            throw ApiException(HttpStatusCode.Conflict, STARTED)
        }
        if (!context.imports.complete(
                session,
            )
        ) {
            throw ApiException(HttpStatusCode.Conflict, INCOMPLETE)
        }
        if (!session.server && session.files.isEmpty()) {
            throw ApiException(HttpStatusCode.Conflict, NO_FILES)
        }
        if (context.jobs.busy("import")) {
            throw ApiException(HttpStatusCode.Conflict, "Another import runs. Start this one when it is done.")
        }
        val source = withContext(Dispatchers.IO) { context.imports.assemble(session) }
        // Mistakes in the mapping show before anything is written.
        val check =
            withContext(Dispatchers.IO) {
                onTarget(context, source, request) { vault, made -> preview(vault, source, mapping, made) }
            }
        if (check.errors.isNotEmpty()) throw ApiException(HttpStatusCode.BadRequest, sentences(check.errors))
        if (check.files == 0) throw ApiException(HttpStatusCode.Conflict, NO_FILES)
        // A new chiro: the import makes the vault first, as `chiro import` does in an empty folder.
        if (context.setup.blank) {
            val made = NewVault.of(source, request.structure, request.language)
            try {
                context.vault.create { made.make(it) }
            } catch (e: IllegalArgumentException) {
                throw ApiException(HttpStatusCode.Conflict, e.message ?: "The vault folder is not empty.")
            }
            context.progress.made()
            org.slf4j.LoggerFactory.getLogger("chiro.setup").info(
                "{} made the vault for import “{}”: {}, {}",
                call.owner.let { "${it.name} (${it.device})" },
                session.name,
                if (made.view.from == "source") "from its Johnny.Decimal folders" else "the starter structure",
                made.view.language,
            )
        }
        // Running before the job starts: a small import can be done before the next line, and its
        // "proposed" must not be overwritten.
        val job =
            chiro.core.util.Ulid
                .next()
        context.imports.update(session.id) { it.copy(state = ImportSession.RUNNING, job = job) }
        try {
            context.jobs.start(job, "import", "Import “${session.name}”") { update ->
                runImport(context, session.id, source, mapping, request, update)
            }
        } catch (e: RuntimeException) {
            context.imports.update(session.id) { it.copy(state = ImportSession.FAILED, message = e.message) }
            throw e
        }
        call.respond(status(context, context.imports.get(session.id)!!))
    }
    delete("/imports/{id}") {
        val session = session(context, call.parameters["id"], call.owner)
        if (session.state ==
            ImportSession.RUNNING
        ) {
            throw ApiException(HttpStatusCode.Conflict, "The import runs. End it when it is done.")
        }
        context.imports.delete(session.id)
        call.respond(Done(message = "Ended; its staged files are deleted."))
    }
}

/** A session the caller may see: the owner's browser sees all, an import key only its own. */
private fun session(
    context: OwnerContext,
    id: String?,
    me: OwnerSession,
): ImportSession =
    id?.let { context.imports.get(it) }?.takeIf { mine(it, me) }
        ?: throw ApiException(HttpStatusCode.NotFound, "This import is gone.")

private fun mine(
    session: ImportSession,
    me: OwnerSession,
): Boolean = !me.device.startsWith("key:") || session.by.endsWith("(${me.device})")

private fun status(
    context: OwnerContext,
    s: ImportSession,
): ImportStatus {
    val blobs = context.imports.blobs(s)
    return ImportStatus(
        s.id,
        s.name,
        s.created,
        s.updated,
        s.by,
        s.state,
        s.files.size,
        blobs.sumOf { it.size },
        blobs.sumOf { it.received },
        s.digest,
        blobs.filter { it.received < it.size },
        s.ignored,
        s.job?.let { context.jobs.get(it) },
        s.plans,
        s.message,
        s.server,
    )
}

private fun mappingOf(r: MappingRequest): ImportMapping =
    try {
        if (!r.yaml.isNullOrBlank()) {
            ImportMapping.parse(r.yaml)
        } else {
            ImportMapping(
                map = r.map.entries.associate { (k, v) -> k.trim('/') to v.trim('/') },
                skip = r.skip.map { it.trim('/') },
                folders =
                    r.folders
                        .filterValues { it.tier != null || it.ocrOff || it.searchMetadata }
                        .entries
                        .associate { (k, v) ->
                            k.trim('/') to
                                chiro.core.intake.FolderSettings(v.tier?.ifBlank { null }, v.ocrOff, v.searchMetadata)
                        },
            )
        }
    } catch (e: IllegalArgumentException) {
        throw ApiException(HttpStatusCode.BadRequest, e.message ?: "The mapping is not valid.")
    } catch (e: Exception) {
        throw ApiException(HttpStatusCode.BadRequest, "The mapping is not valid YAML.")
    }

/**
 * The import engine's dry run over the staged tree: no OCR, no cloud, seconds. [vault] is the
 * vault it goes into, or the scratch vault of [made] while there is none.
 */
private fun preview(
    vault: VaultService,
    source: Path,
    mapping: ImportMapping,
    made: NewVault?,
): ImportPreviewView {
    val snapshot = vault.snapshot ?: run { vault.sync() }.let { vault.snapshot!! }
    val policies =
        Policies.of(snapshot) ?: throw ApiException(HttpStatusCode.Conflict, OwnerContext.NO_POLICIES)
    val errors = mutableListOf<String>()
    val settings =
        try {
            settingsOf(snapshot, source, mapping, policies)
        } catch (e: IllegalArgumentException) {
            errors += e.message ?: "folders in the mapping are not valid"
            emptyList()
        }
    val result =
        try {
            Importer(vault, source, mapping).preview()
        } catch (e: IllegalArgumentException) {
            return ImportPreviewView(
                0,
                emptyList(),
                emptyList(),
                emptyMap(),
                0,
                0,
                emptyMap(),
                emptyList(),
                0,
                emptyList(),
                emptyList(),
                settings,
                errors + (e.message ?: "not valid"),
                made?.view,
            )
        }
    return view(result, settings, errors).copy(newVault = made?.view)
}

private fun view(
    p: ImportPreview,
    settings: List<FolderSettingView>,
    errors: List<String>,
): ImportPreviewView {
    val needs = p.items.filter { it.ocrNeed != null }

    fun need(it: chiro.core.intake.ImportItem) =
        OcrNeed(it.relative, if (it.ocrNeed == OcrCheck.Need.PDF) "scan" else "image", it.ocrPages, it.ocrOff)
    val inbox = p.inbox
    return ImportPreviewView(
        files = p.items.size,
        targets =
            p.items
                .groupBy { it.folder }
                .toSortedMap()
                .map { (folder, items) -> TargetCount(folder, items.size, items.any { it.newFolder }) },
        sources =
            p.items
                .groupBy { it.relative.substringBeforeLast('/', "") }
                .toSortedMap()
                .map { (folder, items) ->
                    SourceFolder(folder, items.size, if (items.all { it.toInbox }) "inbox" else items.first().folder)
                },
        skipped = p.skipped,
        inbox = inbox.files,
        inboxWithFolder = inbox.withFolder,
        inboxByCategory = inbox.byCategory,
        ocr = needs.filter { it.ocrOff == null }.sortedByDescending { it.ocrPages }.map(::need),
        ocrPages = needs.filter { it.ocrOff == null }.sumOf { it.ocrPages },
        ocrOff = needs.filter { it.ocrOff != null }.map(::need),
        warnings = p.items.flatMap { it.warnings },
        settings = settings,
        errors = errors,
    )
}

/** `folders` of the mapping as vault folders, with what a start would write into each note. */
private fun settingsOf(
    snapshot: chiro.core.vault.VaultSnapshot,
    source: Path,
    mapping: ImportMapping,
    policies: Policies,
): List<FolderSettingView> {
    if (mapping.folders.isEmpty()) return emptyList()
    val vaultFolders = folderPaths(snapshot)
    return mapping.folderSettings(source, vaultFolders, policies).map { (folder, set) ->
        FolderSettingView(folder, set.describe(), set.missing(folder, snapshot.folderNotes, policies)?.describe())
    }
}

/** The job: settings into folder notes (tightening only), then the engine with OCR, then its plans. */
private fun runImport(
    context: OwnerContext,
    id: String,
    source: Path,
    mapping: ImportMapping,
    request: MappingRequest,
    update: ((JobStatus) -> JobStatus) -> Unit,
) {
    try {
        val snapshot = context.snapshot()
        val policies = context.policies(snapshot)
        update { it.copy(current = "folder settings") }
        if (mapping.folders.isNotEmpty()) {
            val resolved = mapping.folderSettings(source, folderPaths(snapshot), policies)
            for ((folder, set) in resolved) {
                val missing = set.missing(folder, context.snapshot().folderNotes, policies) ?: continue
                context.vault.changeFolderNote(folder) { text, _ ->
                    val name = folder.substringAfterLast('/')
                    val data =
                        LinkedHashMap<String, Any?>(
                            text?.let {
                                chiro.core.vault.Frontmatter
                                    .parse(it)
                                    ?.data
                            } ?: mapOf("chiro" to 0),
                        )
                    missing.tier?.let { data["tier"] = it }
                    if (missing.ocrOff) data["ocr"] = "off"
                    if (missing.searchMetadata) data["search"] = "metadata"
                    FrontmatterWriter.write(text ?: "# $name\n", data) to
                        listOf(
                            JournalEvent(
                                type = JournalEvent.FOLDER_NOTE,
                                by = "user",
                                path = folder,
                                change = missing.describe(),
                            ),
                        )
                }
            }
        }
        val tools = context.ocrTools?.takeIf { request.ocr && it.available }
        val vaultOcr = tools?.let { VaultOcr(context.vault, it, context.classifier) }
        val toOcr =
            if (vaultOcr ==
                null
            ) {
                0
            } else {
                Importer(context.vault, source, mapping).preview().items.count {
                    it.ocrNeed != null &&
                        it.ocrOff == null
                }
            }
        update { it.copy(total = toOcr, done = 0, current = if (toOcr > 0) "OCR" else "planning") }

        fun ocrOf(
            file: Path,
            need: OcrCheck.Need,
        ): OcrResult? {
            update { it.copy(current = source.relativize(file).toString()) }
            return try {
                vaultOcr?.run(file, need)
            } catch (e: OcrException) {
                update {
                    it.copy(
                        errors =
                            it.errors +
                                "${source.relativize(file)}: OCR failed (${e.message}); it comes in without text",
                    )
                }
                null
            } finally {
                update { it.copy(done = (it.done + 1).coerceAtMost(it.total)) }
            }
        }
        val importer =
            Importer(
                context.vault,
                source,
                mapping,
                classifier = if (request.cloud) context.classifier() else null,
                ocr = if (vaultOcr != null) ::ocrOf else null,
            )
        val preview = importer.preview()
        update { it.copy(current = "proposing plans") }
        val plans =
            try {
                importer.propose(preview)
            } catch (e: PlanRejected) {
                throw IllegalStateException(e.reasons.joinToString("; "))
            }
        val ids = plans.map { it.id }
        context.imports.update(id) {
            it.copy(state = ImportSession.PROPOSED, plans = ids, message = "${ids.size} plan(s) wait for review.")
        }
        update {
            it.copy(
                plans = ids,
                current = null,
                message = "${preview.items.size} file(s) in ${ids.size} plan(s); they wait for review.",
            )
        }
    } catch (e: Exception) {
        context.imports.update(id) { it.copy(state = ImportSession.FAILED, message = e.message) }
        throw e
    }
}
