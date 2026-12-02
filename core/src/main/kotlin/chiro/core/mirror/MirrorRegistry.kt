package chiro.core.mirror

import chiro.core.policy.Policies
import chiro.core.vault.VaultSnapshot
import org.snakeyaml.engine.v2.api.Load
import org.snakeyaml.engine.v2.api.LoadSettings
import java.nio.file.Path
import kotlin.io.path.exists
import kotlin.io.path.readText

/** One entry of `mirrors.yaml`: a folder on the server that a sync tool carries away. */
data class Mirror(
    /** Lower-case slug: the folder's name, and `mirror:<name>` in the logs. */
    val name: String,
    val tierLimit: String?,
    /** Area prefixes such as `10-19`; null for `all`. */
    val areas: List<String>?,
    val active: Boolean,
    val syncTool: String? = null,
    val created: String? = null,
    val revoked: String? = null,
    /**
     * Whether a device's changes come back as plans for you to review; off unless
     * `write_back: true`, so a mirror stays one way until you turn it on.
     */
    val writeBack: Boolean = false,
) {
    /** Whether chiro keeps its folder in step: active and not retired. */
    val syncs: Boolean get() = active && revoked == null

    /** Whether chiro takes a device's changes back as plans now: write-back on, and the mirror in step. */
    val writesBack: Boolean get() = syncs && writeBack

    /** Whether a document at [path] lies in one of [areas]. */
    fun takesArea(path: String): Boolean {
        val wanted = areas ?: return true
        val area = path.substringBefore('/')
        return wanted.any { area == it || area.startsWith("$it ") }
    }

    /**
     * Whether a document at [tier] may go into this mirror: at or below [tierLimit], never the
     * server-only tier. A limit that names no tier lets nothing through.
     */
    fun takesTier(
        policies: Policies,
        tier: String,
    ): Boolean {
        val limit = tierLimit?.let { policies.rank(it) }?.takeIf { it >= 0 } ?: return false
        val rank = policies.rank(tier)
        return rank in 0..limit && tier != policies.serverOnly
    }
}

/** The mirrors in a vault's `mirrors.yaml`, and what is wrong with the file. */
class MirrorRegistry(
    val mirrors: List<Mirror>,
    val problems: List<String> = emptyList(),
) {
    fun find(name: String): Mirror? = mirrors.firstOrNull { it.name == name }

    companion object {
        const val FILE = "mirrors.yaml"

        private val NAME = Regex("^[a-z0-9][a-z0-9-]*$")

        @Suppress("UNCHECKED_CAST")
        fun parse(
            yaml: String,
            policies: Policies? = null,
        ): MirrorRegistry {
            val root =
                Load(LoadSettings.builder().build()).loadFromString(yaml) as? Map<String, Any?>
                    ?: throw IllegalArgumentException("$FILE is not a YAML map")
            val entries = (root["mirrors"] as? List<*>)?.filterIsInstance<Map<String, Any?>>().orEmpty()
            val problems = mutableListOf<String>()
            val mirrors =
                entries.mapNotNull { e ->
                    val name = e["name"]?.toString()
                    if (name == null || !NAME.matches(name)) {
                        problems += "a mirror's name '${name ?: ""}' is not a lower-case slug; it is skipped"
                        return@mapNotNull null
                    }
                    val areas =
                        when (val a = e["areas"]) {
                            null, "all" -> null
                            is List<*> -> a.map { it.toString() }
                            else -> {
                                problems += "mirror $name: areas must be 'all' or a list; it takes none"
                                emptyList()
                            }
                        }
                    val limit = e["tier_limit"]?.toString()
                    if (policies != null && limit != null) {
                        when {
                            !policies.isKnown(limit) ->
                                problems +=
                                    "mirror $name: tier_limit '$limit' names no tier; it takes nothing"
                            limit == policies.serverOnly ->
                                problems += "mirror $name: '$limit' is server-only; the mirror takes the tiers below it"
                        }
                    }
                    Mirror(
                        name = name,
                        tierLimit = limit,
                        areas = areas,
                        active = e["active"] == true,
                        syncTool = e["sync_tool"]?.toString(),
                        created = e["created"]?.toString(),
                        revoked = e["revoked"]?.toString(),
                        writeBack = e["write_back"] == true,
                    )
                }
            mirrors.groupBy { it.name }.filter { it.value.size > 1 }.keys.forEach {
                problems += "mirror $it is named twice; neither syncs"
            }
            val twice = mirrors.groupBy { it.name }.filter { it.value.size > 1 }.keys
            return MirrorRegistry(mirrors.filter { it.name !in twice }, problems)
        }

        /** Where the vault's `mirrors.yaml` is or would be: beside `policies.yaml`. */
        fun file(snapshot: VaultSnapshot): Path? =
            snapshot.systemFiles
                .firstOrNull { it.endsWith("/policies.yaml") }
                ?.let { snapshot.root.resolve(it).resolveSibling(FILE) }

        /** The vault's mirrors, read from disk now; none without `mirrors.yaml`. */
        fun of(snapshot: VaultSnapshot): MirrorRegistry {
            val file = file(snapshot)?.takeIf { it.exists() } ?: return MirrorRegistry(emptyList())
            return try {
                parse(file.readText(), Policies.of(snapshot))
            } catch (e: Exception) {
                MirrorRegistry(emptyList(), listOf("$FILE cannot be read: ${e.message}"))
            }
        }
    }
}
