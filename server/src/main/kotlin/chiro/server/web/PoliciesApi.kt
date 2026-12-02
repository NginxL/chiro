package chiro.server.web

import chiro.core.clients.Tokens
import chiro.core.journal.JournalEvent
import chiro.core.policy.Policies
import chiro.core.policy.Release
import chiro.core.policy.TierResolver
import chiro.core.vault.FolderNote
import chiro.core.vault.FrontmatterWriter
import chiro.core.vault.Location
import chiro.core.vault.SchemaCheck
import chiro.core.vault.VaultSnapshot
import io.ktor.http.HttpStatusCode
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import kotlinx.serialization.Serializable
import org.snakeyaml.engine.v2.api.Load
import org.snakeyaml.engine.v2.api.LoadSettings
import java.time.LocalDate
import kotlin.io.path.readText

@Serializable
data class PolicySettings(
    val defaultTier: String,
    /** `text` or `none`. */
    val askSearch: String,
    /** `minimal`, `title` or `full`. */
    val askSearchMetadata: String,
    val trashRetentionDays: Int,
    val bulkBrakeDocuments: Int,
    val bulkBrakeKilobytes: Int,
    /** Requests to see values in clear per client and hour. */
    val bulkBrakeReveals: Int = 10,
    /** `keep` or `idle`. */
    val searchModel: String = "idle",
)

@Serializable
data class TierView(
    val id: String,
    val name: String,
    val local: String,
    val cloud: String,
    /** `reveal: approve`: a client given it redacted may ask to see single values in clear. */
    val reveal: Boolean = false,
)

@Serializable
data class RuleView(
    val name: String,
    /** The conditions in words: "tags tax; type payslip". */
    val match: String,
    val tier: String? = null,
    val holdYears: Int? = null,
    /** The conditions one by one, for the form: a list means any of them. */
    val tags: List<String> = emptyList(),
    val types: List<String> = emptyList(),
    val correspondents: List<String> = emptyList(),
    val paths: List<String> = emptyList(),
)

@Serializable
data class PoliciesAnswer(
    val path: String,
    val text: String,
    /** The SHA-256 of [text]: a change names it, so two editors do not overwrite each other. */
    val sha256: String,
    val settings: PolicySettings,
    val tiers: List<TierView>,
    val rules: List<RuleView>,
    /** Whether the form can write tiers and rules back without losing what the file says. */
    val formEditable: Boolean = true,
    /** `tiers` or `rules` to why that part is edited as text. */
    val formLimits: Map<String, String> = emptyMap(),
    /** Comments inside the `rules:` block, which a change of the rules in the form drops. */
    val rulesComments: Int = 0,
)

@Serializable
data class PolicySettingsRequest(
    val sha256: String,
    val defaultTier: String? = null,
    val askSearch: String? = null,
    val askSearchMetadata: String? = null,
    val trashRetentionDays: Int? = null,
    val bulkBrakeDocuments: Int? = null,
    val bulkBrakeKilobytes: Int? = null,
    val bulkBrakeReveals: Int? = null,
    val searchModel: String? = null,
    val confirm: Boolean = false,
)

@Serializable
data class PolicyTextRequest(
    val sha256: String,
    val text: String,
    val confirm: Boolean = false,
)

/** What a change of policies or a folder note does to the filed documents' effective tiers. */
@Serializable
data class TierImpact(
    /** "open → ask": how many documents. */
    val changes: Map<String, Int>,
    val looser: Int,
    val tighter: Int,
    /** Why the change is refused, if it is. */
    val errors: List<String> = emptyList(),
    /** Tiers the change lets clients ask for values in clear (`reveal: approve`): asks first, like a looser tier. */
    val revealOn: List<String> = emptyList(),
    /** What the change does to what tiers give clients; a looser one asks first, like a looser tier. */
    val releases: List<ReleaseChange> = emptyList(),
)

/** A tier gives one kind of client something else now: `full` → `redacted`, say. */
@Serializable
data class ReleaseChange(
    val tier: String,
    /** `local` or `cloud`. */
    val client: String,
    val before: String,
    val after: String,
    /** The client gets more than before: more of the text, or it without your approval. */
    val looser: Boolean,
)

@Serializable
data class FolderSettingsView(
    val folder: String,
    val name: String,
    val level: String,
    val hasNote: Boolean,
    val tier: String? = null,
    val ocrOff: Boolean = false,
    val searchMetadata: Boolean = false,
    /** `injection: patterns`: the injection classifier skips this folder. */
    val injectionPatterns: Boolean = false,
    val trashRetentionDays: Int? = null,
    /** `true` or a date. */
    val hold: String? = null,
    /** The tier this folder gets without a `tier` of its own: what the folders above set, else `default_tier`. */
    val inheritedTier: String,
    /** The folder above whose note sets [inheritedTier]; null when none sets a tier and `default_tier` applies. */
    val tierSetBy: String? = null,
    val defaultTier: String,
    /** The folder above whose `hold` holds everything below it today, if one does. */
    val heldBy: String? = null,
    /** The retention without one of its own: the nearest folder above that sets one, else `trash.retention_days`. */
    val inheritedTrashRetentionDays: Int,
    val trashRetentionBy: String? = null,
    /** The highest folder above that sets `ocr: off`, `search: metadata` or `injection: patterns`, if one does. */
    val ocrOffBy: String? = null,
    val searchMetadataBy: String? = null,
    val injectionPatternsBy: String? = null,
    val documents: Int,
    val tiers: List<String>,
)

@Serializable
data class FolderSettingsRequest(
    val folder: String,
    /** A tier, or "" for none (inherit). */
    val tier: String = "",
    val ocrOff: Boolean = false,
    val searchMetadata: Boolean = false,
    val injectionPatterns: Boolean = false,
    val trashRetentionDays: Int? = null,
    /** "", "true" or a date YYYY-MM-DD. */
    val hold: String = "",
    val confirm: Boolean = false,
)

/** The policy editor and the folder settings: the owner's, journalled. */
internal fun Route.policyRoutes(context: OwnerContext) {
    get("/policies") {
        val snapshot = context.snapshot()
        val (path, text) = policyFile(context, snapshot)
        val p = context.policies(snapshot)
        val shape = PolicyForm.shape(text)
        call.respond(
            PoliciesAnswer(
                path,
                text,
                Tokens.sha256(text),
                PolicySettings(
                    p.defaultTier,
                    if (p.askSearchText) "text" else "none",
                    p.askSearchMetadata.wire,
                    p.trashRetentionDays,
                    p.bulkBrake.documents,
                    p.bulkBrake.kilobytes,
                    p.bulkBrake.reveals,
                    if (p.searchModelKeep) "keep" else "idle",
                ),
                p.tiers.map {
                    TierView(
                        it.id,
                        it.name,
                        it.local.name.lowercase(),
                        it.cloud.name.lowercase(),
                        it.reveal,
                    )
                },
                p.rules.map { r ->
                    val match =
                        listOfNotNull(
                            r.tags.takeIf { it.isNotEmpty() }?.let { "tags ${it.joinToString()}" },
                            r.types.takeIf { it.isNotEmpty() }?.let { "type ${it.joinToString()}" },
                            r.correspondents.takeIf { it.isNotEmpty() }?.let { "correspondent ${it.joinToString()}" },
                            r.paths.takeIf { it.isNotEmpty() }?.let { "path ${it.joinToString()}" },
                        ).joinToString("; ")
                    RuleView(r.name, match, r.tier, r.holdYears, r.tags, r.types, r.correspondents, r.paths)
                },
                formEditable = shape.limits.isEmpty(),
                formLimits = shape.limits,
                rulesComments = shape.rulesComments,
            ),
        )
    }
    post("/policies/check") {
        val r = call.receive<PolicyTextRequest>()
        val snapshot = context.snapshot()
        call.respond(impactOf(context, snapshot, r.text))
    }
    put("/policies/settings") {
        val r = call.receive<PolicySettingsRequest>()
        val snapshot = context.snapshot()
        val (_, text) = policyFile(context, snapshot)
        var edited = text
        r.defaultTier?.let { edited = YamlLines.setTop(edited, "default_tier", it) }
        r.askSearch?.let { edited = YamlLines.setTop(edited, "ask_search", it) }
        r.askSearchMetadata?.let { edited = YamlLines.setTop(edited, "ask_search_metadata", it) }
        r.searchModel?.let { edited = YamlLines.setTop(edited, "search_model", it) }
        r.trashRetentionDays?.let { edited = YamlLines.setNested(edited, "trash", "retention_days", it.toString()) }
        r.bulkBrakeDocuments?.let { edited = YamlLines.setNested(edited, "bulk_brake", "documents", it.toString()) }
        r.bulkBrakeKilobytes?.let { edited = YamlLines.setNested(edited, "bulk_brake", "kilobytes", it.toString()) }
        r.bulkBrakeReveals?.let { edited = YamlLines.setNested(edited, "bulk_brake", "reveals", it.toString()) }
        call.respond(savePolicies(context, snapshot, r.sha256, edited, r.confirm))
    }
    put("/policies") {
        val r = call.receive<PolicyTextRequest>()
        val snapshot = context.snapshot()
        call.respond(savePolicies(context, snapshot, r.sha256, r.text, r.confirm))
    }
    // The whole page as a form: the new text is built from the file, then checked and
    // saved like the text editor's.
    post("/policies/form/check") {
        val r = call.receive<PolicyFormRequest>()
        val snapshot = context.snapshot()
        val (_, text) = policyFile(context, snapshot)
        val impact =
            if (!isText(text, r.sha256)) {
                TierImpact(emptyMap(), 0, 0, listOf(CHANGED_MEANWHILE))
            } else {
                val built = PolicyForm.build(text, Policies.parse(text), r)
                built.text?.let { impactOf(context, snapshot, it) } ?: TierImpact(emptyMap(), 0, 0, built.errors)
            }
        call.respond(impact)
    }
    put("/policies/form") {
        val r = call.receive<PolicyFormRequest>()
        val snapshot = context.snapshot()
        val (_, text) = policyFile(context, snapshot)
        if (!isText(text, r.sha256)) throw ApiException(HttpStatusCode.Conflict, CHANGED_MEANWHILE)
        val built = PolicyForm.build(text, Policies.parse(text), r)
        val next = built.text ?: throw ApiException(HttpStatusCode.BadRequest, sentences(built.errors))
        call.respond(savePolicies(context, snapshot, r.sha256, next, r.confirm))
    }

    get("/folders/settings") {
        val snapshot = context.snapshot()
        val folder = context.folder(snapshot, call.request.queryParameters["folder"].orEmpty())
        if (Location.of(folder).zone != Location.Zone.VAULT) {
            throw ApiException(HttpStatusCode.BadRequest, "Only folders of the filed area have settings here.")
        }
        val note = snapshot.folderNotes[folder]
        val policies = context.policies(snapshot)
        val above = Location.of(folder).chain.dropLast(1)
        val resolver = TierResolver(policies, snapshot.folderNotes.filterKeys { it in above })
        val inheritedTier = resolver.folderTier(folder.substringBeforeLast('/', ""))
        val retentionBy = above.lastOrNull { snapshot.folderNotes[it]?.trashRetentionDays != null }

        fun setBy(setting: (FolderNote) -> Boolean) =
            above.firstOrNull { snapshot.folderNotes[it]?.let(setting) == true }
        call.respond(
            FolderSettingsView(
                folder = folder,
                name = folder.substringAfterLast('/'),
                level =
                    Location.of(folder).let {
                        when {
                            it.id != null -> "id"
                            it.category != null -> "category"
                            else -> "area"
                        }
                    },
                hasNote = note != null,
                tier = note?.tier,
                ocrOff = note?.ocrOff == true,
                searchMetadata = note?.searchMetadata == true,
                injectionPatterns = note?.injectionPatterns == true,
                trashRetentionDays = note?.trashRetentionDays,
                hold = note?.raw?.get("hold")?.toString(),
                inheritedTier = inheritedTier,
                tierSetBy = setBy { it.tier == inheritedTier },
                defaultTier = policies.defaultTier,
                heldBy = setBy { it.hold?.activeOn(LocalDate.now()) == true },
                inheritedTrashRetentionDays =
                    retentionBy?.let { snapshot.folderNotes[it]?.trashRetentionDays } ?: policies.trashRetentionDays,
                trashRetentionBy = retentionBy,
                ocrOffBy = setBy { it.ocrOff },
                searchMetadataBy = setBy { it.searchMetadata },
                injectionPatternsBy = setBy { it.injectionPatterns },
                documents =
                    snapshot.documents.count {
                        it.location.zone == Location.Zone.VAULT &&
                            (it.location.folder == folder || it.location.folder.startsWith("$folder/"))
                    },
                tiers = policies.tiers.map { it.id },
            ),
        )
    }
    post("/folders/settings/preview") {
        val r = call.receive<FolderSettingsRequest>()
        val snapshot = context.snapshot()
        val folder = context.folder(snapshot, r.folder)
        val raw = noteData(snapshot.folderNotes[folder], r, context.policies(snapshot))
        call.respond(folderImpact(context, snapshot, folder, raw))
    }
    put("/folders/settings") {
        val r = call.receive<FolderSettingsRequest>()
        val snapshot = context.snapshot()
        val folder = context.folder(snapshot, r.folder)
        val before = snapshot.folderNotes[folder]
        val data = noteData(before, r, context.policies(snapshot))
        val impact = folderImpact(context, snapshot, folder, data)
        if (impact.errors.isNotEmpty()) throw ApiException(HttpStatusCode.BadRequest, sentences(impact.errors))
        if (impact.looser > 0 && !r.confirm) throw ApiException(HttpStatusCode.Conflict, looser(impact.looser))
        val change = describeChange(before?.raw.orEmpty(), data)
        if (change.isEmpty()) throw ApiException(HttpStatusCode.BadRequest, "There is nothing to change.")
        context.vault.changeFolderNote(folder) { text, _ ->
            val name = folder.substringAfterLast('/')
            val written = FrontmatterWriter.write(text ?: "# $name\n", data)
            written to
                listOf(JournalEvent(type = JournalEvent.FOLDER_NOTE, by = "user", path = folder, change = change))
        }
        call.respond(Done(message = "Saved: $change."))
    }
}

private const val CHANGED_MEANWHILE = "policies.yaml changed meanwhile. Load it again."

/** The answer when [n] documents would get a looser tier: the owner confirms it first. */
private fun looser(n: Int): String =
    "${if (n == 1) "1 document gets" else "$n documents get"} a looser tier. This needs your confirmation."

/** Whether [text] is the one whose SHA-256 a form or editor names. */
private fun isText(
    text: String,
    sha256: String,
) = Tokens.sameHash(Tokens.sha256(text), sha256)

private fun policyFile(
    context: OwnerContext,
    snapshot: VaultSnapshot,
): Pair<String, String> {
    val path =
        snapshot.systemFiles.firstOrNull { it.endsWith("/policies.yaml") }
            ?: throw ApiException(HttpStatusCode.Conflict, OwnerContext.NO_POLICIES)
    return path to
        context.vault.vault
            .resolve(path)
            .readText()
}

/** Checks [text] as policies.yaml and works out what it does to every filed document's tier. */
private fun impactOf(
    context: OwnerContext,
    snapshot: VaultSnapshot,
    text: String,
): TierImpact {
    val current = context.policies(snapshot)
    val errors = mutableListOf<String>()
    val next =
        try {
            Policies.parse(text)
        } catch (e: Exception) {
            return TierImpact(emptyMap(), 0, 0, listOf("not valid: ${e.message}"))
        }

    @Suppress("UNCHECKED_CAST")
    val yaml =
        runCatching {
            Load(
                LoadSettings.builder().build(),
            ).loadFromString(text) as? Map<String, Any?>
        }.getOrNull()
    errors += SchemaCheck().check(SchemaCheck.Schema.POLICIES, yaml)
    // Tiers are the vault's vocabulary: folder notes, documents and clients name them by id.
    if (next.tiers.map { it.id } != current.tiers.map { it.id }) {
        errors +=
            "the tiers' ids and order stay as they are (${current.tiers.joinToString {
                it.id
            }}); only their names may change"
    }
    val last = next.tiers.lastOrNull()
    if (last != null && (last.local.name != "DENY" || last.cloud.name != "DENY")) {
        errors +=
            "the last tier, ${last.id}, is server-only: local and cloud stay deny, so what it holds never " +
            "leaves this server"
    }
    if (!next.isKnown(next.defaultTier)) errors += "default_tier names no tier"
    next.rules.filter { it.tier != null && !next.isKnown(it.tier!!) }.forEach {
        errors += "rule \"${it.name}\" names no tier: ${it.tier}"
    }
    if (errors.isNotEmpty()) return TierImpact(emptyMap(), 0, 0, errors)
    val releases =
        current.tiers.zip(next.tiers).flatMap { (a, b) ->
            listOf("local" to (a.local to b.local), "cloud" to (a.cloud to b.cloud))
                .filter { (_, change) -> change.first != change.second }
                .map { (client, change) ->
                    val (before, after) = change
                    ReleaseChange(b.id, client, before.name.lowercase(), after.name.lowercase(), looser(before, after))
                }
        }
    return compare(
        snapshot,
        TierResolver(current, snapshot.folderNotes),
        TierResolver(next, snapshot.folderNotes),
        current,
    ).copy(revealOn = next.tiers.filter { it.reveal && !current.reveals(it.id) }.map { it.id }, releases = releases)
}

/**
 * Whether a client gets more after than before: more of the text (full over redacted over
 * nothing), or it without your approval.
 */
private fun looser(
    before: Release,
    after: Release,
): Boolean {
    fun gives(r: Release) =
        when (r) {
            Release.FULL, Release.APPROVE -> 2
            Release.REDACTED, Release.APPROVE_REDACTED -> 1
            Release.DENY -> 0
        }

    fun asks(r: Release) = r == Release.APPROVE || r == Release.APPROVE_REDACTED || r == Release.DENY
    return gives(after) > gives(before) || (asks(before) && !asks(after))
}

private fun compare(
    snapshot: VaultSnapshot,
    before: TierResolver,
    after: TierResolver,
    policies: Policies,
    only: (chiro.core.vault.Document) -> Boolean = { true },
): TierImpact {
    val changes = sortedMapOf<String, Int>()
    var looser = 0
    var tighter = 0
    snapshot.documents
        .filter { it.location.zone == Location.Zone.VAULT && only(it) }
        .forEach { d ->
            val a = before.resolve(d).effective
            val b = after.resolve(d).effective
            if (a != b) {
                changes.merge("$a → $b", 1, Int::plus)
                if (policies.rank(b) < policies.rank(a)) looser++ else tighter++
            }
        }
    return TierImpact(changes, looser, tighter)
}

private fun savePolicies(
    context: OwnerContext,
    snapshot: VaultSnapshot,
    expected: String,
    text: String,
    confirm: Boolean,
): Done {
    val impact = impactOf(context, snapshot, text)
    if (impact.errors.isNotEmpty()) throw ApiException(HttpStatusCode.BadRequest, sentences(impact.errors))
    if (impact.looser > 0 && !confirm) throw ApiException(HttpStatusCode.Conflict, looser(impact.looser))
    impact.releases.firstOrNull { it.looser }?.let {
        if (!confirm) {
            throw ApiException(
                HttpStatusCode.Conflict,
                "Tier ${it.tier} gives ${it.client} clients more than before (${it.before} -> ${it.after}). " +
                    "This needs your confirmation.",
            )
        }
    }
    if (impact.revealOn.isNotEmpty() && !confirm) {
        throw ApiException(
            HttpStatusCode.Conflict,
            "Clients may ask to see values in clear at ${impact.revealOn.joinToString()}. " +
                "This needs your confirmation.",
        )
    }
    var unchanged = false
    context.vault.changeSystemFile("policies.yaml") { current, s ->
        if (current == null || !Tokens.sameHash(Tokens.sha256(current), expected)) {
            throw ApiException(HttpStatusCode.Conflict, CHANGED_MEANWHILE)
        }
        unchanged = current == text
        val path = s.systemFiles.first { it.endsWith("/policies.yaml") }
        text to
            if (unchanged) {
                emptyList()
            } else {
                listOf(JournalEvent(type = JournalEvent.POLICY_CHANGED, by = "user", path = path, change = "edited"))
            }
    }
    return Done(message = if (unchanged) "Nothing changed." else "Saved policies.yaml.")
}

/** The folder note's frontmatter with the settings of [r]: every other key kept, `chiro: 0` for a new one. */
private fun noteData(
    note: FolderNote?,
    r: FolderSettingsRequest,
    policies: Policies,
): LinkedHashMap<String, Any?> {
    val data = LinkedHashMap<String, Any?>()
    if (note == null) data["chiro"] = 0
    note?.raw?.let { data.putAll(it) }
    val tier = r.tier.trim()
    if (tier.isEmpty()) {
        data.remove("tier")
    } else {
        if (!policies.isKnown(tier)) throw OwnerContext.noTier(policies, tier)
        data["tier"] = tier
    }
    if (r.ocrOff) data["ocr"] = "off" else data.remove("ocr")
    if (r.searchMetadata) data["search"] = "metadata" else data.remove("search")
    if (r.injectionPatterns) data["injection"] = "patterns" else data.remove("injection")
    val days = r.trashRetentionDays
    if (days == null) {
        data.remove("trash_retention_days")
    } else {
        if (days !in 1..36500) {
            throw ApiException(HttpStatusCode.BadRequest, "The trash keeps documents for 1 to 36500 days.")
        }
        data["trash_retention_days"] = days
    }
    when (val hold = r.hold.trim()) {
        "" -> data.remove("hold")
        "true" -> data["hold"] = true
        else -> {
            runCatching { LocalDate.parse(hold) }.getOrNull()
                ?: throw ApiException(
                    HttpStatusCode.BadRequest,
                    "Hold the folder for good, or until a date YYYY-MM-DD.",
                )
            data["hold"] = hold
        }
    }
    return data
}

/** What the new folder note [data] does to the tiers of the documents below [folder]. */
private fun folderImpact(
    context: OwnerContext,
    snapshot: VaultSnapshot,
    folder: String,
    data: Map<String, Any?>,
): TierImpact {
    val policies = context.policies(snapshot)
    val errors = SchemaCheck().check(SchemaCheck.Schema.FOLDER_NOTE, data)
    if (errors.isNotEmpty()) return TierImpact(emptyMap(), 0, 0, errors)
    val notes = snapshot.folderNotes + (folder to FolderNote(folder, data))
    return compare(
        snapshot,
        TierResolver(policies, snapshot.folderNotes),
        TierResolver(policies, notes),
        policies,
    ) { it.location.folder == folder || it.location.folder.startsWith("$folder/") }
}

/** "tier redacted -> sealed, ocr off": what the journal says changed in a folder note. */
private fun describeChange(
    before: Map<String, Any?>,
    after: Map<String, Any?>,
): String =
    listOf("tier", "ocr", "search", "injection", "trash_retention_days", "hold")
        .mapNotNull { key ->
            val a = before[key]?.toString()
            val b = after[key]?.toString()
            when {
                a == b -> null
                b == null -> "$key $a removed"
                a == null -> "$key $b"
                else -> "$key $a -> $b"
            }
        }.joinToString(", ")

/**
 * Edits single settings of a YAML file line by line, so its comments and layout stay as you wrote
 * them: a top-level `key: value`, or a key in a block-style map under a top-level key.
 */
internal object YamlLines {
    fun setTop(
        text: String,
        key: String,
        value: String,
    ): String {
        val lines = text.lines().toMutableList()
        val i = lines.indexOfFirst { Regex("^${Regex.escape(key)}:(\\s|$)").containsMatchIn(it) }
        if (i < 0) return text.trimEnd('\n') + "\n$key: $value\n"
        lines[i] = replaceValue(lines[i], value)
        return lines.joinToString("\n")
    }

    fun setNested(
        text: String,
        parent: String,
        key: String,
        value: String,
    ): String {
        val lines = text.lines().toMutableList()
        val p = lines.indexOfFirst { Regex("^${Regex.escape(parent)}:\\s*(#.*)?$").matches(it) }
        if (p < 0) {
            if (lines.any { it.startsWith("$parent:") }) {
                throw ApiException(
                    HttpStatusCode.Conflict,
                    "$parent is written in a way chiro does not edit. Edit the file as text instead.",
                )
            }
            return text.trimEnd('\n') + "\n$parent:\n  $key: $value\n"
        }
        var end = p + 1
        while (end < lines.size &&
            (lines[end].isBlank() || lines[end].startsWith(" ") || lines[end].startsWith("\t"))
        ) {
            end++
        }
        for (i in p + 1 until end) {
            if (Regex("^\\s+${Regex.escape(key)}:(\\s|$)").containsMatchIn(lines[i])) {
                lines[i] = replaceValue(lines[i], value)
                return lines.joinToString("\n")
            }
        }
        val indent =
            (p + 1 until end).map { lines[it] }.firstOrNull { it.isNotBlank() }?.takeWhile { it == ' ' } ?: "  "
        lines.add(p + 1, "$indent$key: $value")
        return lines.joinToString("\n")
    }

    /** `  key: old   # why` → `  key: new   # why`. */
    private fun replaceValue(
        line: String,
        value: String,
    ): String {
        val colon = line.indexOf(':')
        val rest = line.substring(colon + 1)
        val comment = Regex("\\s+#.*$").find(rest)?.value.orEmpty()
        return line.substring(0, colon + 1) + " " + value + comment
    }
}
