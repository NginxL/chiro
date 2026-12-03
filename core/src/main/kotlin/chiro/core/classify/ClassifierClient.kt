package chiro.core.classify

import chiro.core.ai.Provider
import chiro.core.journal.AuditLog
import chiro.core.vault.VaultSnapshot
import org.snakeyaml.engine.v2.api.Load
import org.snakeyaml.engine.v2.api.LoadSettings
import kotlin.io.path.readText

/**
 * The cloud classifier's entry in `clients.yaml`: a client
 * chiro calls itself, with no token, that sees only the classifier view. Off unless you set
 * `active: true`. Its model runs at one of the server's AI providers; a key comes from the
 * environment, never from the vault.
 */
data class ClassifierClient(
    val id: String,
    val name: String,
    val model: String = DEFAULT_MODEL,
    /** The provider that runs [model]: one of the server's AI providers; Anthropic's API when none is named. */
    val provider: String = Provider.ANTHROPIC,
    val active: Boolean = false,
    /**
     * Send about 300 characters of each document's text too, with personal data replaced (the
     * default); false sends the file name alone.
     */
    val excerpt: Boolean = true,
    /** Names replaced by `<NAME>` before anything is sent: yours, your family's. */
    val redact: List<String> = emptyList(),
    /** Days `.chiro/sent/` keeps what each call sent and what came back; 0 keeps nothing. */
    val keepSent: Int = AuditLog.KEEP_SENT_DAYS,
) {
    /** How the logs name it. */
    val by: String get() = "client:$id"

    companion object {
        const val KIND = "classifier"
        const val DEFAULT_MODEL = "claude-haiku-5-5"

        /** The first classifier entry that is not revoked, or null. */
        @Suppress("UNCHECKED_CAST")
        fun parse(yaml: String): ClassifierClient? {
            val root = Load(LoadSettings.builder().build()).loadFromString(yaml) as? Map<String, Any?> ?: return null
            val entry =
                (root["clients"] as? List<*>)
                    ?.filterIsInstance<Map<String, Any?>>()
                    ?.firstOrNull { it["kind"] == KIND && it["revoked"] == null }
                    ?: return null
            return ClassifierClient(
                id = entry["id"].toString(),
                name = entry["name"]?.toString() ?: "Cloud classifier",
                model = entry["model"]?.toString() ?: DEFAULT_MODEL,
                provider = entry["provider"]?.toString()?.trim()?.ifEmpty { null } ?: Provider.ANTHROPIC,
                active = entry["active"] == true,
                excerpt = entry["excerpt"] != false,
                redact = (entry["redact"] as? List<*>)?.map { it.toString() }.orEmpty(),
                keepSent = (entry["keep_sent"] as? Number)?.toInt()?.coerceAtLeast(0) ?: AuditLog.KEEP_SENT_DAYS,
            )
        }

        /** The vault's classifier from `00-09 System/01 …/clients.yaml`, if it has one. */
        fun of(snapshot: VaultSnapshot): ClassifierClient? =
            snapshot.systemFiles
                .firstOrNull { it.endsWith("/clients.yaml") }
                ?.let { runCatching { parse(snapshot.root.resolve(it).readText()) }.getOrNull() }
    }
}
