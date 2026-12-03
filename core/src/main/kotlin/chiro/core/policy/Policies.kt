package chiro.core.policy

import org.snakeyaml.engine.v2.api.Load
import org.snakeyaml.engine.v2.api.LoadSettings
import java.nio.file.Path
import kotlin.io.path.readText

/** What a tier releases to a client of one trust level. */
enum class Release { FULL, REDACTED, APPROVE, APPROVE_REDACTED, DENY }

data class Tier(
    val id: String,
    val name: String,
    val local: Release,
    val cloud: Release,
    /**
     * `reveal: approve`: a client given this tier's text redacted may ask you to show it single
     * values behind its placeholders, each request once after your approval. `none`,
     * the default, never.
     */
    val reveal: Boolean = false,
)

data class Rule(
    val name: String,
    val tags: List<String> = emptyList(),
    val types: List<String> = emptyList(),
    val correspondents: List<String> = emptyList(),
    val paths: List<String> = emptyList(),
    val tier: String? = null,
    val holdYears: Int? = null,
) {
    /**
     * Whether a document with these [tags], [type] and [correspondent] at [path] meets the rule:
     * every condition it sets, each by any of its values. A null [path] meets any path condition,
     * for a document whose place is not settled yet. A rule without conditions matches nothing.
     */
    fun matches(
        tags: List<String>,
        type: String?,
        correspondent: String?,
        path: String?,
    ): Boolean {
        if (this.tags.isEmpty() && types.isEmpty() && correspondents.isEmpty() && paths.isEmpty()) return false
        if (this.tags.isNotEmpty() && tags.none { tag -> this.tags.any { Glob(it).matches(tag) } }) return false
        if (types.isNotEmpty() && type !in types) return false
        if (correspondents.isNotEmpty() && correspondent !in correspondents) return false
        if (path != null && paths.isNotEmpty() && paths.none { Glob(it).matches(path) }) return false
        return true
    }
}

/**
 * What a client is shown of a document that waits for approval (`ask_search_metadata`):
 * id, type, date and folder always; [TITLE] adds its title; [FULL] what a document it
 * may read shows (title, correspondent, tags, folder, file name). Redacted for a client whose trust
 * gets the text redacted.
 */
enum class ListedMetadata {
    MINIMAL,
    TITLE,
    FULL,
    ;

    val wire: String get() = name.lowercase()

    companion object {
        fun of(value: String): ListedMetadata? = entries.firstOrNull { it.wire == value.trim().lowercase() }
    }
}

/** `00-09 System/01 Chiro/policies.yaml`. */
data class Policies(
    /** Most open first. */
    val tiers: List<Tier>,
    val defaultTier: String,
    val rules: List<Rule> = emptyList(),
    val trashRetentionDays: Int = 30,
    /**
     * `ask_search: text` (the default): search finds documents that wait for approval by their
     * text too, and lists them without title or text. `none` keeps them out of search, so no
     * match can tell what is in them.
     */
    val askSearchText: Boolean = true,
    /**
     * `ask_search_metadata`: how much of a document that waits for approval a client is shown in
     * search, browse, recent and get_metadata. The default is a
     * title, redacted where the client's trust gets text redacted.
     */
    val askSearchMetadata: ListedMetadata = ListedMetadata.TITLE,
    /** `bulk_brake`: per client per hour, beyond these every document's text waits for approval. */
    val bulkBrake: BulkBrake = BulkBrake(),
    /**
     * `search_model: keep`: the search embedding model stays loaded in Ollama, so the first search
     * after a pause is not slow; `idle` (the default) lets Ollama unload it.
     */
    val searchModelKeep: Boolean = false,
) {
    /**
     * The tier `injection_suspect` raises a document to at least: the first,
     * from the most open, whose release to either trust needs your approval (`ask` by default),
     * whatever the vault calls it; without one, the most restrictive tier a client can be given.
     */
    val suspectTier: String
        get() =
            tiers.firstOrNull { it.local in APPROVING || it.cloud in APPROVING }?.id
                ?: tiers.dropLast(1).lastOrNull()?.id
                ?: tiers.last().id

    /** More documents or kilobytes than this per client per hour need approval, even for Open. */
    data class BulkBrake(
        val documents: Int = 50,
        val kilobytes: Int = 2048,
        /** How many requests to reveal values a client may make per hour; beyond, none is asked. */
        val reveals: Int = 10,
    )

    /** Whether a client given [tier]'s text redacted may ask to see values in clear (`reveal: approve`). */
    fun reveals(tier: String): Boolean = tiers.firstOrNull { it.id == tier }?.reveal == true

    init {
        require(tiers.size >= 2) { "policies.yaml defines fewer than two tiers" }
        require(tiers.map { it.id }.toSet().size == tiers.size) { "tier ids in policies.yaml are not unique" }
        require(defaultTier in ids) { "default_tier \"$defaultTier\" is not a defined tier" }
        rules.forEach { rule ->
            require(
                rule.tier == null || rule.tier in ids,
            ) { "rule \"${rule.name}\" names unknown tier \"${rule.tier}\"" }
        }
        val last = tiers.last()
        require(last.local == Release.DENY && last.cloud == Release.DENY) {
            "the most restrictive tier \"${last.id}\" must deny local and cloud clients in v1"
        }
    }

    private val ids get() = tiers.map { it.id }

    /** 0 for the most open tier; higher is more restrictive; -1 for an unknown id. */
    fun rank(tier: String): Int = tiers.indexOfFirst { it.id == tier }

    fun isKnown(tier: String) = rank(tier) >= 0

    /** The more restrictive of two known tiers. */
    fun stricter(
        a: String,
        b: String,
    ): String = if (rank(a) >= rank(b)) a else b

    /**
     * Whether the rules give a document with these [tags], [type] and [correspondent] at least as
     * strict a tier and as long a hold as with [thanType] and [thanCorrespondent] instead, in any
     * folder it may be filed in. A rule both meet apart from its path applies to both in the same
     * folders. A rule only the other meets may apply wherever its path allows, so it must be matched
     * by rules this one meets without a path condition, as those apply in every folder.
     */
    fun givesAtLeast(
        tags: List<String>,
        type: String?,
        correspondent: String?,
        thanType: String?,
        thanCorrespondent: String?,
    ): Boolean {
        val met = rules.filter { it.matches(tags, type, correspondent, path = null) }
        val everywhere = met.filter { it.paths.isEmpty() }
        val tier = everywhere.mapNotNull { it.tier }.maxOfOrNull { rank(it) } ?: -1
        val hold = everywhere.mapNotNull { it.holdYears }.maxOrNull() ?: -1
        return rules
            .filter { it.matches(tags, thanType, thanCorrespondent, path = null) && it !in met }
            .all { (it.tier == null || rank(it.tier) <= tier) && (it.holdYears == null || it.holdYears <= hold) }
    }

    /** The server-only tier: never released, never mirrored. */
    val serverOnly: String get() = tiers.last().id

    /** Whether [tier] releases nothing to cloud clients, such as Sealed; true for an unknown id. */
    fun deniesCloud(tier: String): Boolean =
        tiers.firstOrNull { it.id == tier }?.cloud?.let { it == Release.DENY } ?: true

    companion object {
        private val APPROVING = setOf(Release.APPROVE, Release.APPROVE_REDACTED)

        @Suppress("UNCHECKED_CAST")
        fun parse(yaml: String): Policies {
            val root =
                Load(LoadSettings.builder().build()).loadFromString(yaml) as? Map<String, Any?>
                    ?: throw IllegalArgumentException("policies.yaml is not a YAML map")
            val tiers =
                (root["tiers"] as? List<Map<String, Any?>> ?: emptyList()).map {
                    Tier(
                        it["id"] as String,
                        it["name"]?.toString() ?: it["id"] as String,
                        release(it["local"]),
                        release(it["cloud"]),
                        when (val value = it["reveal"]?.toString()) {
                            null, "none" -> false
                            "approve" -> true
                            else ->
                                throw IllegalArgumentException(
                                    "reveal of tier \"${it["id"]}\" is \"$value\"; it must be approve or none",
                                )
                        },
                    )
                }
            val rules =
                (root["rules"] as? List<Map<String, Any?>> ?: emptyList()).map {
                    val match = it["match"] as? Map<String, Any?> ?: emptyMap()
                    Rule(
                        name = it["name"].toString(),
                        tags = strings(match["tags"]),
                        types = strings(match["type"]),
                        correspondents = strings(match["correspondent"]),
                        paths = strings(match["path"]),
                        tier = it["tier"] as String?,
                        holdYears = (it["hold_years"] as? Number)?.toInt(),
                    )
                }
            val trash = root["trash"] as? Map<String, Any?>
            val brake = root["bulk_brake"] as? Map<String, Any?>
            return Policies(
                tiers = tiers,
                defaultTier =
                    root["default_tier"] as? String
                        ?: throw IllegalArgumentException("policies.yaml has no default_tier"),
                rules = rules,
                trashRetentionDays = (trash?.get("retention_days") as? Number)?.toInt() ?: 30,
                bulkBrake =
                    BulkBrake(
                        documents = (brake?.get("documents") as? Number)?.toInt()?.coerceAtLeast(1) ?: 50,
                        kilobytes = (brake?.get("kilobytes") as? Number)?.toInt()?.coerceAtLeast(1) ?: 2048,
                        reveals = (brake?.get("reveals") as? Number)?.toInt()?.coerceAtLeast(0) ?: 10,
                    ),
                askSearchMetadata =
                    root["ask_search_metadata"]?.toString().let { value ->
                        if (value == null) {
                            ListedMetadata.TITLE
                        } else {
                            ListedMetadata.of(value)
                                ?: throw IllegalArgumentException(
                                    "ask_search_metadata is \"$value\"; it must be minimal, title or full",
                                )
                        }
                    },
                askSearchText =
                    when (val value = root["ask_search"]?.toString()) {
                        null, "text" -> true
                        "none" -> false
                        else -> throw IllegalArgumentException("ask_search is \"$value\"; it must be text or none")
                    },
                searchModelKeep =
                    when (val value = root["search_model"]?.toString()) {
                        null, "idle" -> false
                        "keep" -> true
                        else -> throw IllegalArgumentException("search_model is \"$value\"; it must be keep or idle")
                    },
            )
        }

        fun load(file: Path): Policies = parse(file.readText())

        /** The vault's policies.yaml from `00-09 System/01 …`, whatever the folders are called; null without one. */
        fun of(snapshot: chiro.core.vault.VaultSnapshot): Policies? =
            snapshot.systemFiles.firstOrNull { it.endsWith("/policies.yaml") }?.let { load(snapshot.root.resolve(it)) }

        private fun release(value: Any?): Release =
            Release.entries.firstOrNull { it.name.equals(value?.toString(), ignoreCase = true) }
                ?: throw IllegalArgumentException("unknown release \"$value\"")

        private fun strings(value: Any?): List<String> =
            when (value) {
                null -> emptyList()
                is List<*> -> value.map { it.toString() }
                else -> listOf(value.toString())
            }
    }
}
