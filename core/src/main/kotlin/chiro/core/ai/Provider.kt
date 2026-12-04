package chiro.core.ai

import chiro.core.clients.Trust
import chiro.core.config.DataDir
import chiro.core.config.SettingsFile
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.net.URI
import java.nio.file.Path

/**
 * Where chiro reaches a model: an API it calls itself, for the cloud classifier. A provider is a
 * setting of this server, since it names an address reachable from here; its key is never part of
 * it: it comes from the environment, or else from the web app's store, under the names of [keyVariables].
 */
@Serializable
data class Provider(
    /** A short lowercase name, as `clients.yaml` and the key's variable use it. */
    val id: String,
    val name: String = id,
    /** [TYPE_ANTHROPIC] or [TYPE_OPENAI]. */
    val type: String,
    /**
     * For `openai`, the API's address up to and including its version, such as
     * `https://openrouter.ai/api/v1` or `http://ollama:11434/v1`. For `anthropic`, only when it is
     * not Anthropic's own API.
     */
    val baseUrl: String? = null,
    /** `cloud`, or `local` for a model on your own machines. Declared by you, not verified. */
    val trust: String = Trust.CLOUD.wire,
    /**
     * The tokens, in and out together, that chiro's calls to it may use in a calendar month; null
     * for no limit. Once they are used, no new call starts until the next month.
     */
    val budgetTokens: Long? = null,
    /**
     * What a million tokens cost, going in and coming out, as you entered it: for the estimate
     * chiro shows beside the tokens, and for nothing else. chiro has no price list of its own.
     */
    val inputPrice: Double? = null,
    val outputPrice: Double? = null,
) {
    /** The provider chiro has without any setting: Anthropic's API with the keys it always read. */
    val builtIn: Boolean get() = id == ANTHROPIC

    /** What [trust] says; anything but `local` is `cloud`, the trust that sees less. */
    val trusted: Trust get() = if (builtIn) Trust.CLOUD else Trust.of(trust)

    /**
     * The names its key may have, each also as `NAME_FILE` in the environment; the first that is set
     * is used. The web app stores a key under the first.
     */
    val keyVariables: List<String>
        get() = if (builtIn) listOf("ANTHROPIC_API_KEY", "ANTHROPIC_AUTH_TOKEN") else listOf(keyVariable(id))

    /** Whether calls fail without a key: an `openai` address may be a local server that asks for none. */
    val needsKey: Boolean get() = type == TYPE_ANTHROPIC

    /** The address with no slash at its end; null for Anthropic's own API. */
    val address: String? get() = baseUrl?.trim()?.trimEnd('/')?.ifEmpty { null }

    /** What [inputTokens] and [outputTokens] cost at its prices; null when it has none. */
    fun estimate(
        inputTokens: Long,
        outputTokens: Long,
    ): Double? {
        if (inputPrice == null && outputPrice == null) return null
        return (inputTokens * (inputPrice ?: 0.0) + outputTokens * (outputPrice ?: 0.0)) / 1_000_000.0
    }

    /** What is wrong with this provider as a setting, each as a sentence; empty when it can be saved. */
    fun problems(): List<String> {
        val problems = mutableListOf<String>()
        if (budgetTokens != null && budgetTokens !in 1..MAX_BUDGET_TOKENS) {
            problems += "A monthly budget is a number of tokens above zero, or none."
        }
        if (listOfNotNull(inputPrice, outputPrice).any { !it.isFinite() || it < 0 || it > MAX_PRICE }) {
            problems += "A price per million tokens is a number from 0 up, or none."
        }
        if (!ID.matches(id)) {
            problems += "An id is 1 to 32 lowercase letters, digits and single hyphens, and starts with a letter."
        }
        if (name.isBlank() || name.length > 80) problems += "A provider needs a name of at most 80 characters."
        if (type !in TYPES) problems += "A provider's type is anthropic or openai."
        if (trust != Trust.CLOUD.wire && trust != Trust.LOCAL.wire) problems += "A provider's trust is cloud or local."
        val url = address
        when {
            url == null && type == TYPE_OPENAI ->
                problems += "An OpenAI-compatible provider needs its address, such as https://openrouter.ai/api/v1."
            url != null -> {
                val uri = runCatching { URI(url) }.getOrNull()
                val ok =
                    uri != null &&
                        uri.scheme in setOf("http", "https") &&
                        !uri.host.isNullOrBlank() &&
                        uri.userInfo == null &&
                        uri.query == null &&
                        uri.fragment == null
                if (!ok) {
                    problems += "The address is an http or https URL without a user name, a query or a fragment."
                }
            }
        }
        if (url == null && type == TYPE_ANTHROPIC && trust == Trust.LOCAL.wire) {
            problems += "Anthropic's own API is not local; local needs the address of a server of yours."
        }
        return problems
    }

    /**
     * Whether [address] looks like your own network, by its name alone (nothing is looked up):
     * this machine, a private or carrier-grade NAT range (a tailnet's), a name without a dot (a
     * compose service), or one ending in `.local`, `.lan`, `.internal`, `.home.arpa` or `.ts.net`.
     * False for Anthropic's own API.
     */
    fun looksLocal(): Boolean {
        val host =
            address
                ?.let { runCatching { URI(it).host }.getOrNull() }
                ?.lowercase()
                ?.trim('[', ']')
                ?: return false
        if (host == "localhost" || host == "::1") return true
        if (LOCAL_SUFFIXES.any { host.endsWith(it) }) return true
        IPV4.matchEntire(host)?.let { m ->
            val (a, b) =
                m.destructured
                    .toList()
                    .take(2)
                    .map { it.toInt() }
            return a == 127 ||
                a == 10 ||
                (a == 172 && b in 16..31) ||
                (a == 192 && b == 168) ||
                (a == 169 && b == 254) ||
                (a == 100 && b in 64..127)
        }
        // An IPv6 literal: unique local (fc00::/7) or link-local (fe80::/10).
        if (':' in host) return host.startsWith("fc") || host.startsWith("fd") || host.startsWith("fe80")
        return '.' !in host
    }

    companion object {
        const val ANTHROPIC = "anthropic"
        const val TYPE_ANTHROPIC = "anthropic"
        const val TYPE_OPENAI = "openai"
        val TYPES = listOf(TYPE_ANTHROPIC, TYPE_OPENAI)

        val ID = Regex("(?=.{1,32}$)[a-z][a-z0-9]*(?:-[a-z0-9]+)*")

        /** More than any month uses: a budget above it is a slip of the keyboard. */
        const val MAX_BUDGET_TOKENS = 1_000_000_000_000L
        const val MAX_PRICE = 1_000_000.0

        /** Anthropic's API, as chiro has it without any setting. */
        val BUILT_IN = Provider(id = ANTHROPIC, name = "Anthropic", type = TYPE_ANTHROPIC)

        private val LOCAL_SUFFIXES = listOf(".localhost", ".local", ".lan", ".internal", ".home.arpa", ".ts.net")
        private val IPV4 = Regex("""(\d{1,3})\.(\d{1,3})\.(\d{1,3})\.(\d{1,3})""")

        /** `CHIRO_AI_<ID>_KEY`: the id in capitals, `-` as `_`. */
        fun keyVariable(id: String): String = "CHIRO_AI_${id.uppercase().replace('-', '_')}_KEY"
    }
}

/** The `ai` part of `settings.json`: the providers you added, and how long the Chat page keeps conversations. */
@Serializable
data class AiSettings(
    val providers: List<Provider> = emptyList(),
    /** Days a conversation of the Chat page is kept after it was last written to; 0 keeps it until you remove it. */
    val chatRetentionDays: Int = CHAT_RETENTION_DAYS,
) {
    companion object {
        const val CHAT_RETENTION_DAYS = 7
        const val MAX_CHAT_RETENTION_DAYS = 365
    }
}

/** Where [AiSettings] are kept: the `ai` part of `settings.json`; every other part stays as it is. */
class AiSettingsStore(
    val file: Path,
) {
    private val json =
        Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
        }

    /** The settings; none when the file has no `ai` part, or it cannot be read as one. */
    fun get(): AiSettings =
        SettingsFile
            .part(file, KEY)
            ?.let { runCatching { json.decodeFromJsonElement(AiSettings.serializer(), it) }.getOrNull() }
            ?: AiSettings()

    fun save(settings: AiSettings) {
        SettingsFile.write(file, KEY, json.encodeToJsonElement(AiSettings.serializer(), settings))
    }

    companion object {
        private const val KEY = "ai"

        /** `settings.json` in chiro's data folder, else in the vault's `.chiro/`, for a run without one. */
        fun locate(
            vault: Path,
            data: Path? = DataDir.locate(),
        ): Path = DataDir.state(vault, data).resolve(DataDir.SETTINGS)
    }
}
