package chiro.server.web

import chiro.core.clients.Trust
import chiro.core.gateway.DocumentText
import chiro.core.knownsecrets.KnownSecretsUnavailable
import chiro.core.policy.Release
import chiro.core.redaction.NotAnalysed
import chiro.core.redaction.Placeholders
import chiro.core.search.SearchIndex
import chiro.core.text.PdfInspection
import chiro.core.text.PdfInspector
import chiro.core.text.PdfPages
import chiro.core.text.Thumbnails
import chiro.core.vault.Document
import chiro.core.vault.Filed
import chiro.core.vault.Flags
import chiro.core.vault.Frontmatter
import chiro.core.vault.Location
import chiro.core.vault.VaultSnapshot
import io.ktor.http.ContentDisposition
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.http.content.LocalPathContent
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytes
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.Path
import java.time.LocalDate
import kotlin.io.path.exists
import kotlin.io.path.readText

@Serializable
data class SearchResult(
    val doc: DocSummary,
    val score: Float,
)

@Serializable
data class SearchAnswer(
    val results: List<SearchResult>,
    /** Why search fell back to full text, when it did. */
    val warning: String? = null,
    /** With `facets=true`: where the hits lie and what they are. */
    val facets: SearchFacets? = null,
)

/**
 * Where a search's hits lie, for the Vault view. A query's hits are counted to [depth],
 * best first, as the list would show them; filters alone count every document that matches.
 */
@Serializable
data class SearchFacets(
    /**
     * Hits per folder, each folder counting the hits below it, with every filter but the folder:
     * the tree shows the hits outside the folder searched too.
     */
    val folders: Map<String, Int>,
    /** Those hits, in the whole vault. */
    val everywhere: Int,
    /** Hits in the folder searched (in the whole vault without one), as the list counts them. */
    val total: Int,
    /** The hits in the folder searched by the year of their date (`""`: none). */
    val years: Map<String, Int>,
    /** … by their type (`""`: none). */
    val types: Map<String, Int>,
    /** … by their effective tier. */
    val tiers: Map<String, Int>,
    /** … in quarantine: a check's flag on them. */
    val quarantined: Int = 0,
    /** How many of a query's best hits are counted. */
    val depth: Int,
)

@Serializable
data class FolderNode(
    val path: String,
    val name: String,
    /** `area`, `category`, `id` or `folder`. */
    val level: String,
    /** The tier everything here gets from folder notes. */
    val tier: String,
    /** The tier this folder's own note sets, if it sets one. */
    val ownTier: String? = null,
    val hasNote: Boolean,
    /** Filed documents here and below. */
    val documents: Int,
    val ocrOff: Boolean = false,
    val searchMetadata: Boolean = false,
    /** `injection: patterns` here or above. */
    val injectionPatterns: Boolean = false,
    val children: List<FolderNode> = emptyList(),
)

/** A value the vault uses, how often, and for a correspondent the folder most of its documents are in. */
@Serializable
data class Term(
    val value: String,
    val count: Int,
    val folder: String? = null,
)

/** What filed documents say, for the forms' suggestions: correspondents, types and tags, most used first. */
@Serializable
data class Vocabulary(
    val correspondents: List<Term>,
    val types: List<Term>,
    val tags: List<Term>,
)

@Serializable
data class BrowseAnswer(
    val folder: FolderNode,
    val documents: List<DocSummary>,
)

@Serializable
data class TierWhy(
    val effective: String,
    val folderTier: String,
    val ruleTier: String? = null,
    val ownTier: String? = null,
    val rules: List<String> = emptyList(),
    val held: Boolean,
    /** Folders on the way down whose note sets a tier, with it. */
    val setBy: Map<String, String> = emptyMap(),
)

@Serializable
data class HistoryEntry(
    val ts: String,
    val type: String,
    val by: String,
    val plan: String? = null,
    val from: String? = null,
    val to: String? = null,
    val path: String? = null,
)

@Serializable
data class DocDetail(
    val doc: DocSummary,
    /** The frontmatter as it is in the notes file (or the Markdown document). */
    val meta: JsonObject,
    val notesPath: String? = null,
    /** The notes file's body, or a Markdown document's text: Markdown. */
    val body: String? = null,
    val tier: TierWhy? = null,
    /** `pdf`, `image`, `markdown`, `text` or `other`: how the viewer shows the file. */
    val media: String,
    val size: Long? = null,
    val suggestion: JsonObject? = null,
    val history: List<HistoryEntry> = emptyList(),
    /** Why the injection classifier flagged it, where chiro kept it. */
    val injection: InjectionWhy? = null,
    /** What chiro's PDF check finds, for a flagged PDF: hidden text, scripts, instructions. */
    val checks: String? = null,
    /** The same, item by item, with the hidden text itself: for the owner only. */
    val pdf: PdfFindings? = null,
)

/**
 * What chiro's PDF check finds in a flagged PDF, for the owner to judge it.
 * The hidden text is the file's own and untrusted: the app shows it as plain text, and no
 * client gets it, not through MCP and not through anything else.
 */
@Serializable
data class PdfFindings(
    /** The hidden text, run by run, at most [HIDDEN_RUNS]. */
    val hidden: List<HiddenRun> = emptyList(),
    /** How many more runs of hidden text there are than [hidden] shows. */
    val hiddenMore: Int = 0,
    /** Hidden characters, blanks not counted. */
    val hiddenCharacters: Int = 0,
    /** The hidden text reads like instructions to a model. */
    val hiddenInstructions: Boolean = false,
    /** JavaScript actions and document scripts. */
    val javascript: Int = 0,
    /** The metadata entries that read like instructions to a model. */
    val metadata: List<String> = emptyList(),
    /** Why the visible text reads like an attack on a model, by chiro's patterns. */
    val visible: List<String> = emptyList(),
)

/** A run of hidden text: its page, why a reader does not see it, and the text. */
@Serializable
data class HiddenRun(
    val page: Int,
    val why: String,
    val text: String,
)

/** At most this many runs of hidden text go to the app; the rest are counted. */
const val HIDDEN_RUNS = 50

private fun findings(inspection: PdfInspection): PdfFindings {
    val runs = inspection.hiddenSpans
    return PdfFindings(
        hidden = runs.take(HIDDEN_RUNS).map { HiddenRun(it.page, it.kind.label, it.text) },
        hiddenMore = (runs.size - HIDDEN_RUNS).coerceAtLeast(0) + inspection.hiddenSpansLeft,
        hiddenCharacters = inspection.hiddenCharacters,
        hiddenInstructions = inspection.hiddenInstructions,
        javascript = inspection.javascript,
        metadata = inspection.metadataInstructions,
        visible = inspection.visibleInjection,
    )
}

@Serializable
data class TextAnswer(
    val text: String,
    val firstPage: Int? = null,
    val lastPage: Int? = null,
    val pageCount: Int? = null,
    val truncated: Boolean = false,
    val nextPages: String? = null,
)

@Serializable
data class PreviewAnswer(
    /** `cloud` or `local`. */
    val trust: String,
    val tier: String,
    /** What the tier releases to that trust: `full`, `redacted`, `approve`, `approve_redacted`, `deny`. */
    val release: String,
    /** Why a client at any limit would wait for approval: flags. */
    val flags: List<String> = emptyList(),
    /** `ready`, `not analysed`, `no detector`, `unusable list`, `never` or `not filed`. */
    val state: String,
    val title: String? = null,
    val correspondent: String? = null,
    val fileName: String? = null,
    val tags: List<String> = emptyList(),
    val text: String? = null,
    val pages: String? = null,
    val truncated: Boolean = false,
    val note: String,
)

/** Search, browsing and the viewer: the owner sees every tier. */
internal fun Route.documentRoutes(context: OwnerContext) {
    get("/search") {
        val q =
            call.request.queryParameters["q"]
                ?.trim()
                .orEmpty()
        if (q.length > 500) {
            throw ApiException(HttpStatusCode.BadRequest, "The search is too long: it may have at most 500 characters.")
        }
        val limit =
            call.request.queryParameters["limit"]
                ?.toIntOrNull()
                ?.coerceIn(1, 100) ?: 30
        val folder =
            call.request.queryParameters["folder"]
                ?.takeIf { it.isNotBlank() }
                ?.trim('/')
        val type = call.request.queryParameters["type"]?.takeIf { it.isNotBlank() }
        val tag =
            call.request.queryParameters["tag"]
                ?.takeIf { it.isNotBlank() }
                ?.trimEnd('/')
        val from = call.request.queryParameters["from"]?.let { runCatching { LocalDate.parse(it) }.getOrNull() }
        val to = call.request.queryParameters["to"]?.let { runCatching { LocalDate.parse(it) }.getOrNull() }
        val tier = call.request.queryParameters["tier"]?.takeIf { it.isNotBlank() }
        // Only documents in quarantine, those a check flagged.
        val quarantine = call.request.queryParameters["quarantine"] == "true"
        val withFacets = call.request.queryParameters["facets"] == "true"
        // The web app searches while the owner types, so the last word may be the start
        // of one; `prefix=false` asks for whole words only, as the gateway and the eval search.
        val prefix = call.request.queryParameters["prefix"] != "false"
        val snapshot = context.snapshot()
        val resolver = context.resolver(snapshot)
        val narrowed = type != null || tag != null || from != null || to != null || tier != null || quarantine
        val filtered = folder != null || narrowed
        // Every filter but the folder: the facets count the hits outside the folder searched too.
        val unscoped =
            snapshot.documents
                .filter { it.location.zone == Location.Zone.VAULT }
                .filter { d -> type == null || d.meta.type == type }
                .filter { d -> tag == null || d.meta.tags.any { it == tag || it.startsWith("$tag/") } }
                .filter { d -> from == null || d.meta.date?.isBefore(from) == false }
                .filter { d -> to == null || d.meta.date?.isAfter(to) == false }
                .filter { d -> tier == null || resolver.resolve(d).effective == tier }
                .filter { d -> !quarantine || d.meta.flags.isNotEmpty() }
        val scope =
            if (folder == null) {
                unscoped
            } else {
                unscoped.filter { d -> d.location.folder == folder || d.location.folder.startsWith("$folder/") }
            }
        // The index knows documents by their id.
        val everywhere = unscoped.filter { it.meta.id != null }.associateBy { it.meta.id!! }
        val candidates = scope.filter { it.meta.id != null }.associateBy { it.meta.id!! }

        fun facets(
            all: Collection<Document>,
            scoped: Collection<Document>,
        ) = SearchFacets(
            folders =
                HashMap<String, Int>().also { counts ->
                    all.forEach { d -> d.location.chain.forEach { counts.merge(it, 1, Int::plus) } }
                },
            everywhere = all.size,
            total = scoped.size,
            years =
                scoped
                    .groupingBy {
                        it.meta.date
                            ?.year
                            ?.toString() ?: ""
                    }.eachCount(),
            types = scoped.groupingBy { it.meta.type ?: "" }.eachCount(),
            tiers = scoped.groupingBy { resolver.resolve(it).effective }.eachCount(),
            quarantined = scoped.count { it.meta.flags.isNotEmpty() },
            depth = FACET_DEPTH,
        )

        // Filters alone list what matches them, newest first. With facets, as the tree does, they
        // count a filed document chiro has not given an id yet, too.
        if (q.isEmpty()) {
            val facets = if (withFacets) facets(unscoped, scope) else null
            if (!filtered) return@get call.respond(SearchAnswer(emptyList(), facets = facets))
            return@get call.respond(
                SearchAnswer(
                    (if (withFacets) scope else candidates.values)
                        .sortedWith(compareByDescending<Document> { it.meta.date }.thenBy { it.path })
                        .take(200)
                        .map { SearchResult(summary(it, resolver), 0f) },
                    facets = facets,
                ),
            )
        }
        val index = context.vault.index
        if (!withFacets) {
            val hits = index.search(q, limit, only = if (filtered) candidates.keys else null, prefix = prefix)
            return@get call.respond(
                SearchAnswer(
                    hits.mapNotNull { hit ->
                        candidates[hit.key]?.let { SearchResult(summary(it, resolver), hit.score) }
                    },
                    index.warning,
                ),
            )
        }
        // The best hits as deep as the facets count: the list is their start, in the same order as
        // a search for [limit] (neither ranking depends on how many it returns).
        val best = index.search(q, FACET_DEPTH, only = if (filtered) candidates.keys else null, prefix = prefix)
        val scoped = best.mapNotNull { hit -> candidates[hit.key]?.let { hit to it } }
        val warning = index.warning
        val all =
            if (folder == null) {
                scoped.map { it.second }
            } else {
                val anywhere =
                    index.search(
                        q,
                        FACET_DEPTH,
                        only = if (narrowed) everywhere.keys else null,
                        prefix = prefix,
                    )
                anywhere.mapNotNull { everywhere[it.key] }
            }
        call.respond(
            SearchAnswer(
                scoped.take(limit).map { (hit, d) -> SearchResult(summary(d, resolver), hit.score) },
                warning,
                facets(all, scoped.map { it.second }),
            ),
        )
    }
    get("/tree") {
        val snapshot = context.snapshot()
        call.respond(tree(context, snapshot))
    }
    get("/browse") {
        val snapshot = context.snapshot()
        val wanted =
            call.request.queryParameters["folder"]
                .orEmpty()
                .trim('/')
        val resolver = context.resolver(snapshot)
        val node =
            findNode(tree(context, snapshot), wanted)
                ?: throw ApiException(HttpStatusCode.NotFound, "There is no folder \"$wanted\".")
        val documents =
            snapshot.documents
                .filter { it.location.zone == Location.Zone.VAULT && it.location.folder == wanted }
                .sortedWith(compareByDescending<Document> { it.meta.date }.thenBy { it.fileName })
                .map { summary(it, resolver) }
        call.respond(BrowseAnswer(node, documents))
    }
    get("/vocabulary") {
        val filed = context.snapshot().documents.filter { it.location.zone == Location.Zone.VAULT }
        val correspondents =
            filed
                .filter { !it.meta.correspondent.isNullOrBlank() }
                .groupBy { it.meta.correspondent!!.trim() }
                .map { (name, docs) ->
                    val usual =
                        docs
                            .groupingBy { it.location.folder }
                            .eachCount()
                            .maxWithOrNull(compareBy<Map.Entry<String, Int>> { it.value }.thenByDescending { it.key })
                    Term(name, docs.size, usual?.key)
                }
        call.respond(
            Vocabulary(
                mostUsedFirst(correspondents),
                mostUsedFirst(
                    terms(
                        filed.mapNotNull {
                            it.meta.type
                                ?.trim()
                                ?.takeIf(String::isNotEmpty)
                        },
                    ),
                ),
                mostUsedFirst(terms(filed.flatMap { it.meta.tags }.map(String::trim).filter(String::isNotEmpty))),
            ),
        )
    }
    get("/recent") {
        val limit =
            call.request.queryParameters["limit"]
                ?.toIntOrNull()
                ?.coerceIn(1, 200) ?: 30
        val snapshot = context.snapshot()
        val resolver = context.resolver(snapshot)
        call.respond(
            snapshot.documents
                .filter { it.location.zone == Location.Zone.VAULT && it.meta.id != null }
                // By when each was filed, not when it came in: an import gives every document one `added`.
                .sortedWith(Filed.NEWEST_FIRST)
                .take(limit)
                .map { summary(it, resolver) },
        )
    }
    get("/documents/{id}") {
        val snapshot = context.snapshot()
        val document = context.document(snapshot, call.parameters["id"].orEmpty())
        call.respond(detail(context, snapshot, document))
    }
    // Your decision that the document is no attack; the flags you can clear come out and stay out.
    post("/documents/{id}/not-an-attack") {
        val snapshot = context.snapshot()
        val document = context.document(snapshot, call.parameters["id"].orEmpty())
        call.respond(notAnAttack(context, listOf(document.meta.id!!)))
    }
    get("/documents/{id}/file") {
        val snapshot = context.snapshot()
        val document = context.document(snapshot, call.parameters["id"].orEmpty())
        val file = context.vault.vault.resolve(document.path)
        if (!file.exists()) throw ApiException(HttpStatusCode.NotFound, FILE_GONE)
        val type = servedType(document.fileName)
        val download = call.request.queryParameters["download"] != null || type == null
        call.response.header("X-Content-Type-Options", "nosniff")
        call.response.header(
            HttpHeaders.ContentDisposition,
            (if (download) ContentDisposition.Attachment else ContentDisposition.Inline)
                .withParameter(ContentDisposition.Parameters.FileNameAsterisk, "utf-8''" + encode(document.fileName))
                .toString(),
        )
        // Only a PDF runs in the browser's viewer; anything else that could hold script runs nowhere.
        if (type == ContentType.Application.Pdf) {
            call.response.header("Content-Security-Policy", "frame-ancestors 'self'")
        } else {
            call.response.header(
                "Content-Security-Policy",
                "sandbox; default-src 'none'; img-src 'self' data:; style-src 'unsafe-inline'; frame-ancestors 'self'",
            )
        }
        call.respond(LocalPathContent(file, type ?: ContentType.Application.OctetStream))
    }
    // A PDF's pages as pictures, for a browser without a PDF viewer (Chrome on Android shows none).
    get("/documents/{id}/pages") {
        val file = pdfFile(context, context.snapshot(), call.parameters["id"].orEmpty())
        val sizes = withContext(Dispatchers.IO) { drawable(file) { PdfPages.sizes(file) } }
        call.respond(PagesAnswer(sizes.map { PageSize(it.width, it.height) }))
    }
    get("/documents/{id}/pages/{page}") {
        val file = pdfFile(context, context.snapshot(), call.parameters["id"].orEmpty())
        val page =
            call.parameters["page"]?.toIntOrNull()
                ?: throw ApiException(HttpStatusCode.BadRequest, "Give a page number.")
        val width = (call.request.queryParameters["width"]?.toIntOrNull() ?: 1000).coerceIn(200, PdfPages.MAX_WIDTH)
        // Like every answer here it is not stored (no-store): a Sealed page stays out of the browser's cache.
        val jpeg =
            withContext(Dispatchers.IO) { drawable(file) { PdfPages.jpeg(file, page, width) } }
                ?: throw ApiException(HttpStatusCode.NotFound, "The PDF has no page $page.")
        call.respondBytes(jpeg, ContentType.Image.JPEG)
    }
    // The first page, small, for tiles and the search palette; drawn once, kept in .chiro/thumbs/.
    get("/documents/{id}/thumbnail") {
        val snapshot = context.snapshot()
        val document = context.document(snapshot, call.parameters["id"].orEmpty())
        val kind =
            Thumbnails.kindOf(document.fileName)
                ?: throw ApiException(HttpStatusCode.NotFound, "chiro draws no picture of this kind of file.")
        val file = context.vault.vault.resolve(document.path)
        if (!file.exists()) throw ApiException(HttpStatusCode.NotFound, FILE_GONE)
        val width = (call.request.queryParameters["width"]?.toIntOrNull() ?: 320).coerceIn(1, Thumbnails.WIDTHS.last())
        val jpeg =
            withContext(Dispatchers.IO) { context.thumbnails.jpeg(file, kind, width, snapshot.hashes[document.path]) }
                ?: throw ApiException(HttpStatusCode.NotFound, "chiro cannot draw this file.")
        call.respondBytes(jpeg, ContentType.Image.JPEG)
    }
    get("/documents/{id}/text") {
        val snapshot = context.snapshot()
        val document = context.document(snapshot, call.parameters["id"].orEmpty())
        val pages = call.request.queryParameters["pages"]?.let { pageRange(it) }
        val part = DocumentText(context.vault.vault).read(document, pages)
        call.respond(
            TextAnswer(part.text, part.firstPage, part.lastPage, part.pageCount, part.truncated, part.nextPages),
        )
    }
    get("/documents/{id}/preview") {
        val snapshot = context.snapshot()
        val document = context.document(snapshot, call.parameters["id"].orEmpty())
        val trust = if (call.request.queryParameters["trust"] == "local") Trust.LOCAL else Trust.CLOUD
        val pages = call.request.queryParameters["pages"]?.let { pageRange(it) }
        call.respond(preview(context, snapshot, document, trust, pages))
    }
}

private fun detail(
    context: OwnerContext,
    snapshot: VaultSnapshot,
    document: Document,
): DocDetail {
    val resolver = context.resolver(snapshot)
    val root = context.vault.vault
    val resolution = if (document.location.zone == Location.Zone.VAULT) resolver.resolve(document) else null
    val setBy =
        document.location.chain
            .mapNotNull { f -> snapshot.folderNotes[f]?.tier?.let { f to it } }
            .toMap()
    val body =
        document.notesPath?.let { p ->
            runCatching { root.resolve(p).readText() }.getOrNull()?.let { text ->
                runCatching { Frontmatter.parse(text)?.body }.getOrNull() ?: text
            }
        }
    val id = document.meta.id
    val inspection =
        document
            .takeIf { it.meta.flags.isNotEmpty() && it.path.endsWith(".pdf", ignoreCase = true) }
            ?.let { runCatching { PdfInspector.inspect(root.resolve(it.path)) }.getOrNull() }
    val history =
        if (id == null) {
            emptyList()
        } else {
            context.vault
                .journal()
                ?.read()
                ?.filter { it.doc == id }
                ?.takeLast(50)
                ?.reversed()
                ?.map { HistoryEntry(it.ts, it.type, it.by, it.plan, it.from, it.to, it.path) }
                .orEmpty()
        }
    return DocDetail(
        doc = summary(document, resolver),
        meta = toJson(document.meta.raw) as JsonObject,
        notesPath = document.notesPath,
        body = body?.trim(),
        tier =
            resolution?.let {
                TierWhy(it.effective, it.folderTier, it.ruleTier, it.ownTier, it.matchedRules, it.held, setBy)
            },
        media = media(document),
        size = runCatching { Files.size(root.resolve(document.path)) }.getOrNull(),
        suggestion =
            document.meta.suggestion
                .takeIf { it.isNotEmpty() }
                ?.let { toJson(it) as JsonObject },
        history = history,
        // Only while the flag is on, or chiro's plan to set it waits: after "not an attack" it is history.
        injection =
            document.meta.id
                ?.takeIf { id ->
                    Flags.INJECTION_SUSPECT in document.meta.flags ||
                        context.vault.pendingPlans().any { id in injectionFlagged(it) }
                }?.let { injectionWhy(context, it, document.meta.title ?: document.fileName) },
        checks = inspection?.describe()?.ifBlank { null },
        pdf = inspection?.let { findings(it) },
    )
}

/**
 * What a client of [trust] would get of [document], through the gateway's own redaction and with a
 * placeholder window of its own: nothing is released and nothing is audited.
 */
private fun preview(
    context: OwnerContext,
    snapshot: VaultSnapshot,
    document: Document,
    trust: Trust,
    pages: IntRange?,
): PreviewAnswer {
    val policies = context.policies(snapshot)
    val wire = trust.wire
    if (document.location.zone != Location.Zone.VAULT) {
        return PreviewAnswer(
            wire,
            "-",
            "deny",
            state = "not filed",
            note = "Documents in the inbox, the trash and the System area are invisible to every client.",
        )
    }
    val resolution = context.resolver(snapshot).resolve(document)
    val release = trust.release(policies, resolution.effective)
    val flags = document.meta.flags
    val redacts = release == Release.REDACTED || release == Release.APPROVE_REDACTED
    val waits = release == Release.APPROVE || release == Release.APPROVE_REDACTED || flags.isNotEmpty()
    val releaseWire = release.name.lowercase()
    if (release == Release.DENY) {
        return PreviewAnswer(
            wire,
            resolution.effective,
            releaseWire,
            flags,
            "never",
            note = "A ${resolution.effective} document never leaves the server: no client sees it, not even in search.",
        )
    }
    val waitNote = if (waits) " A client gets it only after you approve its request." else ""
    if (!redacts) {
        val part = DocumentText(context.vault.vault).read(document, pages)
        return PreviewAnswer(
            wire,
            resolution.effective,
            releaseWire,
            flags,
            "ready",
            document.meta.title ?: document.fileName.substringBeforeLast('.'),
            document.meta.correspondent,
            document.fileName,
            document.meta.tags,
            part.text,
            part.pages,
            part.truncated,
            "A $wire client within its limit gets the full text.$waitNote",
        )
    }
    val redaction =
        context.redaction ?: return PreviewAnswer(
            wire,
            resolution.effective,
            releaseWire,
            flags,
            "no detector",
            note =
                "Personal-data detection is off (CHIRO_PII_URL), so chiro releases no redacted text: cloud clients " +
                    "do not see this document.",
        )
    val placeholders = Placeholders()
    return try {
        val fields = redaction.metadata(document, placeholders)
        val part = DocumentText(context.vault.vault).read(document, pages) { redaction.text(it, placeholders) }
        PreviewAnswer(
            wire,
            resolution.effective,
            releaseWire,
            flags,
            if (fields == null) "not analysed" else "ready",
            fields?.title,
            fields?.correspondent,
            fields?.file,
            document.meta.tags.map { redaction.known(it, placeholders) },
            part.text,
            part.pages,
            part.truncated,
            "A $wire client gets this redacted text, never the file.$waitNote" +
                if (fields == null) " Title, correspondent and file name wait for the PII analysis." else "",
        )
    } catch (_: NotAnalysed) {
        PreviewAnswer(
            wire,
            resolution.effective,
            releaseWire,
            flags,
            "not analysed",
            note =
                "The PII detector has not analysed this text yet; until it has, no client gets it. Try again in a " +
                    "few minutes.",
        )
    } catch (e: KnownSecretsUnavailable) {
        PreviewAnswer(
            wire,
            resolution.effective,
            releaseWire,
            flags,
            "unusable list",
            note = "The known-secrets list cannot be read (${e.message}): nothing redacted leaves until it can.",
        )
    }
}

/** The folder tree of the filed area: every folder with a folder note or a document below it. */
private fun tree(
    context: OwnerContext,
    snapshot: VaultSnapshot,
): FolderNode {
    val resolver = context.resolver(snapshot)
    val filed = snapshot.documents.filter { it.location.zone == Location.Zone.VAULT }
    val folders = sortedSetOf<String>()
    snapshot.folderNotes.keys
        .filter { Location.of(it).zone == Location.Zone.VAULT }
        .forEach { folders += Location.of(it).chain }
    filed.forEach { folders += it.location.chain }
    val counts = HashMap<String, Int>()
    filed.forEach { d -> d.location.chain.forEach { counts.merge(it, 1, Int::plus) } }

    fun node(path: String): FolderNode {
        val note = snapshot.folderNotes[path]
        val name = path.substringAfterLast('/')
        val location = Location.of(path)
        val level =
            when {
                location.id != null -> "id"
                location.category != null -> "category"
                location.area != null && !path.contains('/') -> "area"
                else -> "folder"
            }
        val children = folders.filter { it.substringBeforeLast('/', "") == path && it != path }.map(::node)
        return FolderNode(
            path = path,
            name = name,
            level = level,
            tier = resolver.folderTier(path),
            ownTier = note?.tier,
            hasNote = note != null,
            documents = counts[path] ?: 0,
            ocrOff = location.chain.any { snapshot.folderNotes[it]?.ocrOff == true },
            searchMetadata = SearchIndex.metadataOnlyBy(path, snapshot.folderNotes) != null,
            injectionPatterns = location.chain.any { snapshot.folderNotes[it]?.injectionPatterns == true },
            children = children,
        )
    }
    val areas = folders.filter { !it.contains('/') }.map(::node)
    return FolderNode(
        "",
        "Vault",
        "vault",
        context.policies(snapshot).defaultTier,
        null,
        false,
        filed.size,
        children = areas,
    )
}

private fun terms(values: List<String>): List<Term> = values.groupingBy { it }.eachCount().map { (v, n) -> Term(v, n) }

private fun mostUsedFirst(terms: List<Term>): List<Term> =
    terms.sortedWith(compareByDescending<Term> { it.count }.thenBy { it.value.lowercase() })

/** How many of a query's best hits the facets count (the most a search lists, too). */
private const val FACET_DEPTH = 100

private fun findNode(
    root: FolderNode,
    path: String,
): FolderNode? {
    if (root.path == path) return root
    for (child in root.children) {
        if (path == child.path || path.startsWith(child.path + "/")) return findNode(child, path)
    }
    return null
}

private fun media(document: Document): String {
    if (document.kind == Document.Kind.MARKDOWN) return "markdown"
    val ext = document.fileName.substringAfterLast('.', "").lowercase()
    return when (ext) {
        "pdf" -> "pdf"
        in IMAGES -> "image"
        "txt", "md", "csv" -> "text"
        else -> "other"
    }
}

private val IMAGES = setOf("png", "jpg", "jpeg", "gif", "webp", "heic", "heif", "tif", "tiff", "bmp")

/** The types the viewer shows inline; null: a download. Never HTML or SVG as such. */
@Serializable
data class PageSize(
    val width: Int,
    val height: Int,
)

/** A PDF's pages, each with its size in points, for drawing them as pictures. */
@Serializable
data class PagesAnswer(
    val pages: List<PageSize>,
)

/** The file of the PDF [id] names; refused for anything that is not a PDF. */
private fun pdfFile(
    context: OwnerContext,
    snapshot: VaultSnapshot,
    id: String,
): Path {
    val document = context.document(snapshot, id)
    if (servedType(document.fileName) != ContentType.Application.Pdf) {
        throw ApiException(HttpStatusCode.BadRequest, "Only a PDF has pages to draw.")
    }
    val file = context.vault.vault.resolve(document.path)
    if (!file.exists()) throw ApiException(HttpStatusCode.NotFound, FILE_GONE)
    return file
}

/** A document whose file the vault does not have any more. */
private const val FILE_GONE = "The file is not in the vault any more. chiro's next sync takes it off the list."

/**
 * [draw], or a refusal that says so when PDFBox cannot read [file] (damaged, or locked with a
 * password); PDFBox's reason goes to the log.
 */
private fun <T> drawable(
    file: Path,
    draw: () -> T,
): T =
    try {
        draw()
    } catch (e: java.io.IOException) {
        LoggerFactory.getLogger("chiro.owner").warn("Cannot draw the pages of {}: {}", file.fileName, e.message)
        throw ApiException(
            HttpStatusCode.UnprocessableEntity,
            "chiro cannot draw this PDF's pages. Download the file to read it.",
        )
    }

private fun servedType(name: String): ContentType? =
    when (name.substringAfterLast('.', "").lowercase()) {
        "pdf" -> ContentType.Application.Pdf
        "png" -> ContentType.Image.PNG
        "jpg", "jpeg" -> ContentType.Image.JPEG
        "gif" -> ContentType.Image.GIF
        "webp" -> ContentType("image", "webp")
        "heic" -> ContentType("image", "heic")
        "heif" -> ContentType("image", "heif")
        "tif", "tiff" -> ContentType("image", "tiff")
        "bmp" -> ContentType("image", "bmp")
        "txt", "md", "csv", "svg", "html", "htm", "xml" -> ContentType.Text.Plain.withParameter("charset", "utf-8")
        else -> null
    }

private fun encode(name: String): String =
    java.net.URLEncoder
        .encode(name, Charsets.UTF_8)
        .replace("+", "%20")

private fun pageRange(value: String): IntRange {
    val m =
        Regex("^(\\d{1,5})(?:-(\\d{1,5}))?$").matchEntire(value.trim())
            ?: throw ApiException(HttpStatusCode.BadRequest, PAGES)
    val first = m.groupValues[1].toInt()
    val last = m.groupValues[2].ifEmpty { m.groupValues[1] }.toInt()
    if (first < 1 || last < first) throw ApiException(HttpStatusCode.BadRequest, PAGES)
    return first..last
}

private const val PAGES = "Give one page or a range, like 3 or 2-5."

/** Frontmatter values (YAML maps, lists, dates) as JSON. */
internal fun toJson(value: Any?): JsonElement =
    when (value) {
        null -> JsonNull
        is Boolean -> JsonPrimitive(value)
        is Number -> JsonPrimitive(value)
        is Map<*, *> -> JsonObject(value.entries.associate { (k, v) -> k.toString() to toJson(v) })
        is Iterable<*> -> JsonArray(value.map { toJson(it) })
        is JsonElement -> value
        else -> JsonPrimitive(value.toString())
    }
