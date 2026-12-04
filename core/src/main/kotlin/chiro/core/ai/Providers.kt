package chiro.core.ai

import chiro.core.classify.AnthropicModel
import chiro.core.classify.ClassifierModel
import chiro.core.classify.ModelReply
import chiro.core.config.Environment
import chiro.core.config.SecretResolver
import chiro.core.config.SecretState
import kotlinx.serialization.json.JsonObject
import java.time.YearMonth

/**
 * A call to a provider that brought nothing back. [reason] is short and safe to keep for good: an
 * HTTP status or the kind of network error, never the provider's own message, which may quote
 * what was sent.
 */
open class ModelCallFailed(
    val reason: String,
    /** The HTTP status, when the provider answered with one. */
    val status: Int? = null,
    cause: Throwable? = null,
    /**
     * What the provider said about it in its own words ([said]): a status alone does not tell a
     * wrong model name from a request the provider cannot read. For the owner's eyes and chiro's
     * log, never for the audit log, which is kept for good.
     */
    val said: String? = null,
) : Exception(reason, cause) {
    companion object {
        /** The most characters of a provider's own words that chiro shows and logs. */
        const val MOST_SAID = 300

        private const val MASKED = "(key)"

        /** Shorter values are not looked for: they would mask ordinary words. */
        private const val SHORTEST_SECRET = 8

        /** What a key looks like at the providers chiro knows, a masked one too, and a bearer token. */
        private val KEY_LIKE = Regex("""\bsk-[\w*-]{6,}|\bBearer\s+\S+""", RegexOption.IGNORE_CASE)
        private val BLANKS = Regex("""[\s\p{Cc}\p{Cf}]+""")

        /**
         * [raw], a provider's message about a call it refused, as chiro shows and logs it: on one
         * line, without [secrets] (what the call signed in with) or anything that looks like a
         * key, and at most [MOST_SAID] characters. Null when it said nothing.
         */
        fun said(
            raw: String?,
            secrets: List<String?> = emptyList(),
        ): String? {
            var text = raw ?: return null
            secrets.filterNotNull().filter { it.length >= SHORTEST_SECRET }.forEach { text = text.replace(it, MASKED) }
            text = text.replace(KEY_LIKE, MASKED).replace(BLANKS, " ").trim()
            return when {
                text.isEmpty() -> null
                text.length > MOST_SAID -> text.take(MOST_SAID).trimEnd() + "…"
                else -> text
            }
        }
    }
}

/** A provider's key as the app may show it: where it comes from, never its value. */
data class ProviderKey(
    /** The variables it may come from. */
    val variables: List<String>,
    /** The one in use, or the first while none is set: where it comes from, and when it changed. */
    val state: SecretState = SecretState(variables.first()),
    /** Why a variable that is set cannot be used: both forms set, a file that cannot be read. */
    val problem: String? = null,
) {
    /** `NAME` or `NAME_FILE` of the variable that set it; null when the web app did, or nothing. */
    val via: String? get() = state.via

    val set: Boolean get() = state.set
}

/**
 * The providers chiro can call: Anthropic's API, which needs no setting, and the ones in the `ai`
 * settings. Read again on every question, so a change on the page takes effect with the next call,
 * a key set in the web app too; the environment is read once, as every variable is.
 */
class Providers(
    private val settings: () -> AiSettings = { AiSettings() },
    /** Where keys come from: the environment first, then the web app's. */
    private val env: () -> Environment = { SecretResolver.current.environment() },
    /** Where the tokens of every call are counted; without it nothing is counted and no budget holds. */
    private val usage: AiUsage? = null,
) {
    /**
     * Every provider, the built-in one first. A setting with its id gives it a monthly budget and
     * prices and nothing else: what it is stays as chiro has it.
     */
    fun all(): List<Provider> {
        val set = settings().providers
        val own = set.firstOrNull { it.builtIn }
        val builtIn =
            Provider.BUILT_IN.copy(
                budgetTokens = own?.budgetTokens,
                inputPrice = own?.inputPrice,
                outputPrice = own?.outputPrice,
            )
        return listOf(builtIn) + set.filterNot { it.builtIn }
    }

    fun find(id: String): Provider? = all().firstOrNull { it.id == id }

    /** [provider]'s month so far: the tokens chiro's calls to it used, against its budget if it has one. */
    fun spent(provider: Provider): Spent {
        val month = usage?.month() ?: YearMonth.now()
        return Spent(provider, usage?.of(provider.id, month) ?: MonthUsage(), month.plusMonths(1).atDay(1))
    }

    /** [provider]'s month when its budget is used up, so no call to it starts; null while calls may start. */
    fun exhausted(provider: Provider): Spent? =
        if (provider.budgetTokens ==
            null
        ) {
            null
        } else {
            spent(provider).takeIf { it.exhausted }
        }

    /** Where [provider]'s key comes from: the environment, the web app, or nowhere yet. */
    fun key(provider: Provider): ProviderKey {
        val e = env()
        val used = provider.keyVariables.firstOrNull { e[it] != null } ?: provider.keyVariables.first()
        return ProviderKey(
            variables = provider.keyVariables,
            state = e.state(used),
            problem = provider.keyVariables.firstNotNullOfOrNull { e.problems[it] },
        )
    }

    /**
     * Why no call to [provider] starts now, as the rest of a sentence; null when one can. Its key
     * is missing or cannot be read, or its monthly budget is used up.
     */
    fun unusable(provider: Provider): String? = keyless(provider) ?: exhausted(provider)?.reason()

    /** Why [provider] has no key to call it with, as the rest of a sentence; null when it has one or needs none. */
    fun keyless(provider: Provider): String? {
        val key = key(provider)
        return when {
            key.problem != null -> key.problem
            provider.needsKey && !key.set ->
                "no key is set (on the AI providers page, or as ${provider.keyVariables.first()} in chiro's " +
                    "environment)"
            else -> null
        }
    }

    /**
     * [model] at [provider], asked for JSON by a schema. Closing it frees its connections. Every
     * call counts toward the provider's month, and none starts once its budget is used up.
     */
    fun classifierModel(
        provider: Provider,
        model: String,
    ): ClassifierModel {
        val e = env()
        val inner =
            when (provider.type) {
                Provider.TYPE_ANTHROPIC ->
                    if (provider.builtIn) {
                        AnthropicModel(model, e)
                    } else {
                        AnthropicModel(model, e, baseUrl = provider.address, key = secret(provider, e))
                    }
                else -> OpenAiModel(provider.address!!, secret(provider, e), model)
            }
        return MeteredClassifier(inner, provider.id)
    }

    /**
     * [model] at [provider] for a chat with tools, answered as a stream. Closing it frees its
     * connections. Every call counts toward the provider's month, and none starts once its budget
     * is used up.
     */
    fun chatModel(
        provider: Provider,
        model: String,
    ): ChatModel {
        val e = env()
        val inner =
            when (provider.type) {
                Provider.TYPE_ANTHROPIC ->
                    if (provider.builtIn) {
                        AnthropicChat(model, e)
                    } else {
                        AnthropicChat(model, e, baseUrl = provider.address, key = secret(provider, e))
                    }
                else -> OpenAiChat(provider.address!!, secret(provider, e), model)
            }
        return MeteredChat(inner, provider.id)
    }

    /** The provider [id] as it is set now, when its budget is used up: a budget raised meanwhile counts at once. */
    private fun spentUp(id: String): Spent? = find(id)?.let { exhausted(it) }

    private fun count(
        id: String,
        inputTokens: Long?,
        outputTokens: Long?,
    ) {
        // A count that cannot be written must not lose the answer that was paid for.
        runCatching { usage?.add(id, inputTokens, outputTokens) }
    }

    private inner class MeteredClassifier(
        private val inner: ClassifierModel,
        private val provider: String,
    ) : ClassifierModel,
        AutoCloseable {
        override fun answer(
            system: String,
            user: String,
            schema: JsonObject,
        ): ModelReply {
            spentUp(provider)?.let { throw BudgetReached(it) }
            return inner.answer(system, user, schema).also { count(provider, it.inputTokens, it.outputTokens) }
        }

        override fun close() {
            (inner as? AutoCloseable)?.close()
        }
    }

    private inner class MeteredChat(
        private val inner: ChatModel,
        private val provider: String,
    ) : ChatModel {
        override fun refusal(): String? = spentUp(provider)?.message()

        override fun reply(
            request: ChatRequest,
            onText: (String) -> Unit,
            stopped: () -> Boolean,
        ): ChatReply {
            spentUp(provider)?.let { throw BudgetReached(it) }
            return inner.reply(request, onText, stopped).also { count(provider, it.inputTokens, it.outputTokens) }
        }

        override fun close() = inner.close()
    }

    /**
     * The models [provider] offers, asked from it now: a check that its address answers and its
     * key is taken, which sends no document text and uses no tokens, so a used-up budget does not
     * stop it. Throws [ModelCallFailed] with the reason.
     */
    fun models(provider: Provider): List<String> {
        keyless(provider)?.let { throw ModelCallFailed(it) }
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
