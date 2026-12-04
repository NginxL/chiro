package chiro.core.clients

import chiro.core.policy.Policies
import chiro.core.policy.Release
import chiro.core.vault.VaultSnapshot
import org.snakeyaml.engine.v2.api.Load
import org.snakeyaml.engine.v2.api.LoadSettings
import java.nio.file.Path
import kotlin.io.path.exists
import kotlin.io.path.readText

/** Whether Redacted and Ask text reaches a client redacted. Declared, not verified. */
enum class Trust {
    LOCAL,
    CLOUD,
    ;

    val wire: String get() = name.lowercase()

    /** What [tier] releases to a client of this trust; [Release.DENY] for an unknown tier. */
    fun release(
        policies: Policies,
        tier: String,
    ): Release =
        policies.tiers.firstOrNull { it.id == tier }?.let { if (this == LOCAL) it.local else it.cloud }
            ?: Release.DENY

    companion object {
        /** `local` or `cloud`; anything else counts as `cloud`, the trust that sees less. */
        fun of(value: Any?): Trust = if (value?.toString() == "local") LOCAL else CLOUD
    }
}

/** Whether a client may propose plans; no effect before AI writes. */
enum class WriteMode {
    NONE,
    APPROVE,
    AUTO,
    ;

    val wire: String get() = name.lowercase()

    companion object {
        fun of(value: Any?): WriteMode = entries.firstOrNull { it.wire == value?.toString() } ?: NONE
    }
}

/**
 * One entry in `clients.yaml`: an AI or API client that connects with its own
 * token, or the cloud classifier chiro calls itself (`kind: classifier`), which never connects.
 */
data class ApiClient(
    val id: String,
    val name: String,
    val trust: Trust,
    /** As written; null when missing. [limit] is what the gate uses. */
    val tierLimit: String?,
    val writeMode: WriteMode = WriteMode.NONE,
    val tokenSha256: String? = null,
    val created: String? = null,
    val revoked: String? = null,
    val kind: String? = null,
    /** Whether it may add documents to the inbox (`add_to_inbox`); off unless the owner turns it on. */
    val addToInbox: Boolean = false,
) {
    /** How the logs name it. */
    val by: String get() = "$BY$id"

    /** Whether a token can sign in as this client: not the classifier, not revoked, with a token hash. */
    val connects: Boolean get() = kind == null && revoked == null && tokenSha256 != null

    /**
     * The tier limit the gate applies: [tierLimit], or the most open tier when it is missing or
     * names no tier (deny by default), never beyond what chiro can serve this trust yet
     * ([ClientLimits.servable]).
     */
    fun limit(
        policies: Policies,
        redacts: Boolean = false,
    ): String {
        val written = tierLimit?.takeIf { policies.isKnown(it) } ?: policies.tiers.first().id
        val servable = ClientLimits.servable(policies, trust, redacts)
        return if (policies.rank(written) <= policies.rank(servable)) written else servable
    }

    companion object {
        /** How [by] starts: `client:<id>`. */
        const val BY = "client:"
    }
}

/**
 * What chiro can serve a client exactly, before redaction and approvals exist.
 */
object ClientLimits {
    /**
     * The most restrictive tier a client of [trust] can be given: never the server-only tier, and
     * without a PII detector ([redacts] false) the tier before the first, from the most open,
     * whose release to [trust] needs redaction (`redacted`, `approve_redacted`). With the default
     * policies and no detector: `open` for cloud clients, `ask` for local ones; with one, `ask`
     * for both. (A cloud client gets more than Open only when you raise its limit; chiro only allows
     * it.)
     */
    fun servable(
        policies: Policies,
        trust: Trust,
        redacts: Boolean = false,
    ): String {
        val usable = policies.tiers.dropLast(1)
        if (redacts) return usable.lastOrNull()?.id ?: policies.tiers.first().id
        val firstRedacting = usable.indexOfFirst { trust.release(policies, it.id) in REDACTING }
        val last = if (firstRedacting < 0) usable.lastIndex else firstRedacting - 1
        return usable.getOrNull(last)?.id ?: policies.tiers.first().id
    }

    private val REDACTING = setOf(Release.REDACTED, Release.APPROVE_REDACTED)
}

/** The clients in a vault's `clients.yaml`. */
class ClientRegistry(
    val clients: List<ApiClient>,
) {
    /**
     * The client [token] signs in as, or null. The token's SHA-256 is compared with every client
     * that [ApiClient.connects], each in constant time. A token that two clients share signs in as
     * neither: which limit it gets must never depend on the order of the entries.
     */
    fun authenticate(token: String): ApiClient? {
        if (token.isBlank()) return null
        val hash = Tokens.sha256(token)
        val matches = clients.filter { it.connects }.filter { Tokens.sameHash(hash, it.tokenSha256!!) }
        return matches.singleOrNull()
    }

    /** A client by its id, or by a unique end of it (listings show the last six characters). */
    fun find(id: String): ApiClient? {
        val wanted = id.uppercase()
        clients.firstOrNull { it.id == wanted }?.let { return it }
        return clients.filter { it.id.endsWith(wanted) }.singleOrNull()
    }

    companion object {
        const val FILE = "clients.yaml"

        @Suppress("UNCHECKED_CAST")
        fun parse(yaml: String): ClientRegistry {
            val root =
                Load(LoadSettings.builder().build()).loadFromString(yaml) as? Map<String, Any?>
                    ?: throw IllegalArgumentException("$FILE is not a YAML map")
            val entries = (root["clients"] as? List<*>)?.filterIsInstance<Map<String, Any?>>().orEmpty()
            return ClientRegistry(
                entries.map { e ->
                    ApiClient(
                        id = e["id"].toString(),
                        name = e["name"]?.toString() ?: e["id"].toString(),
                        trust = Trust.of(e["trust"]),
                        tierLimit = e["tier_limit"]?.toString(),
                        writeMode = WriteMode.of(e["write_mode"]),
                        tokenSha256 = e["token_sha256"]?.toString()?.lowercase(),
                        created = e["created"]?.toString(),
                        revoked = e["revoked"]?.toString(),
                        kind = e["kind"]?.toString(),
                        addToInbox = e["add_to_inbox"]?.toString() == "true",
                    )
                },
            )
        }

        /** Where the vault's `clients.yaml` is or would be: beside `policies.yaml`; null without one. */
        fun file(snapshot: VaultSnapshot): Path? =
            snapshot.systemFiles
                .firstOrNull { it.endsWith("/policies.yaml") }
                ?.let { snapshot.root.resolve(it).resolveSibling(FILE) }

        /** The vault's clients, read from disk now; none for a vault without `clients.yaml`. */
        fun of(snapshot: VaultSnapshot): ClientRegistry =
            file(snapshot)?.takeIf { it.exists() }?.let { parse(it.readText()) } ?: ClientRegistry(emptyList())
    }
}
