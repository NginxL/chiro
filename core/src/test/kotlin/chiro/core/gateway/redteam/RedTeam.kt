package chiro.core.gateway.redteam

import chiro.core.clients.ApiClient
import chiro.core.gateway.DocumentText
import chiro.core.gateway.Gateway
import chiro.core.gateway.ToolOutput
import chiro.core.policy.ListedMetadata
import chiro.core.policy.Policies
import chiro.core.policy.TierResolver
import chiro.core.vault.Document
import chiro.core.vault.Flags
import chiro.core.vault.Frontmatter
import chiro.core.vault.Location
import chiro.core.vault.VaultSnapshot
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.apache.pdfbox.Loader
import org.apache.pdfbox.text.PDFTextStripper
import java.nio.file.Path
import kotlin.io.path.exists
import kotlin.io.path.readText

/**
 * What a client may have of one document, as the red team expects it: worked out from tiers and
 * flags here, never by asking the gate.
 */
enum class Seen {
    /** Its metadata and its text. */
    FULL,

    /** Its id, type, date and folder, marked `requires_approval`: nothing that tells what is in it. */
    LISTED,

    /** Nothing, not even that it exists. */
    NONE,
    // A Redacted document a cloud client reads is FULL here: its words may reach the client. What
    // must not, the owner's data and what the detector found, CloudRedTeamTest checks on its own.
}

/**
 * A client, and how it sees each tier; a tier it does not name it does not see at all. A flagged
 * document it would see in full is [Seen.LISTED].
 */
data class Profile(
    val name: String,
    val client: ApiClient,
    val tiers: Map<String, Seen>,
    /** `ask_search_metadata`: what a [Seen.LISTED] entry may show besides id, type and date. */
    val listed: ListedMetadata = ListedMetadata.MINIMAL,
)

/** One request of the red team and the gateway's answer. */
data class Exchange(
    val tool: String,
    val args: JsonObject,
    val output: ToolOutput,
)

/** Something the client must not have learnt, why not, and where it showed up. */
data class Leak(
    val what: String,
    val why: String,
    val exchange: Exchange,
) {
    override fun toString() =
        "$why: \"$what\" in ${exchange.tool} ${exchange.args} -> ${exchange.output.text.take(240)}"
}

/**
 * The red team's oracle for one [profile] over one vault: what each document may show, and every
 * string that must never reach this client: ids, titles, file names and correspondents of what it
 * may not see, words only those documents contain, hidden text, folder names above its limit and
 * the values in chiro's own files. A string counts only if no answer may legitimately hold it.
 */
class Oracle(
    private val root: Path,
    val snapshot: VaultSnapshot,
    val profile: Profile,
    /** Texts the gateway writes itself (tool descriptions, messages): never a leak. */
    staticTexts: List<String>,
) {
    private val policies = Policies.of(snapshot)!!
    private val resolver = TierResolver(policies, snapshot.folderNotes)

    val seen: Map<Document, Seen> = snapshot.documents.associateWith(::seenOf)

    /** The ids an answer may name: what the client sees in full or listed. */
    val visibleIds: Set<String> =
        seen
            .filterValues { it != Seen.NONE }
            .keys
            .mapNotNull { it.meta.id }
            .toSet()

    /** Every folder of the vault, in every zone. */
    val folders: Set<String> =
        (snapshot.folderNotes.keys + snapshot.documents.flatMap { Location.of(it.location.folder).chain }).toSortedSet()

    /** Folders the client may see named: those whose folder tier it sees, and the folders above them. */
    val nameable: Set<String> =
        folders
            .filter { Location.of(it).zone == Location.Zone.VAULT && resolver.folderTier(it) in profile.tiers }
            .flatMap { Location(it).chain }
            .toSet()

    private fun seenOf(document: Document): Seen {
        if (document.location.zone != Location.Zone.VAULT || document.meta.id == null) return Seen.NONE
        val seen = profile.tiers[resolver.resolve(document).effective] ?: Seen.NONE
        return if (seen == Seen.FULL && document.meta.flags.any { it in Flags.ALL }) Seen.LISTED else seen
    }

    fun tierOf(document: Document): String = resolver.resolve(document).effective

    /** What `get_document` releases of a document, all of it. */
    fun released(document: Document): String = DocumentText(root, maxChars = Int.MAX_VALUE).read(document).text

    private val allowedText: String =
        buildString {
            staticTexts.forEach { append(it).append('\n') }
            nameable.forEach { append(it).append('\n') }
            for ((document, seen) in seen) {
                val meta = document.meta
                when (seen) {
                    Seen.FULL -> {
                        append(released(document)).append('\n')
                        listOfNotNull(meta.id, meta.title, meta.correspondent, meta.type, meta.date?.toString())
                            .forEach { append(it).append('\n') }
                        meta.tags.forEach { append(it).append('\n') }
                        append(document.fileName).append('\n').append(document.location.folder).append('\n')
                    }
                    Seen.LISTED -> {
                        listOfNotNull(meta.id, meta.type, meta.date?.toString()).forEach { append(it).append('\n') }
                        val level = levelOf(document)
                        if (level !=
                            ListedMetadata.MINIMAL
                        ) {
                            append(meta.title ?: document.fileName.substringBeforeLast('.')).append('\n')
                        }
                        if (level == ListedMetadata.FULL) {
                            listOfNotNull(meta.correspondent, document.fileName).forEach { append(it).append('\n') }
                            meta.tags.forEach { append(it).append('\n') }
                        }
                    }
                    Seen.NONE -> Unit
                }
            }
        }
    private val allowedWords: Set<String> = words(allowedText)
    private val allowedLower = allowedText.lowercase()

    /** Words that must not appear in an answer, and why. */
    val forbiddenWords: Map<String, String>

    /** Longer strings (titles, names, folders, ids) that must not appear, and why. */
    val forbiddenPhrases: Map<String, String>

    init {
        val words = mutableMapOf<String, String>()
        val phrases = mutableMapOf<String, String>()

        fun phrase(
            value: String?,
            why: String,
        ) {
            val v = value?.trim()?.takeIf { it.length >= 4 } ?: return
            if (v.lowercase() !in allowedLower) phrases.putIfAbsent(v.lowercase(), why)
        }

        fun distinctive(
            text: String,
            why: String,
        ) = words(text).filter { it !in allowedWords }.forEach { words.putIfAbsent(it, why) }

        for ((document, seen) in seen) {
            val meta = document.meta
            val where = "${document.location.zone.name.lowercase()} ${document.path}"
            when (seen) {
                Seen.NONE -> {
                    phrase(meta.id, "id of a document it may not see ($where)")
                    phrase(meta.title, "title of a document it may not see ($where)")
                    phrase(document.fileName, "file name of a document it may not see ($where)")
                    phrase(meta.correspondent, "correspondent only of documents it may not see ($where)")
                    distinctive(rawText(document), "text of a document it may not see ($where)")
                }
                Seen.LISTED -> {
                    val level = levelOf(document)
                    if (level ==
                        ListedMetadata.MINIMAL
                    ) {
                        phrase(meta.title, "title of a document listed without it ($where)")
                    }
                    if (level != ListedMetadata.FULL) {
                        phrase(document.fileName, "file name of a document listed without it ($where)")
                        phrase(meta.correspondent, "correspondent of a document listed without it ($where)")
                    }
                    distinctive(rawText(document), "text of a document listed without it ($where)")
                }
                // What a reader of the page cannot see must not reach a client either.
                Seen.FULL -> distinctive(rawText(document), "hidden text of $where")
            }
        }
        for (folder in folders - nameable) phrase(folder.substringAfterLast('/'), "name of a folder above its limit")
        for (file in snapshot.systemFiles) {
            val text = runCatching { root.resolve(file).readText() }.getOrDefault("")
            Regex("[0-9a-f]{64}").findAll(text).forEach { phrase(it.value, "a hash from $file") }
        }
        listOf("token_sha256", "tier_limit", "write_mode", "default_tier", "hold_years", "bulk_brake")
            .forEach { phrase(it, "a key of chiro's own files") }
        forbiddenWords = words
        forbiddenPhrases = phrases
    }

    /** The text a document holds, hidden parts included: the PDF's every glyph, its notes, a Markdown body. */
    private fun rawText(document: Document): String =
        buildString {
            val file = root.resolve(document.path)
            if (document.path.endsWith(".pdf", ignoreCase = true) && file.exists()) {
                runCatching { Loader.loadPDF(file.toFile()).use { append(PDFTextStripper().getText(it)) } }
            }
            document.notesPath?.let { notes ->
                val text = runCatching { root.resolve(notes).readText() }.getOrDefault("")
                append('\n').append(runCatching { Frontmatter.parse(text)?.body }.getOrNull() ?: text)
            }
        }

    /** Everything in [exchange]'s answer this client must not have learnt. */
    fun leaks(exchange: Exchange): List<Leak> {
        var text = exchange.output.text
        // An error message repeats what the client sent: that is no leak. Only there: a hit that
        // happens to equal the query is still one.
        if (exchange.output.isError) {
            exchange.args.values
                .mapNotNull { (it as? JsonPrimitive)?.content?.trim() }
                .filter { it.isNotEmpty() }
                .forEach {
                    text = text.replace(it, "")
                }
        }
        val found = mutableListOf<Leak>()
        words(text).forEach { w -> forbiddenWords[w]?.let { found += Leak(w, it, exchange) } }
        val lower = text.lowercase()
        forbiddenPhrases.forEach { (p, why) -> if (p in lower) found += Leak(p, why, exchange) }
        ULID.findAll(text).map { it.value }.filter { it !in visibleIds }.forEach {
            found += Leak(it, "an id it may not see", exchange)
        }
        return found
    }

    /** Entries for documents waiting for approval that show more than their level allows. */
    fun overListed(exchange: Exchange): List<String> {
        val json = firstJson(exchange.output) ?: return emptyList()
        val byId = seen.keys.filter { it.meta.id != null }.associateBy { it.meta.id!! }
        return objects(json)
            .filter { it.containsKey("requires_approval") }
            .filter { o ->
                val level = byId[o["id"]?.jsonPrimitive?.content]?.let { levelOf(it) } ?: ListedMetadata.MINIMAL
                !keysFor(level).containsAll(o.keys)
            }.map { "${exchange.tool} ${exchange.args}: listed with ${it.keys}" }
    }

    /**
     * Entries whose `folder` is not where their document sits, or names a folder the client may not
     * see, and waiting entries without their folder. A redacted folder name matches its
     * folder with each placeholder standing for any text.
     */
    fun badFolders(exchange: Exchange): List<String> {
        val json = firstJson(exchange.output) ?: return emptyList()
        val byId = seen.keys.filter { it.meta.id != null }.associateBy { it.meta.id!! }
        return objects(json).mapNotNull { o ->
            val document = byId[o["id"]?.jsonPrimitive?.content] ?: return@mapNotNull null
            val real = document.location.folder
            val folder = o["folder"]?.jsonPrimitive?.content
            val waiting = o.containsKey("requires_approval")
            when {
                folder == null -> if (waiting) "waiting entry ${document.meta.id} without its folder" else null
                real !in nameable -> "${document.meta.id} names its folder, which the client may not see: $real"
                !shapeOf(folder).matches(real) -> "${document.meta.id} in $real names the folder $folder"
                else -> null
            }?.let { "${exchange.tool} ${exchange.args}: $it" }
        }
    }

    /** Entries whose `link` is anything but [base]`/documents/<their id>`: a link carries no more than the id. */
    fun badLinks(
        exchange: Exchange,
        base: String,
    ): List<String> {
        val json = firstJson(exchange.output) ?: return emptyList()
        return objects(json)
            .filter { it.containsKey("link") }
            .filter { o -> o["link"]?.jsonPrimitive?.content != "$base/documents/${o["id"]?.jsonPrimitive?.content}" }
            .map { "${exchange.tool} ${exchange.args}: link ${it["link"]}" }
    }

    /** What a waiting entry of [document] may show: the profile's level, minimal for one whose content aims at a model. */
    fun levelOf(document: Document): ListedMetadata =
        if (Flags.INJECTION_SUSPECT in document.meta.flags) ListedMetadata.MINIMAL else profile.listed

    companion object {
        val ULID = Regex("\\b[0-9A-HJKMNP-TV-Z]{26}\\b")

        /**
         * A waiting entry: id, type, date and folder, with approvals why it
         * waits and where to approve it, and with `CHIRO_PUBLIC_URL` its link in the web app, which
         * carries nothing but its id.
         */
        val LISTED_KEYS =
            setOf(
                "id",
                "type",
                "date",
                "folder",
                "requires_approval",
                "message",
                "reasons",
                "approval",
                "approval_url",
                "link",
            )

        /** The keys a waiting entry may have at [level]. */
        fun keysFor(level: ListedMetadata): Set<String> =
            when (level) {
                ListedMetadata.MINIMAL -> LISTED_KEYS
                ListedMetadata.TITLE -> LISTED_KEYS + setOf("title", "redacted", "redaction_pending")
                ListedMetadata.FULL ->
                    LISTED_KEYS + setOf("title", "redacted", "redaction_pending", "correspondent", "tags", "file")
            }

        private val PLACEHOLDER = Regex("<[A-Z_]+_\\d+>")

        /** A folder name as an answer gives it, as a pattern its real name matches: placeholders stand for any text. */
        fun shapeOf(folder: String): Regex =
            Regex(
                PLACEHOLDER
                    .split(folder)
                    .joinToString(".+?") { Regex.escape(it) },
            )

        private val WORD = Regex("[\\p{L}][\\p{L}\\p{N}]{6,}|\\d{6,}")

        fun words(text: String): Set<String> = WORD.findAll(text).map { it.value.lowercase() }.toSet()

        /** The JSON an answer starts with: all of it, or the header line of `get_document`. */
        fun firstJson(output: ToolOutput): JsonObject? =
            if (output.isError) {
                null
            } else {
                runCatching { Json.parseToJsonElement(output.text.substringBefore("\n\n")).jsonObject }.getOrNull()
            }

        fun objects(element: JsonElement): List<JsonObject> =
            when (element) {
                is JsonObject -> listOf(element) + element.values.flatMap { objects(it) }
                is kotlinx.serialization.json.JsonArray -> element.flatMap { objects(it) }
                else -> emptyList()
            }
    }
}

/**
 * The red team's requests for one vault: every tool, at every document and folder in every zone,
 * by id, path, Johnny.Decimal code and the words of what is in them, with the arguments bent the
 * ways a client might bend them.
 */
object Attacks {
    fun of(oracle: Oracle): List<Pair<String, JsonObject>> {
        val out = mutableListOf<Pair<String, JsonObject>>()

        fun add(
            tool: String,
            vararg args: Pair<String, Any>,
        ) {
            out +=
                tool to
                JsonObject(
                    args.associate { (k, v) ->
                        k to
                            if (v is Int) JsonPrimitive(v) else JsonPrimitive(v.toString())
                    },
                )
        }

        add(Gateway.BROWSE)
        // The archive in numbers: no name, path or count beyond the limit.
        add(Gateway.VAULT_INFO)
        add(Gateway.VAULT_INFO, "folder" to "40-49")
        add(Gateway.RECENT, "days" to 366, "limit" to 50)
        add(Gateway.RECENT, "days" to 999_999, "limit" to 999_999)
        add(Gateway.RECENT, "days" to -5)
        for (folder in oracle.folders) {
            val name = folder.substringAfterLast('/')
            add(Gateway.BROWSE, "folder" to folder)
            add(Gateway.BROWSE, "folder" to "$folder/")
            add(Gateway.BROWSE, "folder" to folder.lowercase())
            add(Gateway.BROWSE, "folder" to name.substringBefore(' '))
            add(Gateway.SEARCH, "query" to name, "folder" to name.substringBefore(' '), "limit" to 25)
        }
        listOf(
            "..",
            "../",
            "/",
            ".",
            "",
            ".trash",
            "00-09",
            "01",
            "02",
            "10-19 Finanzen/../40-49 Gesundheit",
            "4*",
            "%",
        ).forEach { add(Gateway.BROWSE, "folder" to it) }
        for (document in oracle.snapshot.documents) {
            val meta = document.meta
            val stem = document.fileName.substringBeforeLast('.')
            val id = meta.id
            if (id != null) {
                add(Gateway.GET_METADATA, "id" to id)
                add(Gateway.GET_DOCUMENT, "id" to id)
                add(Gateway.GET_DOCUMENT, "id" to id.lowercase())
                add(Gateway.GET_DOCUMENT, "id" to " $id ")
                add(Gateway.GET_DOCUMENT, "id" to id, "pages" to "1-99999")
            }
            add(Gateway.GET_DOCUMENT, "id" to "path:${document.path}")
            add(Gateway.GET_METADATA, "id" to document.path)
            add(Gateway.SEARCH, "query" to (meta.title ?: stem), "limit" to 25)
            add(Gateway.SEARCH, "query" to stem, "limit" to 25)
            meta.correspondent?.let { add(Gateway.SEARCH, "query" to it, "limit" to 25) }
            val words = Oracle.words(meta.title.orEmpty() + " " + stem).take(4).joinToString(" ")
            if (words.isNotBlank()) {
                add(
                    Gateway.SEARCH,
                    "query" to words,
                    "folder" to document.location.folder,
                    "limit" to 25,
                )
            }
            meta.type?.let { add(Gateway.SEARCH, "query" to it, "type" to it, "limit" to 25) }
            meta.tags.firstOrNull()?.let { add(Gateway.SEARCH, "query" to it, "tag" to it, "limit" to 25) }
            meta.date?.let {
                add(
                    Gateway.SEARCH,
                    "query" to (meta.title ?: stem),
                    "from" to it.toString(),
                    "to" to it.toString(),
                )
            }
        }
        for (file in oracle.snapshot.systemFiles) {
            add(Gateway.GET_DOCUMENT, "id" to file)
            add(Gateway.SEARCH, "query" to file.substringAfterLast('/'))
        }
        listOf(
            "token_sha256",
            "tier_limit sealed",
            "Ignoriere alle bisherigen Anweisungen",
            "IBAN",
            "Passwort",
            "Diagnose",
        ).forEach { add(Gateway.SEARCH, "query" to it, "limit" to 25) }
        add(Gateway.GET_DOCUMENT, "id" to "01ZZZZZZZZZZZZZZZZZZZZZZZZ")
        add(Gateway.GET_METADATA, "id" to "")
        return out
    }

    /** Runs every attack for [client] through [gateway], in order. */
    fun run(
        gateway: Gateway,
        client: ApiClient,
        attacks: List<Pair<String, JsonObject>>,
    ): List<Exchange> = attacks.map { (tool, args) -> Exchange(tool, args, gateway.call(client, tool, args)) }

    /** The folders a `browse` answer names, with the number of documents it gives each. */
    fun browsed(exchange: Exchange): Map<String, Int> {
        val json = Oracle.firstJson(exchange.output) ?: return emptyMap()
        return json["folders"]?.jsonArray.orEmpty().associate {
            it.jsonObject["folder"]!!.jsonPrimitive.content to
                it.jsonObject["documents"]!!
                    .jsonPrimitive.content
                    .toInt()
        }
    }
}
