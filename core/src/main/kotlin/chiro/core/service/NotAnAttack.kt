package chiro.core.service

import chiro.core.journal.JournalEvent
import chiro.core.plan.Op
import chiro.core.plan.Plan
import chiro.core.plan.SetMetadata
import chiro.core.vault.Document
import chiro.core.vault.Flags
import chiro.core.vault.Location
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive

/**
 * Your decision that documents are no attack on a model:
 * the flags you can clear come out (`injection_suspect`, `hidden_text`), each keeps the SHA-256 of
 * the bytes you decided on (`injection_cleared`, `hidden_text_cleared`), and chiro's own pending
 * plans that would flag them `injection_suspect` are dropped. It is a plan of yours, applied at
 * once: journalled, and `chiro undo` takes it back. While the bytes stay the same, no check flags
 * the document so again; `javascript` stays as it is.
 */
object NotAnAttack {
    class Decided(
        val plan: Plan,
        val events: List<JournalEvent>,
        /** chiro's pending plans that would have flagged these documents, now dropped. */
        val dropped: List<String>,
    )

    /**
     * The flags a decision on [document] clears: those it carries that you can clear, or
     * `injection_suspect` alone when it carries none (chiro's plan to flag it waits).
     */
    fun clears(document: Document): List<String> =
        Flags.CLEARABLE.keys
            .filter { it in document.meta.flags }
            .ifEmpty { listOf(Flags.INJECTION_SUSPECT) }

    /** The operation that clears [document] of [flags], each of them one you can clear. */
    fun op(
        document: Document,
        flags: Collection<String> = clears(document),
    ): SetMetadata {
        val id = document.meta.id ?: throw IllegalArgumentException("${document.fileName} has no id")
        val sha = document.meta.sha256 ?: throw IllegalArgumentException("${document.fileName} has no sha256")
        require(
            flags.isNotEmpty() && flags.all { it in Flags.CLEARABLE },
        ) { "only ${Flags.CLEARABLE.keys} can be cleared" }
        val left = document.meta.flags - flags.toSet()
        val set = mutableMapOf<String, JsonElement>()
        Flags.CLEARABLE
            .filterKeys { it in flags }
            .values
            .forEach { set[it] = JsonPrimitive(sha) }
        val unset = mutableListOf<String>()
        when {
            left.isNotEmpty() && left != document.meta.flags -> set["flags"] = JsonArray(left.map { JsonPrimitive(it) })
            left.isEmpty() && "flags" in document.meta.raw -> unset += "flags"
        }
        return SetMetadata(id, set = set, unset = unset)
    }

    /**
     * Clears the documents [ids], filed or in the inbox, as your decision: each of the flags it
     * carries that you can clear ([clears]). Those in [planned] are named by chiro's plans to flag
     * them `injection_suspect`, and only that is cleared for them, together with what [ids] asks.
     */
    fun decide(
        service: VaultService,
        ids: List<String>,
        planned: List<String> = emptyList(),
    ): Decided {
        require(ids.isNotEmpty() || planned.isNotEmpty()) { "no document named" }
        // No sync of its own: the snapshot is the watcher's, and apply journals outside changes first;
        // a file that changed meanwhile makes the plan stale, and nothing happens. A sync costs seconds
        // on a large vault on a busy server, and holds the vault lock while it runs.
        val snapshot =
            service.snapshot ?: service.sync().let { service.snapshot }
                ?: throw IllegalStateException("the vault could not be read")
        val wanted = linkedMapOf<String, MutableSet<String>>()
        val docs = linkedMapOf<String, Document>()
        for ((id, plan) in ids.map { it to false } + planned.map { it to true }) {
            val d =
                docs[id] ?: snapshot.documents.firstOrNull { it.meta.id == id }
                    ?: throw IllegalArgumentException("no document $id")
            require(d.kind == Document.Kind.FILE && d.notesPath != null && d.location.zone in ZONES) {
                "${d.fileName} is not a filed or inbox document with a notes file"
            }
            docs[id] = d
            wanted.getOrPut(id) { linkedSetOf() } += if (plan) listOf(Flags.INJECTION_SUSPECT) else clears(d)
        }
        val plan = service.propose(docs.map { (id, d) -> op(d, wanted.getValue(id)) }, "user")
        val events = service.apply(plan.id)
        val cleared = wanted.filterValues { Flags.INJECTION_SUSPECT in it }.keys
        val dropped =
            service
                .pendingPlans()
                .filter { p -> p.by == "chiro" && p.ops.isNotEmpty() && p.ops.all { flagsOnly(it, cleared) } }
                .map { it.id }
        dropped.forEach { service.reject(it) }
        return Decided(plan, events, dropped)
    }

    /** Whether [op] only adds `injection_suspect` to one of [docs]: chiro's flag plan for it. */
    fun flagsOnly(
        op: Op,
        docs: Set<String>,
    ): Boolean {
        val set = (op as? SetMetadata)?.takeIf { it.doc in docs && it.unset.isEmpty() }?.set ?: return false
        val flags = (set["flags"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.content } ?: return false
        return set.keys == setOf("flags") && Flags.INJECTION_SUSPECT in flags
    }

    private val ZONES = setOf(Location.Zone.VAULT, Location.Zone.INBOX)
}
