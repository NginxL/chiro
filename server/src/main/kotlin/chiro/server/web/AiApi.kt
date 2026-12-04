package chiro.server.web

import chiro.core.ai.ModelCallFailed
import chiro.core.ai.Provider
import chiro.core.ai.TokenCount
import chiro.core.chat.ChatClient
import chiro.core.classify.ClassifierClient
import chiro.core.clients.ClientAdmin
import chiro.core.clients.Trust
import io.ktor.http.HttpStatusCode
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable

/** A provider as the AI providers page shows it. Its key is never part of this: only where it comes from. */
@Serializable
data class ProviderView(
    val id: String,
    val name: String,
    val type: String,
    /** The API's address; null for Anthropic's own. */
    val baseUrl: String? = null,
    val trust: String,
    /** The provider chiro has without any setting; it cannot be changed or removed. */
    val builtIn: Boolean,
    /** The names its key may have (each also as `NAME_FILE` in the environment); the web app sets the first. */
    val keyVariables: List<String>,
    /** `NAME` or `NAME_FILE` of the variable that set the key; null while none does, or the web app did. */
    val keyFrom: String? = null,
    /** Where its key comes from, never the key: the environment, the web app, or nowhere yet. */
    val key: KeyView,
    /** Whether calls need a key: an OpenAI-compatible address may be a local server that asks for none. */
    val needsKey: Boolean,
    /** Why it has no key to be called with, as a sentence; null when it has one or needs none. */
    val unusable: String? = null,
    /** What to know about its address and trust, each as a sentence. */
    val warnings: List<String> = emptyList(),
    /** The clients in `clients.yaml` that use it, by name. */
    val usedBy: List<String> = emptyList(),
    /** Those of them that are chats: they are as local as this provider. */
    val chats: List<String> = emptyList(),
    /** The tokens, in and out together, chiro's calls to it may use in a calendar month; null for no limit. */
    val budgetTokens: Long? = null,
    /** What a million tokens cost, going in and coming out, as you entered it: for the estimate only. */
    val inputPrice: Double? = null,
    val outputPrice: Double? = null,
    /** What chiro's calls to it used in this calendar month. */
    val inputTokens: Long = 0,
    val outputTokens: Long = 0,
    val calls: Long = 0,
    /** The month's tokens at its prices, as an estimate; null when it has no prices. */
    val cost: Double? = null,
    /** The first day of the next month, when the count starts again. */
    val resets: String = "",
    /** Why no call starts now: its budget is used up. Null while calls may start. */
    val exhausted: String? = null,
)

@Serializable
data class AiView(
    val providers: List<ProviderView>,
    /** Whether providers can be added here: only with a place for this server's settings. */
    val editable: Boolean,
    /** Whether keys can be set in the web app, and what to do when they cannot. */
    val store: StoreView? = null,
)

@Serializable
data class ProviderRequest(
    val id: String? = null,
    val name: String = "",
    val type: String = Provider.TYPE_OPENAI,
    val baseUrl: String? = null,
    val trust: String = Trust.CLOUD.wire,
    /** For a change that makes a provider with chats local: that you have seen what they then get. */
    val confirm: Boolean = false,
)

/** A provider's monthly budget in tokens and its prices per million tokens; each null for none. */
@Serializable
data class ProviderBudget(
    val budgetTokens: Long? = null,
    val inputPrice: Double? = null,
    val outputPrice: Double? = null,
)

@Serializable
data class ProviderCheck(
    val ok: Boolean,
    val message: String,
    /** The models the provider offers, when it answered. */
    val models: List<String> = emptyList(),
)

internal fun Route.aiRoutes(context: OwnerContext) {
    get("/ai") {
        val using = usedBy(context)
        val chats = ChatClient.of(context.snapshot()).groupBy({ it.provider }, { it.name })
        call.respond(
            AiView(
                context.providers.all().map { view(context, it, using[it.id].orEmpty(), chats[it.id].orEmpty()) },
                editable = context.aiSettings != null,
                store = StoreView.of(context.secretResolver.status()),
            ),
        )
    }
    post("/ai/providers") {
        val r = call.receive<ProviderRequest>()
        val store = store(context)
        val provider = cleaned(r, r.id.orEmpty().trim(), r.type)
        if (context.providers.find(provider.id) != null) {
            throw ApiException(HttpStatusCode.Conflict, "A provider \"${provider.id}\" exists already.")
        }
        store.save(store.get().let { it.copy(providers = it.providers + provider) })
        call.respond(Done(message = "Added ${provider.name}." + keyHint(context, provider)))
    }
    post("/ai/providers/{id}") {
        val r = call.receive<ProviderRequest>()
        val store = store(context)
        val before = own(context, call.parameters["id"])
        // Its id and type stay: clients name it by the id, and the key's variable is made from it.
        // Its budget and prices are set on their own, and stay as they are here.
        val provider =
            cleaned(r, before.id, before.type).copy(
                budgetTokens = before.budgetTokens,
                inputPrice = before.inputPrice,
                outputPrice = before.outputPrice,
            )
        // A chat is as local as its provider. A local model gets in clear what a cloud model gets
        // redacted, so making a provider with chats local is yours to confirm.
        val chats = ChatClient.of(context.snapshot()).filter { it.provider == before.id }
        val moves = provider.trusted != before.trusted && chats.isNotEmpty()
        val names = chats.joinToString { it.name }
        if (moves && provider.trusted == Trust.LOCAL && !r.confirm) {
            throw ApiException(
                HttpStatusCode.Conflict,
                "Trusting ${provider.name} as local gives $names text in clear that a cloud model gets redacted, " +
                    "within ${if (chats.size == 1) "its limit" else "their limits"}. This needs your confirmation.",
            )
        }
        store.save(
            store.get().let { s ->
                s.copy(
                    providers =
                        s.providers.map {
                            if (it.id ==
                                before.id
                            ) {
                                provider
                            } else {
                                it
                            }
                        },
                )
            },
        )
        if (moves) {
            val admin = ClientAdmin(context.vault, redacts = context.redaction != null)
            chats.forEach { admin.setChatTrust(it.id, provider.trusted) }
        }
        val verb = if (chats.size == 1) "is" else "are"
        val followed = if (moves) " $names $verb ${provider.trusted.wire} now." else ""
        // A key set in the web app goes to the address it was set for: a session that points the
        // provider elsewhere does not take the key along.
        val cleared =
            if (provider.address != before.address && forgetKey(context, provider)) {
                " Its key was set here for the old address and is cleared: set it again for the new one."
            } else {
                ""
            }
        call.respond(Done(message = "Saved ${provider.name}.$followed$cleared"))
    }
    // A monthly budget in tokens, and prices for the estimate: for every provider, Anthropic's own
    // API too, which takes nothing else. Its setting is an entry with its id that holds only these.
    post("/ai/providers/{id}/budget") {
        val r = call.receive<ProviderBudget>()
        val store = store(context)
        val before =
            call.parameters["id"]?.let { context.providers.find(it) }
                ?: throw ApiException(HttpStatusCode.NotFound, NO_PROVIDER)
        val provider =
            before.copy(
                budgetTokens = r.budgetTokens,
                inputPrice = r.inputPrice,
                outputPrice = r.outputPrice,
            )
        val problems = provider.problems()
        if (problems.isNotEmpty()) throw ApiException(HttpStatusCode.BadRequest, problems.joinToString(" "))
        val limited = provider.budgetTokens != null || provider.inputPrice != null || provider.outputPrice != null
        store.save(
            store.get().let { s ->
                s.copy(
                    providers =
                        if (provider.builtIn) {
                            s.providers.filterNot { it.builtIn } + listOfNotNull(provider.takeIf { limited })
                        } else {
                            s.providers.map { if (it.id == provider.id) provider else it }
                        },
                )
            },
        )
        val spent = context.providers.spent(provider)
        val budget = provider.budgetTokens
        val said =
            when {
                budget == null -> "${provider.name} has no monthly budget."
                spent.exhausted -> spent.message()
                else ->
                    "${provider.name} may use ${TokenCount.short(budget)} tokens a month; " +
                        "${TokenCount.short(spent.used.tokens)} are used."
            }
        call.respond(Done(message = said))
    }
    post("/ai/providers/{id}/remove") {
        val store = store(context)
        val provider = own(context, call.parameters["id"])
        val using = usedBy(context)[provider.id].orEmpty()
        if (using.isNotEmpty()) {
            throw ApiException(
                HttpStatusCode.Conflict,
                "${provider.name} is used by ${using.joinToString()}. Give ${if (using.size == 1) "it" else "them"} " +
                    "another provider first.",
            )
        }
        store.save(store.get().let { s -> s.copy(providers = s.providers.filterNot { it.id == provider.id }) })
        val cleared = if (forgetKey(context, provider)) " Its key in the web app is cleared too." else ""
        call.respond(Done(message = "Removed ${provider.name}.$cleared"))
    }
    // Asks the provider for its list of models: its address answers and its key is taken, and no
    // document text is sent.
    post("/ai/providers/{id}/check") {
        val provider =
            call.parameters["id"]?.let { context.providers.find(it) }
                ?: throw ApiException(HttpStatusCode.NotFound, NO_PROVIDER)
        val check =
            try {
                val models = withContext(Dispatchers.IO) { context.providers.models(provider) }.sorted()
                ProviderCheck(true, "${provider.name} answers and offers ${models.size} model(s).", models.take(MODELS))
            } catch (e: ModelCallFailed) {
                ProviderCheck(false, sentence("${provider.name} did not answer the check: ${e.reason}"))
            }
        call.respond(check)
    }
}

private const val MODELS = 500
private const val NO_PROVIDER = "This provider is not set up (any more)."

private fun store(context: OwnerContext) =
    context.aiSettings
        ?: throw ApiException(
            HttpStatusCode.Conflict,
            "This chiro has no place for its settings, so providers cannot be added.",
        )

/** A provider the owner added, by its id; the built-in one is none. */
private fun own(
    context: OwnerContext,
    id: String?,
): Provider {
    val provider = id?.let { context.providers.find(it) } ?: throw ApiException(HttpStatusCode.NotFound, NO_PROVIDER)
    if (provider.builtIn) {
        throw ApiException(HttpStatusCode.Conflict, "Anthropic's API is built in: it cannot be changed or removed.")
    }
    return provider
}

/** The request as a provider with [id] and [type], or a 400 that says what is wrong with it. */
private fun cleaned(
    r: ProviderRequest,
    id: String,
    type: String,
): Provider {
    val provider =
        Provider(
            id = id,
            name =
                r.name
                    .trim()
                    .replace(Regex("\\s+"), " ")
                    .ifEmpty { id },
            type = type,
            baseUrl =
                r.baseUrl
                    ?.trim()
                    ?.trimEnd('/')
                    ?.ifEmpty { null },
            trust = r.trust,
        )
    val problems = provider.problems()
    if (problems.isNotEmpty()) throw ApiException(HttpStatusCode.BadRequest, problems.joinToString(" "))
    return provider
}

/** What to do for a provider that was just added, when it has no key yet. */
private fun keyHint(
    context: OwnerContext,
    provider: Provider,
): String =
    if (context.providers.key(provider).set) {
        ""
    } else {
        " If it needs a key, set it on this page (or as ${provider.keyVariables.first()} in chiro's environment)."
    }

/** Clears [provider]'s key in the web app, with an audit record and a push; false when it had none there. */
private fun forgetKey(
    context: OwnerContext,
    provider: Provider,
): Boolean {
    val name = provider.keyVariables.first()
    if (name !in context.secretResolver.stored()) return false
    return runCatching { changeSecret(context, name, null) != null }.getOrDefault(false)
}

/** The names of the clients in `clients.yaml` that use each provider: the classifier and the chats. */
private fun usedBy(context: OwnerContext): Map<String, List<String>> {
    val snapshot = context.snapshot()
    val classifier = runCatching { ClassifierClient.of(snapshot) }.getOrNull()
    val users =
        listOfNotNull(classifier?.let { it.provider to it.name }) +
            ChatClient.of(snapshot).map { it.provider to it.name }
    return users.groupBy({ it.first }, { it.second })
}

private fun view(
    context: OwnerContext,
    provider: Provider,
    usedBy: List<String>,
    chats: List<String> = emptyList(),
): ProviderView {
    val key = context.providers.key(provider)
    val local = provider.looksLocal()
    val spent = context.providers.spent(provider)
    return ProviderView(
        id = provider.id,
        name = provider.name,
        type = provider.type,
        baseUrl = provider.address,
        trust = provider.trusted.wire,
        builtIn = provider.builtIn,
        keyVariables = provider.keyVariables,
        keyFrom = key.via,
        key = KeyView.of(key.state),
        needsKey = provider.needsKey,
        unusable = context.providers.keyless(provider)?.let(::sentence),
        warnings =
            listOfNotNull(
                "Its address does not look like your own network, yet it is trusted as local: what a local client may see goes there."
                    .takeIf { provider.trusted == Trust.LOCAL && !local },
                "Its address is plain http outside your own network: what chiro sends, the key included, travels unencrypted."
                    .takeIf { provider.address?.startsWith("http://") == true && !local },
            ),
        usedBy = usedBy,
        chats = chats,
        budgetTokens = provider.budgetTokens,
        inputPrice = provider.inputPrice,
        outputPrice = provider.outputPrice,
        inputTokens = spent.used.inputTokens,
        outputTokens = spent.used.outputTokens,
        calls = spent.used.calls,
        cost = spent.cost,
        resets = spent.resets.toString(),
        exhausted = spent.takeIf { it.exhausted }?.message(),
    )
}
