package chiro.core.gateway

import chiro.core.clients.ApiClient
import chiro.core.policy.Policies
import chiro.core.policy.Release
import chiro.core.policy.TierResolver
import chiro.core.vault.Document
import chiro.core.vault.FolderNote
import chiro.core.vault.Location

/** What the gate lets one client have of one document. */
sealed interface Access {
    /** Invisible: absent from every answer, and asked for by id it looks like an id that does not exist. */
    data class Hidden(
        /** The effective tier, for the audit log only; null outside the filed vault. */
        val tier: String?,
    ) : Access

    /** Listed in full, and its text released; [redacted] for a cloud client at a Redacted tier. */
    data class Full(
        val tier: String,
        /** Title, names and text go out with personal data replaced by placeholders. */
        val redacted: Boolean = false,
    ) : Access

    /**
     * Listed with id, type, date and folder, and what `ask_search_metadata` adds;
     * its text waits for an approval.
     */
    data class NeedsApproval(
        val tier: String,
        /** Why, e.g. `tier ask` or `flag hidden_text`. */
        val reasons: List<String>,
        /** Once approved, its text goes out redacted (`approve_redacted`, or `redacted` with a flag). */
        val redacted: Boolean = false,
    ) : Access

    val visible: Boolean get() = this !is Hidden
}

/**
 * Decides in deterministic code, for one [client], what it gets of each document: the effective
 * tier against the client's limit as chiro can serve it today
 * ([ApiClient.limit]), and the release that tier gives the client's trust. Nothing a client
 * sends can change a decision.
 */
class Gate(
    private val policies: Policies,
    folderNotes: Map<String, FolderNote>,
    val client: ApiClient,
    /** Whether chiro can redact (a PII detector is configured); without it nothing redacted is released. */
    private val redacts: Boolean = false,
) {
    private val resolver = TierResolver(policies, folderNotes)

    /** The most restrictive tier this client sees. */
    val limit: String = client.limit(policies, redacts)

    fun access(document: Document): Access {
        if (document.location.zone != Location.Zone.VAULT || document.meta.id == null) return Access.Hidden(null)
        val tier = resolver.resolve(document).effective
        if (!within(tier)) return Access.Hidden(tier)
        return when (val release = client.trust.release(policies, tier)) {
            Release.DENY -> Access.Hidden(tier)
            Release.FULL, Release.APPROVE, Release.REDACTED, Release.APPROVE_REDACTED -> {
                val redacted = release == Release.REDACTED || release == Release.APPROVE_REDACTED
                // Within the limit without a detector only if a policy changed since the cap was worked out.
                if (redacted && !redacts) return Access.Hidden(tier)
                val reasons = approvalReasons(document, release, tier)
                if (reasons.isEmpty()) Access.Full(tier, redacted) else Access.NeedsApproval(tier, reasons, redacted)
            }
        }
    }

    /**
     * Whether a folder's own name goes out redacted: its folder tier releases redacted text to
     * this client. A folder named "51.01 Kastanienallee 23" says where you live.
     */
    fun redactsName(folder: String): Boolean {
        if (!redacts) return false
        val release = client.trust.release(policies, resolver.folderTier(folder))
        return release == Release.REDACTED || release == Release.APPROVE_REDACTED
    }

    /** Whether the client sees a vault folder at all: its folder tier within the limit. */
    fun sees(folder: String): Boolean =
        Location.of(folder).zone == Location.Zone.VAULT && within(resolver.folderTier(folder))

    private fun within(tier: String): Boolean =
        tier != policies.serverOnly && policies.isKnown(tier) && policies.rank(tier) <= policies.rank(limit)

    companion object {
        /**
         * Flags set by chiro's scanners that make a document wait for approval,
         * whatever its tier: what they mark is aimed at a machine, not at you.
         */
        val APPROVAL_FLAGS = setOf("injection_suspect", "hidden_text", "javascript")

        /**
         * Why releasing [document] at [tier] needs your approval; empty when it does not. The one
         * place that decides it: a non-empty answer makes the request wait for you.
         */
        fun approvalReasons(
            document: Document,
            release: Release,
            tier: String,
        ): List<String> =
            buildList {
                if (release == Release.APPROVE || release == Release.APPROVE_REDACTED) add("tier $tier")
                document.meta.flags
                    .filter { it in APPROVAL_FLAGS }
                    .forEach { add("flag $it") }
            }
    }
}
