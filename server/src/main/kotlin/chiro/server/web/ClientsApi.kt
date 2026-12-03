package chiro.server.web

import chiro.core.chat.ChatClient
import chiro.core.classify.ClassifierClient
import chiro.core.clients.ApiClient
import chiro.core.clients.ClientAdmin
import chiro.core.clients.ClientLimits
import chiro.core.clients.Trust
import chiro.core.clients.WriteMode
import chiro.core.journal.JournalEvent
import chiro.core.plan.RestoreFolder
import chiro.core.vault.Location
import io.ktor.http.HttpStatusCode
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import kotlinx.serialization.Serializable

@Serializable
data class TrashItem(
    val doc: DocSummary,
    val trashedAt: String? = null,
    val trashedFrom: String? = null,
    val trashedBy: String? = null,
    /** The first day the daily purge deletes it; null when it cannot tell. */
    val purgeOn: String? = null,
    val held: Boolean,
    /** For a scan OCR replaced: the document whose earlier file this is. */
    val replacedBy: String? = null,
)

/** A deleted folder's note in the trash. */
@Serializable
data class TrashedFolderItem(
    /** The trash entry's id. */
    val entry: String,
    /** The folder it came from. */
    val folder: String,
    /** The tier its note sets; null when it sets none. */
    val tier: String? = null,
    val trashedAt: String? = null,
    val trashedBy: String? = null,
    /** The first day the purge may delete it, once no document from the folder is left in the trash. */
    val purgeOn: String? = null,
    val held: Boolean,
    /** Documents trashed from the folder still in the trash: the note stays while they do. */
    val documents: Int,
)

@Serializable
data class ConfirmRequest(
    val confirm: Boolean = false,
)

@Serializable
data class ClientView(
    val id: String,
    val name: String,
    val trust: String,
    /** The limit as `clients.yaml` says it. */
    val tierLimit: String? = null,
    /**
     * The limit the gate applies: capped at what chiro can serve this trust. None for the cloud
     * classifier, which never passes the gate and sees its classifier view.
     */
    val limit: String? = null,
    /** The highest limit chiro can serve this trust now (redaction needs a PII detector). */
    val maxLimit: String? = null,
    val writeMode: String,
    /** Whether it may add documents to the inbox (`add_to_inbox`). */
    val addToInbox: Boolean = false,
    val created: String? = null,
    val revoked: String? = null,
    /**
     * `classifier` for chiro's own cloud classifier and `chat` for a chat of the Chat page: chiro
     * calls their models itself, so neither connects.
     */
    val kind: String? = null,
    val connects: Boolean,
    /** For the classifier: whether it is on. */
    val active: Boolean? = null,
    /** For the classifier and a chat: the model, and whether its provider can be called now. */
    val model: String? = null,
    val apiKey: Boolean? = null,
    /** The id of the AI provider that runs [model], and that provider's name when it is set up. */
    val provider: String? = null,
    val providerName: String? = null,
    /** Why the provider cannot be called now, as a sentence; null when it can. */
    val providerProblem: String? = null,
)

@Serializable
data class ClientsAnswer(
    val clients: List<ClientView>,
    /** Tiers a client can be given at all: every one but the server-only one. */
    val tiers: List<String>,
    /** Whether a PII detector runs: without one a cloud client sees Open only. */
    val redacts: Boolean,
)

@Serializable
data class NewClientRequest(
    val name: String,
    val trust: String = "cloud",
)

/** A new chat for the Chat page: a model at one of the server's AI providers. */
@Serializable
data class NewChatRequest(
    val name: String,
    val provider: String,
    val model: String,
)

@Serializable
data class NewClient(
    val client: ClientView,
    /** Shown once: chiro keeps only its SHA-256. */
    val token: String,
)

@Serializable
data class LimitRequest(
    val tier: String,
    val confirm: Boolean = false,
)

@Serializable
data class LimitPreview(
    val from: String,
    val to: String,
    val raises: Boolean,
    /** Filed documents between the two limits, by tier: what it would see, or stop seeing. */
    val documents: Map<String, Int>,
)

@Serializable
data class ActiveRequest(
    val active: Boolean,
)

@Serializable
data class ClassifierModelRequest(
    val provider: String,
    val model: String,
)

@Serializable
data class WritesRequest(
    val mode: String,
)

@Serializable
data class InboxSwitchRequest(
    val on: Boolean,
)

/** "3 document(s)", and the deleted folders' notes the purge took with them. */
private fun purgedCount(events: List<JournalEvent>): String {
    val documents = events.count { it.type == JournalEvent.DOCUMENT_PURGED }
    val folders = events.count { it.type == JournalEvent.FOLDER_PURGED }
    return "$documents document(s)" + if (folders > 0) " and the notes of $folders deleted folder(s)" else ""
}

/** The trash and the client registry: what only the owner changes. */
internal fun Route.trashAndClientRoutes(context: OwnerContext) {
    get("/trash") {
        val snapshot = context.snapshot()
        val resolver = context.resolver(snapshot)
        call.respond(
            context.vault.trash().map { e ->
                val meta = e.document.meta
                TrashItem(
                    doc = summary(e.document, resolver),
                    trashedAt = meta.trashedAt?.toString(),
                    trashedFrom = meta.trashedFrom,
                    trashedBy = meta.raw["trashed_by"]?.toString(),
                    purgeOn = e.purgeOn?.toString(),
                    held = e.held,
                    replacedBy = meta.raw["replaced_by"]?.toString(),
                )
            },
        )
    }
    // The notes of deleted folders, which bring a folder back with its settings.
    get("/trash/folders") {
        call.respond(
            context.vault.trashedFolders().map { e ->
                TrashedFolderItem(
                    entry = e.note.entry,
                    folder = e.note.folder,
                    tier = e.note.note.tier,
                    trashedAt = e.note.trashedAt?.toString(),
                    trashedBy = e.note.trashedBy,
                    purgeOn = e.purgeOn?.toString(),
                    held = e.held,
                    documents = e.documents,
                )
            },
        )
    }
    post("/trash/folders/{entry}/restore") {
        val entry = call.parameters["entry"].orEmpty()
        val trashed =
            context.vault
                .trashedFolders()
                .firstOrNull { OwnerContext.ID.matches(entry) && it.note.entry == entry }
                ?: throw ApiException(HttpStatusCode.NotFound, "This folder is not in the trash (any more).")
        val plan =
            proposing { context.vault.propose(listOf(RestoreFolder(trashed.note.folder, entry)), by = "user") }
        call.respond(planView(context, context.snapshot(), plan))
    }
    // What the daily job would purge now.
    post("/trash/purge-due") {
        val purged = context.vault.purgeTrash(by = "user")
        call.respond(Done(message = "Deleted ${purgedCount(purged)} for good."))
    }
    post("/trash/empty") {
        if (!call.receive<ConfirmRequest>().confirm) {
            throw ApiException(
                HttpStatusCode.Conflict,
                "Emptying the trash deletes its documents for good. This needs your confirmation.",
            )
        }
        val purged = context.vault.purgeTrash(by = "user", everything = true)
        call.respond(Done(message = "Deleted ${purgedCount(purged)} for good; held ones stay."))
    }
    post("/trash/{id}/purge") {
        val snapshot = context.snapshot()
        val document = context.document(snapshot, call.parameters["id"].orEmpty())
        if (document.location.zone !=
            Location.Zone.TRASH
        ) {
            throw ApiException(HttpStatusCode.Conflict, "${document.fileName} is not in the trash.")
        }
        if (!call.receive<ConfirmRequest>().confirm) {
            throw ApiException(
                HttpStatusCode.Conflict,
                "This deletes ${document.fileName} for good. This needs your confirmation.",
            )
        }
        val purged = context.vault.purgeTrash(by = "user", only = setOf(document.meta.id!!))
        if (purged.isEmpty()) {
            throw ApiException(
                HttpStatusCode.Conflict,
                "${document.fileName} is held, so it cannot be deleted for good.",
            )
        }
        call.respond(Done(message = "Deleted ${document.fileName} for good."))
    }

    get("/clients") {
        val admin = admin(context)
        val policies = admin.policies()
        call.respond(
            ClientsAnswer(
                admin.list().sortedWith(compareBy({ it.revoked != null }, { it.kind != null }, { it.name })).map {
                    view(it, admin, context)
                },
                policies.tiers.dropLast(1).map { it.id },
                admin.redacts,
            ),
        )
    }
    post("/clients") {
        val r = call.receive<NewClientRequest>()
        val trust =
            when (r.trust) {
                "cloud" -> Trust.CLOUD
                "local" -> Trust.LOCAL
                else -> throw ApiException(HttpStatusCode.BadRequest, "A client runs in the cloud or locally.")
            }
        val name = clientName(r.name, "client")
        val admin = admin(context)
        val created = admin.add(name, trust)
        call.respond(NewClient(view(created.client, admin), created.token))
    }
    // A chat for the Chat page. It is as local as its provider, sees up to the tier before the
    // server-only one (less where chiro cannot serve that), and proposes plans that wait for you.
    post("/clients/chats") {
        val r = call.receive<NewChatRequest>()
        val name = clientName(r.name, "chat")
        val provider = provider(context, r.provider)
        val admin = admin(context)
        val chat = admin.addChat(name, provider.id, modelId(r.model), provider.trusted)
        call.respond(view(chat.client, admin, context))
    }
    post("/clients/{id}/revoke") {
        val admin = admin(context)
        val client = admin.revoke(clientId(call.parameters["id"]))
        call.respond(Done(message = "Revoked ${client.name}: its token stops working with the next request."))
    }
    post("/clients/{id}/limit/preview") {
        val r = call.receive<LimitRequest>()
        val change = admin(context).previewLimit(clientId(call.parameters["id"]), r.tier)
        call.respond(LimitPreview(change.from, change.to, change.raises, change.documents))
    }
    post("/clients/{id}/limit") {
        val r = call.receive<LimitRequest>()
        val admin = admin(context)
        val id = clientId(call.parameters["id"])
        val preview = admin.previewLimit(id, r.tier)
        // Raising a limit shows more documents to a client: you confirm having seen what.
        if (preview.raises && !r.confirm) {
            throw ApiException(
                HttpStatusCode.Conflict,
                "Raising the tier limit shows the client more documents. This needs your confirmation.",
            )
        }
        val change = admin.setLimit(id, r.tier)
        call.respond(Done(message = "${change.client.name} now sees up to ${change.to}."))
    }
    post("/clients/{id}/writes") {
        val mode =
            when (call.receive<WritesRequest>().mode) {
                "none" -> WriteMode.NONE
                "approve" -> WriteMode.APPROVE
                else -> throw ApiException(HttpStatusCode.BadRequest, "A client may propose plans or nothing.")
            }
        val client = admin(context).setWriteMode(clientId(call.parameters["id"]), mode)
        val what = if (mode == WriteMode.NONE) "proposes nothing" else "may propose plans, which wait for you"
        call.respond(Done(message = "${client.name} $what."))
    }
    // Whether a client may add documents to the inbox; off ends its open upload links too.
    post("/clients/{id}/inbox") {
        val on = call.receive<InboxSwitchRequest>().on
        val client = admin(context).setAddToInbox(clientId(call.parameters["id"]), on)
        val what =
            if (on) {
                "may add up to ${chiro.core.gateway.ClientInbox.PER_DAY} documents a day to the inbox, which you file"
            } else {
                "adds nothing to the inbox"
            }
        call.respond(Done(message = "${client.name} $what."))
    }
    // The cloud classifier's switch: what leaves is its classifier view, redacted.
    post("/clients/{id}/active") {
        val active = call.receive<ActiveRequest>().active
        val client = admin(context).setClassifierActive(clientId(call.parameters["id"]), active)
        val what = if (active) "on: new inbox files' names and redacted excerpts go to its model" else "off"
        call.respond(Done(message = "${client.name} is $what."))
    }
    // The model of the cloud classifier or of a chat, at one of the server's AI providers. A chat
    // takes its provider's trust with it: it is as local as where its model runs.
    post("/clients/{id}/model") {
        val r = call.receive<ClassifierModelRequest>()
        val provider = provider(context, r.provider)
        val model = modelId(r.model)
        val admin = admin(context)
        val id = clientId(call.parameters["id"])
        val client =
            if (admin.list().firstOrNull { it.id == id }?.kind == ChatClient.KIND) {
                admin.setChatModel(id, provider.id, model, provider.trusted)
            } else {
                admin.setClassifierModel(id, provider.id, model)
            }
        call.respond(Done(message = "${client.name} now asks $model at ${provider.name}."))
    }
    activityRoutes(context)
}

private fun admin(context: OwnerContext) = ClientAdmin(context.vault, redacts = context.redaction != null)

internal fun clientId(value: String?): String =
    value?.takeIf { OwnerContext.ID.matches(it) }
        ?: throw ApiException(HttpStatusCode.NotFound, "This client is not in clients.yaml (any more).")

/** A client's name as it is kept: one line, single spaces. */
private fun clientName(
    value: String,
    what: String,
): String {
    val name = value.trim().replace(Regex("\\s+"), " ")
    if (name.isEmpty() || name.length > 80 || name.any { it.isISOControl() }) {
        throw ApiException(HttpStatusCode.BadRequest, "A $what needs a name of at most 80 characters.")
    }
    return name
}

private fun provider(
    context: OwnerContext,
    id: String,
) = context.providers.find(id.trim())
    ?: throw ApiException(HttpStatusCode.BadRequest, "\"$id\" is not one of this chiro's AI providers.")

private fun modelId(value: String): String {
    val model = value.trim()
    if (model.isEmpty() || model.length > 120 || model.any { it.isISOControl() || it.isWhitespace() }) {
        throw ApiException(
            HttpStatusCode.BadRequest,
            "A model is named by its id, without spaces, as the provider lists it.",
        )
    }
    return model
}

private fun view(
    client: ApiClient,
    admin: ClientAdmin,
    context: OwnerContext? = null,
): ClientView {
    val policies = admin.policies()
    val snapshot = context?.snapshot()
    val classifier = snapshot?.let { ClassifierClient.of(it) }?.takeIf { it.id == client.id }
    val chat = snapshot?.let { ChatClient.of(it) }?.firstOrNull { it.id == client.id }
    val providerId = classifier?.provider ?: chat?.provider
    val provider = providerId?.let { context?.providers?.find(it) }
    val problem =
        when {
            providerId == null || context == null -> null
            provider == null -> "Its provider \"$providerId\" is not one of this chiro's AI providers."
            else -> context.providers.unusable(provider)?.let { sentence("${provider.name} cannot be called: $it") }
        }
    // The gate serves a chat as the stricter of its entry's trust and its provider's.
    val served = chat?.effective(provider) ?: client
    val gated = client.kind == null || client.kind == ChatClient.KIND
    return ClientView(
        id = client.id,
        name = client.name,
        trust = served.trust.wire,
        tierLimit = client.tierLimit,
        limit = if (gated) served.limit(policies, admin.redacts) else null,
        maxLimit = if (gated) ClientLimits.servable(policies, served.trust, admin.redacts) else null,
        writeMode = served.writeMode.wire,
        addToInbox = client.addToInbox,
        created = client.created,
        revoked = client.revoked,
        kind = client.kind,
        connects = client.connects,
        active = classifier?.active,
        model = classifier?.model ?: chat?.model,
        apiKey = providerId?.let { problem == null },
        provider = providerId,
        providerName = provider?.name,
        providerProblem = problem,
    )
}
