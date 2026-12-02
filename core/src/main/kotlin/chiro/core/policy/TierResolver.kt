package chiro.core.policy

import chiro.core.vault.Document
import chiro.core.vault.FolderNote
import chiro.core.vault.Location
import chiro.core.vault.Problem
import java.time.LocalDate

/** How a document's effective tier came about. */
data class Resolution(
    val effective: String,
    val folderTier: String,
    val ruleTier: String?,
    val ownTier: String?,
    val matchedRules: List<String>,
    val held: Boolean,
    /** False for the inbox, the trash and the System area: invisible whatever the tier. */
    val releasable: Boolean,
)

/**
 * Computes effective tiers and holds in deterministic code, never by a model:
 * folder tier (most restrictive set on the way down, else `default_tier`), tightened by rules,
 * by the document's own `tier` and by an `injection_suspect` flag.
 */
class TierResolver(
    private val policies: Policies,
    private val folderNotes: Map<String, FolderNote>,
    private val today: LocalDate = LocalDate.now(),
) {
    /**
     * The tier a folder gets from its own folder note and those above it, else `default_tier`. A
     * note left under an earlier name of its folder ([FolderNote.lost]) only tightens
     * that: until chiro names it after the folder again, it cannot open anything up.
     */
    fun folderTier(folder: String): String {
        val notes = Location(folder).chain.mapNotNull { folderNotes[it] }

        fun tiers(lost: Boolean) =
            notes.filter { it.lost == lost }.mapNotNull { it.tier }.filter { policies.isKnown(it) }
        val set = tiers(lost = false).reduceOrNull(policies::stricter) ?: policies.defaultTier
        return tiers(lost = true).fold(set, policies::stricter)
    }

    fun resolve(document: Document): Resolution {
        val chain = document.location.chain
        val folderTier = folderTier(document.location.folder)

        val matched = policies.rules.filter { matches(it, document) }
        val ruleTier = matched.mapNotNull { it.tier }.reduceOrNull(policies::stricter)
        val ownTier = document.meta.tier?.takeIf { policies.isKnown(it) }

        var effective = listOfNotNull(folderTier, ruleTier, ownTier).reduce(policies::stricter)
        if ("injection_suspect" in document.meta.flags) {
            effective = policies.stricter(effective, policies.suspectTier)
        }

        val held =
            document.meta.hold?.activeOn(today) == true ||
                chain.any { folderNotes[it]?.hold?.activeOn(today) == true } ||
                matched.any { rule ->
                    val years = rule.holdYears ?: return@any false
                    val date = document.meta.date ?: return@any true
                    !today.isAfter(date.plusYears(years.toLong()))
                }

        return Resolution(
            effective = effective,
            folderTier = folderTier,
            ruleTier = ruleTier,
            ownTier = ownTier,
            matchedRules = matched.map { it.name },
            held = held,
            releasable = document.location.zone == Location.Zone.VAULT,
        )
    }

    /** Tier values that name no tier, or try to loosen what is set above them. */
    fun problems(documents: List<Document>): List<Problem> {
        val problems = mutableListOf<Problem>()
        for ((folder, note) in folderNotes.toSortedMap()) {
            val tier = note.tier ?: continue
            val path = note.path
            if (!policies.isKnown(tier)) {
                problems += Problem(Problem.Code.UNKNOWN_TIER, path, "unknown tier \"$tier\"")
                continue
            }
            val above =
                Location(
                    folder,
                ).chain.dropLast(1).mapNotNull { folderNotes[it]?.tier }.filter { policies.isKnown(it) }
            val strictest = above.reduceOrNull(policies::stricter)
            if (strictest != null && policies.rank(tier) < policies.rank(strictest)) {
                problems +=
                    Problem(
                        Problem.Code.TIER_LOOSENING,
                        path,
                        "tier \"$tier\" is looser than \"$strictest\" set above; it has no effect",
                    )
            }
            // The default chiro wrote into every new ID folder in earlier versions, under a more open category.
            if (strictest != null &&
                tier == policies.defaultTier &&
                Location.of(folder).id != null &&
                policies.rank(strictest) < policies.rank(tier)
            ) {
                val by = Location(folder).chain.dropLast(1).last { folderNotes[it]?.tier == strictest }
                problems +=
                    Problem(
                        Problem.Code.TIER_PINNED,
                        path,
                        "tier \"$tier\", the default, keeps this ID $tier though ${by.substringAfterLast('/')} " +
                            "sets \"$strictest\"; chiro wrote it into new ID folders in earlier versions: remove " +
                            "it to inherit \"$strictest\"",
                    )
            }
        }
        // In the trash a tier has no effect, and OCR leaves a copy of the scan's notes file there.
        for (document in documents.filter { it.location.zone != Location.Zone.TRASH }) {
            val tier = document.meta.tier ?: continue
            val path = document.notesPath ?: document.path
            if (!policies.isKnown(tier)) {
                problems += Problem(Problem.Code.UNKNOWN_TIER, path, "unknown tier \"$tier\"")
                continue
            }
            val resolution = resolve(document)
            val inherited = listOfNotNull(resolution.folderTier, resolution.ruleTier).reduce(policies::stricter)
            if (policies.rank(tier) < policies.rank(inherited)) {
                problems +=
                    Problem(
                        Problem.Code.TIER_LOOSENING,
                        path,
                        "tier \"$tier\" is looser than \"$inherited\"; it has no effect",
                    )
            }
        }
        return problems
    }

    private fun matches(
        rule: Rule,
        document: Document,
    ): Boolean {
        val meta = document.meta
        if (rule.tags.isEmpty() &&
            rule.types.isEmpty() &&
            rule.correspondents.isEmpty() &&
            rule.paths.isEmpty()
        ) {
            return false
        }
        if (rule.tags.isNotEmpty() && meta.tags.none { tag -> rule.tags.any { Glob(it).matches(tag) } }) return false
        if (rule.types.isNotEmpty() && meta.type !in rule.types) return false
        if (rule.correspondents.isNotEmpty() && meta.correspondent !in rule.correspondents) return false
        if (rule.paths.isNotEmpty() && rule.paths.none { Glob(it).matches(document.path) }) return false
        return true
    }
}
