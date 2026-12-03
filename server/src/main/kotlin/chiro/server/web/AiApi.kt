package chiro.server.web

import chiro.core.ai.ModelCallFailed
import chiro.core.ai.Provider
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
    /** The variables its key may come from (each also as `NAME_FILE`). */
    val keyVariables: List<String>,
    /** `NAME` or `NAME_FILE` of the variable that set the key; null while none does. */
    val keyFrom: String? = null,
    /** Whether calls need a key: an OpenAI-compatible address may be a local server that asks for none. */
    val needsKey: Boolean,
    /** Why it cannot be called now, as a sentence; null when it can. */
    val unusable: String? = null,
    /** What to know about its address and trust, each as a sentence. */
    val warnings: List<String> = emptyList(),
    /** The clients in `clients.yaml` that use it, by name. */
    val usedBy: List<String> = emptyList(),
    /** Those of them that are chats: they are as local as this provider. */
    val chats: List<String> = emptyList(),
)

@Serializable
data class AiView(
    val providers: List<ProviderView>,
    /** Whether providers can be added here: only with a place for this server's settings. */
    val editable: Boolean,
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
        val provider = cleaned(r, before.id, before.type)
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
        call.respond(Done(message = "Saved ${provider.name}.$followed"))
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
        call.respond(Done(message = "Removed ${provider.name}."))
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

/** Which variable to set for a provider that was just added, when it has no key yet. */
private fun keyHint(
    context: OwnerContext,
    provider: Provider,
): String =
    if (context.providers.key(provider).set) {
        ""
    } else {
        " If it needs a key, set ${provider.keyVariables.first()} in chiro's environment and restart chiro."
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
    return ProviderView(
        id = provider.id,
        name = provider.name,
        type = provider.type,
        baseUrl = provider.address,
        trust = provider.trusted.wire,
        builtIn = provider.builtIn,
        keyVariables = provider.keyVariables,
        keyFrom = key.via,
        needsKey = provider.needsKey,
        unusable = context.providers.unusable(provider)?.let(::sentence),
        warnings =
            listOfNotNull(
                "Its address does not look like your own network, yet it is trusted as local: what a local client may see goes there."
                    .takeIf { provider.trusted == Trust.LOCAL && !local },
                "Its address is plain http outside your own network: what chiro sends, the key included, travels unencrypted."
                    .takeIf { provider.address?.startsWith("http://") == true && !local },
            ),
        usedBy = usedBy,
        chats = chats,
    )
}
