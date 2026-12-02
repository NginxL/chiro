package chiro.core.mirror

import chiro.core.plan.EditNote
import chiro.core.plan.Move
import chiro.core.plan.Op
import chiro.core.plan.Plan
import chiro.core.plan.PlanEngine
import chiro.core.plan.PlanRejected
import chiro.core.plan.Rename
import chiro.core.plan.SetMetadata
import chiro.core.plan.Trash
import chiro.core.plan.toJsonElement
import chiro.core.policy.Policies
import chiro.core.policy.TierResolver
import chiro.core.service.VaultService
import chiro.core.text.InjectionScanner
import chiro.core.vault.Document
import chiro.core.vault.Flags
import chiro.core.vault.Frontmatter
import chiro.core.vault.Location
import chiro.core.vault.VaultScanner
import chiro.core.vault.VaultSnapshot
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import java.nio.file.Files
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import kotlin.io.path.isDirectory
import kotlin.io.path.readText

/**
 * Write-back: what a device changed in a mirror comes back as a plan `by: mirror:<name>`
 * for you to review, never as a write. A notes file's title, date, correspondent, type, tags and
 * `## Notes`, a Markdown document's metadata and text; a tier only ever stricter. What a device may
 * not change (an id, flags, the rest of a notes file) is left as it is, and the plan says so. A
 * vault file that changed since the device's copy makes a conflict plan: the plan says which parts
 * both changed, and applying it is your choice. Text from a device is untrusted: it is scanned as
 * any incoming text, and a hit flags the document `injection_suspect` in the same plan, so no
 * client reads it unflagged. While a plan waits, the device's file stays as the device left it; once
 * applied it is chiro's again, and once rejected the device's version goes to `Changed/` and the
 * vault's comes back. Many changes at once wait for your word first: the device brake.
 */
class MirrorWriteBack(
    private val vault: VaultService,
    private val sync: MirrorSync,
    private val clock: Clock = Clock.systemUTC(),
    private val brakeFiles: Int = MirrorSync.BRAKE_FILES,
    private val brakePercent: Int = MirrorSync.BRAKE_PERCENT,
    /** How long a delete must hold before it is planned. */
    private val settle: Duration = SETTLE,
) {
    /** What one decision did: the run's instructions, the plans it made, and the changes you rejected. */
    data class Decision(
        val run: WriteBackRun,
        val proposed: List<Plan> = emptyList(),
        /** The kinds of the changes you rejected (`edit`, `move`, `delete`, `conflict`), one each. */
        val declined: List<String> = emptyList(),
    )

    /** What chiro makes of one edit. */
    sealed interface Outcome {
        /** A plan: these operations, and what you should look at first. */
        data class Propose(
            val ops: List<Op>,
            val risks: List<String>,
        ) : Outcome

        /** Nothing a device may change differs (a reformatted file): the vault's version comes back as it is. */
        data object Unchanged : Outcome

        /** No plan, for [reason]: the device's version goes to `Changed/`, the vault's comes back. */
        data class Refuse(
            val reason: String,
        ) : Outcome
    }

    private enum class Standing { PENDING, STALE, APPLIED, EXPIRED, REJECTED }

    /** What the run does with a change's files once it is decided. */
    private data class Effects(
        /** These files become chiro's (path to the device's bytes); the vault's version follows. */
        val adopt: Map<String, String> = emptyMap(),
        /** These go back where chiro put them (from, to). */
        val moveBack: Map<String, String> = emptyMap(),
        /** These files chiro did not put there go: a conflict copy whose plan applied. */
        val remove: Set<String> = emptySet(),
        /** These go to `Changed/`: a conflict copy rejected, or one chiro makes no plan of. */
        val aside: Set<String> = emptySet(),
    )

    /** One change a device made, as this run sees it, before chiro decides about it. */
    private data class Seen(
        /** Where chiro had put the file it changed, moved or deleted: the change's key. */
        val path: String,
        /** The change, without a plan yet. */
        val change: DeviceChange,
        /** What chiro makes of it, asked only for a change that needs a (new) plan. */
        val outcome: () -> Outcome,
        /** What the run does once its plan applied, or when it changes nothing. */
        val onApplied: Effects = Effects(),
        /** What the run does once it is rejected or not taken. */
        val onDeclined: Effects = Effects(),
        /** False while a delete settles: held, but no plan yet. */
        val ready: Boolean = true,
    )

    /**
     * Decides, for the mirror [m] that writes back, what becomes of each change a device made:
     * held for its plan, made chiro's (its plan applied, or nothing in it to take), or put back.
     * [wanted] is what the mirror should hold; [allow] is your word to make plans past the device
     * brake, [putBack] your word to put the vault's version back of what the brake held.
     */
    fun decide(
        m: Mirror,
        snapshot: VaultSnapshot,
        policies: Policies,
        wanted: List<Wanted>,
        allow: Boolean = false,
        putBack: Boolean = false,
    ): Decision {
        val state = sync.state(m.name)
        // A folder that is gone is not an answer: what waits keeps waiting (the mirror's pause holds the rest).
        if (!Files.isDirectory(sync.folder(m.name))) {
            return Decision(WriteBackRun(held = state.changes, devicePause = state.devicePause))
        }
        val now = clock.instant()
        val scan = sync.scan(m.name)
        val docs = snapshot.documents.mapNotNull { d -> d.meta.id?.let { it to d } }.toMap()
        val visible = wanted.mapNotNull { it.doc }.toSet()
        val applied by lazy { vault.appliedPlans().map { it.plan }.toSet() }
        val held = mutableMapOf<String, DeviceChange>()
        val adopt = mutableMapOf<String, String>()
        val moveBack = mutableMapOf<String, String>()
        val remove = mutableSetOf<String>()
        val aside = mutableSetOf<String>()
        val refused = mutableListOf<Refusal>()
        val declined = mutableListOf<String>()

        fun take(effects: Effects) {
            adopt += effects.adopt
            moveBack += effects.moveBack
            remove += effects.remove
            aside += effects.aside
        }

        fun refuse(
            seen: Seen,
            reason: String,
        ) {
            refused += Refusal(seen.path, reason, now.toString())
            take(seen.onDeclined)
        }

        fun run(pause: MirrorPause?) = WriteBackRun(held, adopt, pause, refused, moveBack, remove, aside)

        val seen =
            edits(scan, snapshot, policies, now) +
                filed(m, scan, snapshot, policies, docs, state, now, moveBack, refused, adopt) +
                conflicts(m, scan, snapshot, policies, docs, state, now)
        val byPath = seen.associateBy { it.path }
        // A change the device undid, or turned into another: its plan has nothing left to carry.
        for ((path, change) in state.changes) if (byPath[path]?.change?.let { same(it, change) } != true) drop(change)

        val fresh = mutableListOf<Seen>()
        for (s in seen) {
            val prior = state.changes[s.path]?.takeIf { same(it, s.change) }
            when {
                // Only what it can see: a document that left the mirror (a stricter tier, another area) takes nothing.
                s.change.doc == null || s.change.doc !in visible -> {
                    prior?.let { drop(it) }
                    refuse(s, "its document is no longer in this mirror")
                }
                prior == null || prior.plan == null ->
                    when {
                        putBack && prior != null -> {
                            declined += s.change.kind
                            take(s.onDeclined)
                        }
                        !s.ready -> held[s.path] = prior ?: s.change
                        else -> fresh += s.copy(change = s.change.copy(since = prior?.since ?: s.change.since))
                    }
                else ->
                    when (standing(prior, now) { applied }) {
                        Standing.PENDING -> held[s.path] = prior
                        Standing.APPLIED -> take(s.onApplied)
                        // Not decided within a day, or the vault changed under it: planned again, as things are now.
                        Standing.EXPIRED -> fresh += s.copy(change = s.change.copy(since = prior.since))
                        Standing.STALE -> {
                            vault.reject(prior.plan!!)
                            fresh += s.copy(change = s.change.copy(since = prior.since))
                        }
                        Standing.REJECTED -> {
                            declined += s.change.kind
                            take(s.onDeclined)
                        }
                    }
            }
        }

        // What each new change would be, before any plan: the brake counts plans, not reformatted files.
        val outcomes = fresh.associateWith { it.outcome() }
        for ((s, outcome) in outcomes) {
            when (outcome) {
                is Outcome.Unchanged -> take(s.onApplied)
                is Outcome.Refuse -> refuse(s, outcome.reason)
                is Outcome.Propose -> Unit
            }
        }
        val proposals = outcomes.filterValues { it is Outcome.Propose }.mapValues { it.value as Outcome.Propose }
        val braked = !allow && proposals.size > brakeFiles && proposals.size * 100 > scan.files * brakePercent
        if (braked) {
            for (s in proposals.keys) held[s.path] = s.change
            val pause =
                MirrorPause(
                    "device",
                    state.devicePause?.since ?: now.toString(),
                    proposals.size,
                    proposals.keys
                        .map { it.path }
                        .sorted()
                        .take(20),
                )
            return Decision(run(pause), declined = declined)
        }

        val proposed = mutableListOf<Plan>()
        for ((s, proposal) in proposals) {
            try {
                val result = vault.proposal(proposal.ops, "mirror:${m.name}", proposal.risks)
                held[s.path] = s.change.copy(plan = result.plan.id, planned = result.plan.created)
                if (!result.reused) proposed += result.plan
            } catch (e: PlanRejected) {
                refuse(s, e.reasons.joinToString("; ") { it.replace(PlanEngine.OPERATION, "") })
            }
        }
        return Decision(run(null), proposed, declined)
    }

    /** Whether [a] and [b] are the same change: the same kind, bytes and paths; plans and times aside. */
    private fun same(
        a: DeviceChange,
        b: DeviceChange,
    ) = a.kind == b.kind && a.sha256 == b.sha256 && a.moved == b.moved && a.doc == b.doc

    /** The device's edits to Markdown. */
    private fun edits(
        scan: DeviceScan,
        snapshot: VaultSnapshot,
        policies: Policies,
        now: Instant,
    ): List<Seen> {
        val docs = snapshot.documents.mapNotNull { d -> d.meta.id?.let { it to d } }.toMap()
        return scan.edits.map { edit ->
            Seen(
                edit.path,
                DeviceChange("edit", edit.doc, edit.sha256, edit.base, now.toString()),
                outcome = {
                    val doc = docs[edit.doc]
                    if (doc ==
                        null
                    ) {
                        Outcome.Refuse("chiro no longer knows its document")
                    } else {
                        outcome(edit.file, edit.base, doc, snapshot, policies)
                    }
                },
                onApplied = Effects(adopt = mapOf(edit.path to edit.sha256)),
            )
        }
    }

    /**
     * The device's moves and deletes of filed documents. A document's file gone, and a
     * file of its bytes arrived elsewhere, is a move (its notes file along, if the device took it).
     * A document's file gone with no such file is a delete, but only once it settled, while its
     * folder is still there and the mirror is not emptied. A notes file moved without its document
     * goes back at once (into [moveBack], with a [refused] note). One the device carried along
     * unchanged to where the vault now has it, its move applied, becomes chiro's ([adopt]).
     */
    private fun filed(
        m: Mirror,
        scan: DeviceScan,
        snapshot: VaultSnapshot,
        policies: Policies,
        docs: Map<String, Document>,
        state: MirrorState,
        now: Instant,
        moveBack: MutableMap<String, String>,
        refused: MutableList<Refusal>,
        adopt: MutableMap<String, String>,
    ): List<Seen> {
        // Emptied, every file chiro put there gone: never moves or deletes; the run fills it again.
        if (scan.gone.isEmpty() || scan.gone.size >= scan.files) return emptyList()
        val folder = sync.folder(m.name)
        val taken = mutableSetOf<String>()

        fun arrival(gone: String): String? {
            val sha = scan.gone[gone]?.sha256 ?: return null
            val name = gone.substringAfterLast('/')
            val candidates =
                scan.arrived
                    .filter { (path, hash) -> hash == sha && path !in taken }
                    .keys
                    .sorted()
            // The same name first (a move to another folder), then any (a rename).
            return (candidates.firstOrNull { it.substringAfterLast('/') == name } ?: candidates.firstOrNull())
                ?.also { taken += it }
        }
        val resolver = TierResolver(policies, snapshot.folderNotes)
        val result = mutableListOf<Seen>()
        for ((id, gone) in scan.gone.entries.groupBy({ it.value.doc }, { it.key })) {
            val doc = docs[id ?: continue] ?: continue
            val notes = doc.notesPath?.takeIf { it != doc.path && it in gone }
            if (doc.path !in gone) {
                val path = doc.notesPath ?: continue
                // The vault followed the device's move, its plan applied: the notes file the device carried
                // along unchanged is chiro's, and the vault's version follows, with `filed`.
                val carried = scan.arrived[path]
                if (doc.path in scan.arrived &&
                    carried != null &&
                    gone.any { scan.gone.getValue(it).sha256 == carried }
                ) {
                    adopt[path] = carried
                    continue
                }
                // A notes file moved without its document: back where it was; one deleted comes back anyway.
                val to = arrival(path) ?: continue
                moveBack[to] = path
                refused += Refusal(path, "a notes file moves with its document, not alone", now.toString())
                continue
            }
            val base = scan.gone.getValue(doc.path).sha256
            val to = arrival(doc.path)
            if (to != null) {
                val notesTo = notes?.let { arrival(it) }
                val moved = listOfNotNull(doc.path to to, notesTo?.let { notes to it }).toMap()
                result +=
                    Seen(
                        doc.path,
                        DeviceChange("move", id, base, base, now.toString(), moved = moved),
                        outcome = { moveOutcome(m, doc, to, snapshot, policies, resolver) },
                        onApplied =
                            Effects(
                                adopt = listOfNotNull(notesTo?.let { it to scan.arrived.getValue(it) }).toMap(),
                            ),
                        onDeclined = Effects(moveBack = moved.entries.associate { (from, at) -> at to from }),
                    )
                continue
            }
            // A folder that is gone is not a delete: a sync tool's selection, a share, a lost disk.
            if (!folder.resolve(doc.path).parent.isDirectory()) continue
            val prior = state.changes[doc.path]?.takeIf { it.kind == "delete" }
            val since = prior?.since ?: now.toString()
            val settled = !Instant.parse(since).plus(settle).isAfter(now)
            result +=
                Seen(
                    doc.path,
                    DeviceChange("delete", id, base, base, since, also = listOfNotNull(notes)),
                    outcome = { Outcome.Propose(listOf(Trash(id)), emptyList()) },
                    ready = settled,
                )
        }
        return result
    }

    /**
     * The sync tools' conflict copies of files chiro put there: one of a notes file or a
     * Markdown document is the other device's edit, as a conflict plan; one of a document's own file
     * is set aside in `Changed/`, since no plan replaces a document's bytes. Never a new document.
     */
    private fun conflicts(
        m: Mirror,
        scan: DeviceScan,
        snapshot: VaultSnapshot,
        policies: Policies,
        docs: Map<String, Document>,
        state: MirrorState,
        now: Instant,
    ): List<Seen> {
        val folder = sync.folder(m.name)
        return scan.conflicts.mapNotNull { (path, sha) ->
            val copy = ConflictNames.of(path.substringAfterLast('/')) ?: return@mapNotNull null
            val original =
                path
                    .substringBeforeLast(
                        '/',
                        "",
                    ).let { if (it.isEmpty()) copy.original else "$it/${copy.original}" }
            val kept = state.files[original] ?: return@mapNotNull null
            val doc = docs[kept.doc ?: return@mapNotNull null] ?: return@mapNotNull null
            val change = DeviceChange("conflict", doc.meta.id, sha, kept.sha256, now.toString(), of = original)
            val aside = Effects(aside = setOf(path))
            if (!MirrorSync.markdown(original)) {
                return@mapNotNull Seen(
                    path,
                    change,
                    outcome = {
                        Outcome.Refuse(
                            "a conflict copy from ${copy.tool}; no plan replaces a document's file, so it " +
                                "waits in Changed/",
                        )
                    },
                    onDeclined = aside,
                )
            }
            Seen(
                path,
                change,
                outcome = {
                    when (val o = outcome(folder.resolve(path), kept.sha256, doc, snapshot, policies)) {
                        is Outcome.Propose -> {
                            val risk =
                                "conflict copy: ${copy.tool} kept a second version of ${original.substringAfterLast(
                                    '/',
                                )} " +
                                    "(${path.substringAfterLast(
                                        '/',
                                    )}); applying takes its changes, rejecting keeps the vault's"
                            o.copy(risks = listOf(risk) + o.risks)
                        }
                        else -> o
                    }
                },
                onApplied = Effects(remove = setOf(path)),
                onDeclined = aside,
            )
        }
    }

    /**
     * What a device's move of [doc] to [to] would be: `move` and/or `rename`, into an ID
     * folder the vault has, in the mirror's areas, at a tier the mirror takes; the plan engine
     * refuses a looser tier and a name the vault does not take.
     */
    private fun moveOutcome(
        m: Mirror,
        doc: Document,
        to: String,
        snapshot: VaultSnapshot,
        policies: Policies,
        resolver: TierResolver,
    ): Outcome {
        val id = doc.meta.id ?: return Outcome.Refuse("its document has no id")
        val folder = to.substringBeforeLast('/', "")
        val name = to.substringAfterLast('/')
        if (!m.takesArea(to)) return Outcome.Refuse("it went to an area this mirror does not take")
        if (!snapshot.root.resolve(folder).isDirectory()) return Outcome.Refuse("the vault has no folder \"$folder\"")
        val tier = resolver.resolve(doc.copy(location = Location.of(folder))).effective
        if (!m.takesTier(policies, tier)) return Outcome.Refuse("it would be $tier there, beyond this mirror's limit")
        val ops =
            buildList {
                if (folder != doc.location.folder) add(Move(id, folder))
                if (name != doc.fileName) add(Rename(id, name))
            }
        return if (ops.isEmpty()) Outcome.Unchanged else Outcome.Propose(ops, emptyList())
    }

    /** Takes back the plans of [name]'s waiting changes: write-back was turned off, or the mirror retired. */
    fun dropAll(name: String) {
        sync
            .state(name)
            .changes.values
            .forEach { drop(it) }
    }

    /** Where [change]'s plan stands. */
    private fun standing(
        change: DeviceChange,
        now: Instant,
        applied: () -> Set<String>,
    ): Standing {
        val id = change.plan ?: return Standing.EXPIRED
        val plan = vault.plan(id)
        if (plan != null) return if (vault.stale(plan)) Standing.STALE else Standing.PENDING
        if (id in applied()) return Standing.APPLIED
        val planned = change.planned?.let { runCatching { Instant.parse(it) }.getOrNull() } ?: return Standing.REJECTED
        return if (!planned.plus(PlanEngine.MAX_AGE).isAfter(now)) Standing.EXPIRED else Standing.REJECTED
    }

    /** Takes [change]'s plan back while it waits; one already applied or gone stays as it is. */
    private fun drop(change: DeviceChange) {
        val id = change.plan ?: return
        if (vault.plan(id) != null) runCatching { vault.reject(id) }
    }

    /** What [edit] of [doc] would be, read from the device's file, the base chiro kept and the vault's file now. */
    private fun outcome(
        file: java.nio.file.Path,
        baseSha: String,
        doc: Document,
        snapshot: VaultSnapshot,
        policies: Policies,
    ): Outcome {
        if (doc.location.zone != Location.Zone.VAULT) return Outcome.Refuse("its document is no longer filed")
        val notes = doc.notesPath ?: return Outcome.Refuse("its document has no notes file")
        val vaultFile = snapshot.root.resolve(notes)
        val device =
            runCatching { if (Files.size(file) > MAX_FILE) null else file.readText() }.getOrNull()
                ?: return Outcome.Refuse("it is larger than ${MAX_FILE shr 10} KB, or cannot be read")
        val vaultText =
            runCatching { vaultFile.readText() }.getOrNull()
                ?: return Outcome.Refuse("the vault's version cannot be read")
        val vaultSha = VaultScanner.sha256(vaultFile)
        val base = if (vaultSha == baseSha) vaultText else sync.base(baseSha)
        val resolver = TierResolver(policies, snapshot.folderNotes)
        return analyse(doc, device, base, vaultText, stale = vaultSha != baseSha, policies, resolver)
    }

    companion object {
        /** The frontmatter keys a device may change; `tier` only ever to a stricter one. */
        val DEVICE_KEYS = listOf("title", "date", "correspondent", "type", "tags", "tier")

        /** Keys a notes file must keep: a device's removal of one is not taken. */
        private val REQUIRED = setOf("title", "date")

        /** How long a delete must hold before it is planned: a rename's second half may come later. */
        val SETTLE: Duration = Duration.ofSeconds(30)

        /** A device's file larger than this is not read. */
        const val MAX_FILE = 1L shl 20

        /** As much text as a client may write in one operation. */
        const val MAX_TEXT = 100_000

        private val TAG = Regex("^[^\\sA-Z/]+(/[^\\sA-Z/]+)*$")

        /**
         * What a device's version [device] of [doc] asks for, against [base] (what chiro put into the
         * mirror; null when chiro did not keep it) and [vaultText] (the vault's file now). [stale]: the
         * vault's file changed since the device's copy, so a part both changed is a conflict; without
         * a base, every part the device's version has otherwise is one.
         */
        fun analyse(
            doc: Document,
            device: String,
            base: String?,
            vaultText: String,
            stale: Boolean,
            policies: Policies,
            resolver: TierResolver,
        ): Outcome {
            val id = doc.meta.id ?: return Outcome.Refuse("its document has no id")
            val mine =
                runCatching { Frontmatter.parse(device) }.getOrNull()
                    ?: return Outcome.Refuse("its frontmatter is gone or not YAML")
            val theirs =
                runCatching { Frontmatter.parse(vaultText) }.getOrNull()
                    ?: return Outcome.Refuse("the vault's version cannot be read")
            val was = base?.let { runCatching { Frontmatter.parse(it) }.getOrNull() } ?: theirs
            val known = base != null
            if (norm(mine.data["id"]) != id) return Outcome.Refuse("its id is not its document's any more")

            fun vaultMoved(
                old: Any?,
                now: Any?,
            ) = if (known) norm(old) != norm(now) else stale

            val set = linkedMapOf<String, JsonElement>()
            val unset = mutableListOf<String>()
            val conflicts = mutableListOf<String>()
            val ignored = mutableListOf<String>()
            for (key in (was.data.keys + mine.data.keys).distinct()) {
                val value = mine.data[key]
                if (norm(value) == norm(was.data[key]) || norm(value) == norm(theirs.data[key])) continue
                if (key !in DEVICE_KEYS) {
                    ignored += key
                    continue
                }
                val problem = problem(key, value, doc, policies, resolver)
                if (problem != null) {
                    ignored += "$key ($problem)"
                    continue
                }
                if (vaultMoved(was.data[key], theirs.data[key])) conflicts += key
                if (norm(value) == null) {
                    unset += key
                } else {
                    set[key] = if (key == "tags") tags(value)!!.toJsonElement() else norm(value).toJsonElement()
                    if (key == "date") set["date_source"] = JsonPrimitive("document")
                }
            }

            // The text: a Markdown document's whole body, a notes file's `## Notes` (the rest is chiro's).
            var body: String? = null
            if (doc.kind == Document.Kind.MARKDOWN) {
                val now = mine.body.trim()
                if (now != was.body.trim() && now != theirs.body.trim()) {
                    if (vaultMoved(was.body.trim(), theirs.body.trim())) conflicts += "the text"
                    body = mine.body
                }
            } else {
                val now = notesSection(mine.body)
                when {
                    now == null && notesSection(was.body) != null -> ignored += "the ## Notes heading"
                    now != null && now != notesSection(was.body) && now != notesSection(theirs.body) -> {
                        if (vaultMoved(notesSection(was.body), notesSection(theirs.body))) conflicts += "the notes"
                        body = now
                    }
                }
                if (rest(mine.body) != rest(was.body) && rest(mine.body) != rest(theirs.body)) {
                    ignored += "the text outside ## Notes"
                }
            }

            val written = listOfNotNull(body) + set.values.map { flat(it) }
            if (written.sumOf { it.length } >
                MAX_TEXT
            ) {
                return Outcome.Refuse("it writes more than $MAX_TEXT characters")
            }
            val risks = mutableListOf<String>()
            if (conflicts.isNotEmpty()) {
                risks +=
                    "conflict: ${conflicts.joinToString()} changed in the vault too since the device's copy; " +
                    "applying puts the device's version in their place"
            }
            // Untrusted text: it reaches no client unflagged.
            val found = InjectionScanner.scan(written.joinToString("\n"))
            if (found.isNotEmpty() && (set.isNotEmpty() || unset.isNotEmpty() || body != null)) {
                if (Flags.INJECTION_SUSPECT !in doc.meta.flags) {
                    set.putAll(Flags.metadata(Flags.union(doc.meta.flags, listOf(Flags.INJECTION_SUSPECT))))
                }
                risks +=
                    "the device's text reads like an attack on an AI client (${found.joinToString()}); applying " +
                    "also flags the document injection_suspect, so every client needs your approval to read it"
            }
            if (ignored.isNotEmpty()) {
                risks += "the device also changed ${ignored.joinToString()}; chiro leaves that as the vault has it"
            }
            val ops =
                buildList {
                    if (set.isNotEmpty() || unset.isNotEmpty()) add(SetMetadata(id, set, unset))
                    if (body != null) add(EditNote(id, body))
                }
            return when {
                ops.isNotEmpty() -> Outcome.Propose(ops, risks)
                ignored.isNotEmpty() ->
                    Outcome.Refuse(
                        "it changes only what a device may not: ${ignored.joinToString()}",
                    )
                else -> Outcome.Unchanged
            }
        }

        /** Why a device may not set [key] to [value]; null when it may. */
        private fun problem(
            key: String,
            value: Any?,
            doc: Document,
            policies: Policies,
            resolver: TierResolver,
        ): String? {
            val v = norm(value)
            if (v == null) {
                return when (key) {
                    in REQUIRED -> "a notes file keeps its $key"
                    "tier" -> "a device may make a tier stricter, never remove one"
                    else -> null
                }
            }
            return when (key) {
                "date" -> if (runCatching { LocalDate.parse(v as String) }.isFailure) "not a date YYYY-MM-DD" else null
                "tags" -> {
                    val list = tags(value)
                    if (list == null || list.any { !TAG.matches(it) }) "tags are words without spaces" else null
                }
                "tier" -> {
                    val tier = v as? String ?: return "not a tier"
                    val own = doc.meta.tier
                    val effective = resolver.resolve(doc).effective
                    when {
                        !policies.isKnown(tier) -> "no tier $tier"
                        policies.rank(tier) <= policies.rank(effective) ||
                            (
                                own != null &&
                                    policies.rank(
                                        tier,
                                    ) <= policies.rank(own)
                            ) -> "a device may only make a tier stricter"
                        else -> null
                    }
                }
                else -> if (v is String) null else "not a text"
            }
        }

        /** [value] for comparing: no value and an empty one alike, texts trimmed, lists item by item. */
        internal fun norm(value: Any?): Any? =
            when (value) {
                null -> null
                is List<*> -> value.map { norm(it) }.ifEmpty { null }
                is Map<*, *> -> value.mapValues { norm(it.value) }.ifEmpty { null }
                else -> value.toString().trim().ifEmpty { null }
            }

        /** Tags as chiro writes them: lower case, no empty ones; null when [value] is not a list of texts. */
        private fun tags(value: Any?): List<String>? =
            (value as? List<*>)
                ?.map { it?.toString()?.trim()?.lowercase() ?: return null }
                ?.filter { it.isNotEmpty() }
                ?.distinct()

        private fun flat(e: JsonElement): String =
            when (e) {
                is JsonPrimitive -> e.content
                is JsonArray -> e.joinToString("\n") { flat(it) }
                else -> e.toString()
            }

        /** A notes file's `## Notes` section, as the plan engine reads it; null without the heading. */
        internal fun notesSection(body: String): String? {
            val marker = "## Notes\n"
            val text = if (body.endsWith("## Notes")) "$body\n" else body
            val start = text.indexOf(marker).takeIf { it >= 0 } ?: return null
            return text.substring(start + marker.length).substringBefore("\n## ").trim()
        }

        /** A notes file's body without its `## Notes` section: chiro's part (the embed, OCR text). */
        private fun rest(body: String): String {
            val text = if (body.endsWith("## Notes")) "$body\n" else body
            val start = text.indexOf("## Notes\n").takeIf { it >= 0 } ?: text.length
            val after =
                text.indexOf("\n## ", start + 1).let {
                    if (it < 0 ||
                        start == text.length
                    ) {
                        ""
                    } else {
                        text.substring(it + 1)
                    }
                }
            // The embed follows the file's name: a device that renamed the file rewrote it; chiro writes its own.
            return (text.substring(0, start).trimEnd() + "\n" + after.trim())
                .lines()
                .filterNot { EMBED.matches(it.trim()) }
                .joinToString("\n")
                .trim()
        }

        private val EMBED = Regex("^!\\[\\[[^\\]]*]]$")
    }
}
