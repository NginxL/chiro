package chiro.core.chat

import chiro.core.ai.Provider
import chiro.core.clients.ApiClient
import chiro.core.clients.ClientRegistry
import chiro.core.clients.Trust
import chiro.core.clients.WriteMode
import chiro.core.journal.AuditLog
import chiro.core.vault.VaultSnapshot
import org.snakeyaml.engine.v2.api.Load
import org.snakeyaml.engine.v2.api.LoadSettings
import kotlin.io.path.exists
import kotlin.io.path.readText

/**
 * A chat's entry in `clients.yaml` (`kind: chat`): a model at one of the server's AI providers that
 * chiro's own Chat page talks to. It is a client like every other: it has a tier limit and a
 * trust, reads the vault only through the gateway's tools, and proposes changes only as plans. It
 * has no token, since it never connects: chiro calls its tools itself, as this client.
 */
data class ChatClient(
    /** The entry as the gate knows it: id, name, trust, tier limit, write mode. */
    val client: ApiClient,
    /** The provider that runs [model]: one of the server's AI providers. */
    val provider: String = Provider.ANTHROPIC,
    val model: String,
    /** Days `.chiro/sent/` keeps what each call sent and what came back; 0 keeps nothing. */
    val keepSent: Int = AuditLog.KEEP_SENT_DAYS,
) {
    val id: String get() = client.id
    val name: String get() = client.name

    /**
     * The client the gateway serves this chat as, at [provider]: the stricter of the entry's trust
     * and the provider's (a chat at a cloud provider is a cloud client, whatever its entry says),
     * and never more than proposing plans you approve.
     */
    fun effective(provider: Provider?): ApiClient =
        client.copy(
            trust = if (client.trust == Trust.LOCAL && provider?.trusted == Trust.LOCAL) Trust.LOCAL else Trust.CLOUD,
            writeMode = if (client.writeMode == WriteMode.NONE) WriteMode.NONE else WriteMode.APPROVE,
            tokenSha256 = null,
        )

    companion object {
        const val KIND = "chat"

        /** Every chat entry that is not revoked, in the file's order. */
        @Suppress("UNCHECKED_CAST")
        fun parse(yaml: String): List<ChatClient> {
            val clients = ClientRegistry.parse(yaml).clients.associateBy { it.id }
            val root =
                Load(LoadSettings.builder().build()).loadFromString(yaml) as? Map<String, Any?> ?: return emptyList()
            return (root["clients"] as? List<*>)
                ?.filterIsInstance<Map<String, Any?>>()
                ?.filter { it["kind"] == KIND && it["revoked"] == null }
                ?.mapNotNull { entry ->
                    val client = clients[entry["id"].toString()] ?: return@mapNotNull null
                    val model = entry["model"]?.toString()?.trim()?.ifEmpty { null } ?: return@mapNotNull null
                    ChatClient(
                        client = client,
                        provider = entry["provider"]?.toString()?.trim()?.ifEmpty { null } ?: Provider.ANTHROPIC,
                        model = model,
                        keepSent =
                            (entry["keep_sent"] as? Number)?.toInt()?.coerceAtLeast(0) ?: AuditLog.KEEP_SENT_DAYS,
                    )
                }.orEmpty()
        }

        /** The vault's chats, read from disk now; none for a vault without `clients.yaml`, or one chiro cannot read. */
        fun of(snapshot: VaultSnapshot): List<ChatClient> =
            ClientRegistry
                .file(snapshot)
                ?.takeIf { it.exists() }
                ?.let { runCatching { parse(it.readText()) }.getOrNull() }
                .orEmpty()
    }
}
