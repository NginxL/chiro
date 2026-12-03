package chiro.core.ai

import chiro.core.classify.AnthropicModel
import chiro.core.classify.ClassifierModel
import chiro.core.config.Environment

/**
 * A call to a provider that brought nothing back. [reason] is short and safe to log and to show:
 * an HTTP status or the kind of network error, never the provider's own message, which may quote
 * what was sent.
 */
class ModelCallFailed(
    val reason: String,
    /** The HTTP status, when the provider answered with one. */
    val status: Int? = null,
    cause: Throwable? = null,
) : Exception(reason, cause)

/** A provider's key as the app may show it: where it comes from, never its value. */
data class ProviderKey(
    /** The variables it may come from. */
    val variables: List<String>,
    /** `NAME` or `NAME_FILE` of the one that set it; null while none does. */
    val via: String? = null,
    /** Why a variable that is set cannot be used: both forms set, a file that cannot be read. */
    val problem: String? = null,
) {
    val set: Boolean get() = via != null
}

/**
 * The providers chiro can call: Anthropic's API, which needs no setting, and the ones in the `ai`
 * settings. Read again on every question, so a change on the page takes effect with the next call;
 * the environment is read once, as every variable is.
 */
class Providers(
    private val settings: () -> AiSettings = { AiSettings() },
    private val env: () -> Environment = { Environment.current },
) {
    /** Every provider, the built-in one first. A setting that takes its id is ignored. */
    fun all(): List<Provider> = listOf(Provider.BUILT_IN) + settings().providers.filterNot { it.builtIn }

    fun find(id: String): Provider? = all().firstOrNull { it.id == id }

    /** Where [provider]'s key comes from. */
    fun key(provider: Provider): ProviderKey {
        val e = env()
        val used = provider.keyVariables.firstOrNull { e[it] != null }
        return ProviderKey(
            variables = provider.keyVariables,
            via = used?.let { e.via(it) },
            problem = provider.keyVariables.firstNotNullOfOrNull { e.problems[it] },
        )
    }

    /** Why [provider] cannot be called now, as a sentence; null when it can. */
    fun unusable(provider: Provider): String? {
        val key = key(provider)
        return when {
            key.problem != null -> key.problem
            provider.needsKey && !key.set ->
                "no ${provider.keyVariables.first()} in the environment"
            else -> null
        }
    }

    /** [model] at [provider], asked for JSON by a schema. Closing it frees its connections. */
    fun classifierModel(
        provider: Provider,
        model: String,
    ): ClassifierModel {
        val e = env()
        return when (provider.type) {
            Provider.TYPE_ANTHROPIC ->
                if (provider.builtIn) {
                    AnthropicModel(model, e)
                } else {
                    AnthropicModel(model, e, baseUrl = provider.address, key = secret(provider, e))
                }
            else -> OpenAiModel(provider.address!!, secret(provider, e), model)
        }
    }

    /** [model] at [provider] for a chat with tools, answered as a stream. Closing it frees its connections. */
    fun chatModel(
        provider: Provider,
        model: String,
    ): ChatModel {
        val e = env()
        return when (provider.type) {
            Provider.TYPE_ANTHROPIC ->
                if (provider.builtIn) {
                    AnthropicChat(model, e)
                } else {
                    AnthropicChat(model, e, baseUrl = provider.address, key = secret(provider, e))
                }
            else -> OpenAiChat(provider.address!!, secret(provider, e), model)
        }
    }

    /**
     * The models [provider] offers, asked from it now: a check that its address answers and its
     * key is taken, which sends no document text. Throws [ModelCallFailed] with the reason.
     */
    fun models(provider: Provider): List<String> {
        unusable(provider)?.let { throw ModelCallFailed(it) }
        val e = env()
        return when (provider.type) {
            Provider.TYPE_ANTHROPIC ->
                if (provider.builtIn) {
                    AnthropicModel("", e)
                } else {
                    AnthropicModel("", e, baseUrl = provider.address, key = secret(provider, e))
                }.use { it.models() }
            else -> OpenAiModel(provider.address!!, secret(provider, e), "").use { it.models() }
        }
    }

    private fun secret(
        provider: Provider,
        e: Environment,
    ): String? = provider.keyVariables.firstNotNullOfOrNull { e[it] }
}
