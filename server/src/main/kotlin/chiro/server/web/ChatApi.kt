package chiro.server.web

import chiro.core.ai.AiSettings
import chiro.core.chat.ChatClient
import chiro.core.chat.ChatItem
import chiro.core.chat.Conversation
import chiro.core.clients.WriteMode
import chiro.core.gateway.Reference
import chiro.core.gateway.Referred
import chiro.core.policy.Policies
import chiro.core.util.Ulid
import chiro.core.vault.Location
import chiro.core.vault.VaultSnapshot
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.plugins.origin
import io.ktor.server.request.receive
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondTextWriter
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlin.time.Duration.Companion.seconds

/** A chat of `clients.yaml` as the Chat page offers it. */
@Serializable
data class ChatClientView(
    val id: String,
    val name: String,
    val provider: String,
    val providerName: String,
    val model: String,
    /** The trust the gateway serves it with: never more local than its provider. */
    val trust: String,
    /** The tier it sees up to, as the gate applies it now. */
    val limit: String,
    /** Whether it may propose plans. */
    val proposes: Boolean,
    /** Why it cannot answer now, as a sentence; null when it can. */
    val problem: String? = null,
    /** That reason is its provider's monthly budget, which is used up. */
    val budget: Boolean = false,
)

@Serializable
data class ConversationRef(
    val id: String,
    val title: String,
    val client: String,
    val clientName: String,
    val created: String,
    val updated: String,
    /** Whether it is answering now. */
    val running: Boolean = false,
    /** The tokens its model calls used, going in and coming out. */
    val inputTokens: Long = 0,
    val outputTokens: Long = 0,
    /** What they cost at its provider's prices, as an estimate; null when the provider has none. */
    val cost: Double? = null,
)

@Serializable
data class ChatView(
    val chats: List<ChatClientView>,
    val conversations: List<ConversationRef>,
    /** Days a conversation is kept after it was last written to; 0: until it is removed. */
    val retentionDays: Int,
    /** Whether [retentionDays] can be changed here: only with a place for this server's settings. */
    val editable: Boolean,
)

/**
 * A document or a folder attached to a question, as the owner reads it. Asked for a chat
 * ([ChatAttached]), also what that chat may have of it.
 */
@Serializable
data class AttachedView(
    /** `document` or `folder`. */
    val kind: String,
    /** A document's id, or a folder's path. */
    val target: String,
    /** A document's title; a folder's path is its name. */
    val title: String? = null,
    /** The archive has it no more. */
    val gone: Boolean = false,
    /** What the chat may have of it: `full`, `redacted`, `approval` or `hidden`. */
    val access: String? = null,
    /** For a folder: the documents in and below it, and how many of them the chat sees. */
    val documents: Int? = null,
    val seen: Int? = null,
)

/** Something a conversation shows, with the title of the document a tool call was about, as the owner sees it. */
@Serializable
data class ChatItemView(
    val kind: String,
    val text: String = "",
    /** For a question: what was attached to it. */
    val attached: List<AttachedView> = emptyList(),
    val call: String? = null,
    val tool: String? = null,
    val args: JsonObject? = null,
    val decision: String? = null,
    val doc: String? = null,
    val docTitle: String? = null,
    val results: Int? = null,
    val plan: String? = null,
    val approval: String? = null,
    val note: String? = null,
    /** The turn waits for your decision on [approval] now. */
    val waits: Boolean = false,
)

@Serializable
data class ConversationView(
    val id: String,
    val title: String,
    val client: String,
    val clientName: String,
    val created: String,
    val updated: String,
    val items: List<ChatItemView>,
    val inputTokens: Long,
    val outputTokens: Long,
    /** How many model calls it made. */
    val calls: Int,
    /** What its tokens cost at its provider's prices, as an estimate; null when the provider has none. */
    val cost: Double? = null,
    val running: Boolean,
    /** Its chat as it is now; null once that was removed. */
    val chat: ChatClientView? = null,
    /** Why it takes no further message, as a sentence; null when it does. */
    val closed: String? = null,
)

@Serializable
data class NewConversation(
    val client: String,
)

@Serializable
data class ChatMessageRequest(
    val text: String,
    /** The documents and folders the question points at. */
    val attached: List<Reference> = emptyList(),
)

/** What is about to be attached to a question for the chat [client]. */
@Serializable
data class ChatAttached(
    val client: String,
    val attached: List<Reference>,
)

@Serializable
data class ChatRetention(
    val days: Int,
)

@Serializable
data class ChatSkip(
    /** The approval request the turn waits for. */
    val approval: String,
)

/** A turn's event as the page gets it: the item with its document's title. */
@Serializable
data class ChatEventView(
    val n: Int,
    val type: String,
    val text: String? = null,
    val item: ChatItemView? = null,
    val status: String? = null,
)

private const val NO_CHAT = "This chiro has no chat."
private const val NO_CONVERSATION = "This conversation does not exist (any more)."

/** The longest question one message may hold. */
private const val MAX_MESSAGE = 20_000

/** The most documents and folders one question points at. */
private const val MAX_ATTACHED = 8

/** The longest folder path a question points at. */
private const val MAX_FOLDER = 1_000

private val EVENTS = Json { encodeDefaults = false }

/** How long a turn's event stream stays silent before it sends a sign of life. */
private val HEARTBEAT = 15.seconds

internal fun Route.chatRoutes(context: OwnerContext) {
    get("/chat") {
        val turns = turns(context)
        val snapshot = context.snapshot()
        val policies = context.policies(snapshot)
        val busy = turns.busy()
        call.noStore()
        call.respond(
            ChatView(
                chats = turns.chats().map { (chat, problem) -> chatView(context, policies, chat, problem) },
                conversations = turns.conversations.all().map { ref(context, it, it.id in busy) },
                retentionDays = context.aiSettings?.get()?.chatRetentionDays ?: AiSettings.CHAT_RETENTION_DAYS,
                editable = context.aiSettings != null,
            ),
        )
    }
    post("/chat/retention") {
        val days = call.receive<ChatRetention>().days
        val store =
            context.aiSettings
                ?: throw ApiException(HttpStatusCode.Conflict, "This chiro has no place for its settings.")
        if (days !in 0..AiSettings.MAX_CHAT_RETENTION_DAYS) {
            throw ApiException(
                HttpStatusCode.BadRequest,
                "Conversations are kept 1 to ${AiSettings.MAX_CHAT_RETENTION_DAYS} days, or with 0 until you remove them.",
            )
        }
        store.save(store.get().copy(chatRetentionDays = days))
        // What is older than the new time goes now, not with the next daily clean-up.
        val turns = turns(context)
        val gone = turns.conversations.prune(days, turns.busy())
        call.respond(
            Done(
                message =
                    if (days == 0) {
                        "Conversations are kept until you remove them."
                    } else {
                        "Conversations are kept $days day(s) after their last message." +
                            if (gone > 0) " $gone older one(s) were removed." else ""
                    },
            ),
        )
    }
    post("/chat/conversations") {
        val turns = turns(context)
        val ready = turns.ready(call.receive<NewConversation>().client)
        val created =
            turns.conversations.create(ready.chat.id, ready.chat.name, ready.provider.id, ready.client.trust.wire)
        call.respond(view(context, turns, created))
    }
    post("/chat/conversations/remove-all") {
        val turns = turns(context)
        turns.conversations.all().forEach { turns.forget(it.id) }
        val gone = turns.conversations.removeAll()
        call.respond(Done(message = "Removed $gone conversation(s)."))
    }
    get("/chat/conversations/{id}") {
        val turns = turns(context)
        val conversation = conversation(turns, call)
        call.noStore()
        call.respond(view(context, turns, conversation))
    }
    post("/chat/conversations/{id}/messages") {
        val turns = turns(context)
        val conversation = conversation(turns, call)
        val message = call.receive<ChatMessageRequest>()
        val text = message.text.trim()
        if (text.isEmpty()) throw ApiException(HttpStatusCode.BadRequest, "Write a question first.")
        if (text.length > MAX_MESSAGE) {
            throw ApiException(HttpStatusCode.BadRequest, "A message holds at most $MAX_MESSAGE characters.")
        }
        turns.start(conversation, text, address(context, call), references(message.attached))
        call.respond(HttpStatusCode.Accepted, Done())
    }
    // What a chat may have of what is about to be attached to a question: each chip says so before
    // anything is sent. A read, yet a POST: a folder's path stays out of the address.
    post("/chat/attached") {
        val turns = turns(context)
        val asked = call.receive<ChatAttached>()
        val seen =
            turns.seen(asked.client, references(asked.attached))
                ?: throw ApiException(HttpStatusCode.NotFound, "This chat is not set up (any more).")
        val snapshot = context.snapshot()
        call.noStore()
        call.respond(seen.map { attached(snapshot, it.reference, it) })
    }
    post("/chat/conversations/{id}/stop") {
        val turns = turns(context)
        val conversation = conversation(turns, call)
        call.respond(Done(message = if (turns.stop(conversation.id)) "Stopping." else "It is not answering."))
    }
    // "Not now" on a request the turn waits for: it goes on, and the request stays on Approvals.
    post("/chat/conversations/{id}/skip") {
        val turns = turns(context)
        val conversation = conversation(turns, call)
        val went = turns.skip(conversation.id, call.receive<ChatSkip>().approval)
        call.respond(Done(message = if (went) "It goes on without that document." else "It is not answering."))
    }
    post("/chat/conversations/{id}/remove") {
        val turns = turns(context)
        val conversation = conversation(turns, call)
        turns.forget(conversation.id)
        turns.conversations.remove(conversation.id)
        call.respond(Done(message = "Removed the conversation."))
    }
    // The running turn as server-sent events, from the event after `after` (or the browser's
    // Last-Event-ID, when its connection dropped): the page shows the answer as it comes in. It
    // ends with the turn's `done`, or at once with one when nothing runs.
    get("/chat/conversations/{id}/events") {
        val turns = turns(context)
        val conversation = conversation(turns, call)
        var seen =
            (call.request.headers["Last-Event-ID"] ?: call.request.queryParameters["after"])
                ?.toIntOrNull()
                ?.coerceAtLeast(0) ?: 0
        val turn = turns.running(conversation.id)
        val snapshot = context.snapshot()
        call.noStore()
        // A proxy in front must not hold the stream back.
        call.response.header("X-Accel-Buffering", "no")
        call.respondTextWriter(ContentType.Text.EventStream) {
            fun send(event: ChatEventView) {
                write("id: ${event.n}\ndata: ${EVENTS.encodeToString(ChatEventView.serializer(), event)}\n\n")
                flush()
            }
            if (turn == null) {
                send(ChatEventView(seen + 1, ChatEvent.DONE, status = "done"))
                return@respondTextWriter
            }
            while (true) {
                val next = turn.after(seen)
                for (event in next) {
                    send(
                        ChatEventView(
                            event.n,
                            event.type,
                            event.text,
                            event.item?.let { item(snapshot, it) },
                            event.status,
                        ),
                    )
                    seen = event.n
                    if (event.type == ChatEvent.DONE) return@respondTextWriter
                }
                // A comment line when nothing came for a while: a proxy in front, or a phone's
                // network, ends a stream that stays silent while a model thinks.
                if (withTimeoutOrNull(HEARTBEAT) { turn.await(seen) } == null) {
                    write(": waiting\n\n")
                    flush()
                }
            }
        }
    }
}

private fun turns(context: OwnerContext): ChatTurns =
    context.chat ?: throw ApiException(HttpStatusCode.NotFound, NO_CHAT)

private fun conversation(
    turns: ChatTurns,
    call: ApplicationCall,
): Conversation =
    call.parameters["id"]?.let { turns.conversations.get(it) }
        ?: throw ApiException(HttpStatusCode.NotFound, NO_CONVERSATION)

/**
 * What a question may point at, tidied: at most [MAX_ATTACHED] documents by their ids and folders
 * by their paths, each once.
 */
private fun references(given: List<Reference>): List<Reference> {
    if (given.size > MAX_ATTACHED) {
        throw ApiException(
            HttpStatusCode.BadRequest,
            "A message carries at most $MAX_ATTACHED documents and folders.",
        )
    }
    return given
        .map { reference ->
            val target =
                when (reference.kind) {
                    Reference.DOCUMENT ->
                        reference.target
                            .trim()
                            .uppercase()
                            .takeIf { Ulid.PATTERN.matches(it) }
                    Reference.FOLDER ->
                        reference.target
                            .trim()
                            .trim('/')
                            .takeIf { it.isNotEmpty() && it.length <= MAX_FOLDER && it.none(Char::isISOControl) }
                    else -> null
                } ?: throw ApiException(
                    HttpStatusCode.BadRequest,
                    "Only a document or a folder of the archive can be attached.",
                )
            Reference(reference.kind, target)
        }.distinct()
}

/**
 * [reference] as the owner reads it, who may read every title and every folder's name; with
 * [referred], also what a chat may have of it.
 */
private fun attached(
    snapshot: VaultSnapshot,
    reference: Reference,
    referred: Referred? = null,
): AttachedView =
    if (reference.kind == Reference.FOLDER) {
        val below =
            snapshot.documents.filter {
                it.location.zone == Location.Zone.VAULT &&
                    (it.location.folder == reference.target || it.location.folder.startsWith("${reference.target}/"))
            }
        AttachedView(
            kind = reference.kind,
            target = reference.target,
            gone = below.isEmpty() && reference.target !in snapshot.folderNotes,
            access = referred?.access,
            documents = referred?.let { below.size },
            seen = referred?.let { it.documents ?: 0 },
        )
    } else {
        // The filed one first, if a copy sits in the trash.
        val document =
            snapshot.documents
                .filter { it.meta.id == reference.target }
                .minByOrNull { if (it.location.zone == Location.Zone.VAULT) 0 else 1 }
        AttachedView(
            kind = reference.kind,
            target = reference.target,
            title = document?.let { it.meta.title ?: it.fileName.substringBeforeLast('.') },
            gone = document == null,
            access = referred?.access,
        )
    }

/** Where the page reached chiro, for the links an answer gives when no public address is set. */
private fun address(
    context: OwnerContext,
    call: ApplicationCall,
): String? {
    if (context.publicUrl != null) return null
    val origin = call.request.origin
    val port = origin.serverPort
    val default = (origin.scheme == "https" && port == 443) || (origin.scheme == "http" && port == 80)
    return "${origin.scheme}://${origin.serverHost}" + if (default) "" else ":$port"
}

private fun ref(
    context: OwnerContext,
    conversation: Conversation,
    running: Boolean,
) = ConversationRef(
    id = conversation.id,
    title = conversation.title,
    client = conversation.client,
    clientName = conversation.clientName,
    created = conversation.created,
    updated = conversation.updated,
    running = running,
    inputTokens = conversation.inputTokens,
    outputTokens = conversation.outputTokens,
    cost = cost(context, conversation),
)

/**
 * What [conversation]'s tokens cost at the prices its provider has now: an estimate, and null
 * when that provider has no prices or is gone.
 */
private fun cost(
    context: OwnerContext,
    conversation: Conversation,
): Double? =
    conversation.provider
        ?.let { context.providers.find(it) }
        ?.estimate(conversation.inputTokens, conversation.outputTokens)

private fun chatView(
    context: OwnerContext,
    policies: Policies,
    chat: ChatClient,
    problem: String?,
): ChatClientView {
    val provider = context.providers.find(chat.provider)
    val client = chat.effective(provider)
    return ChatClientView(
        id = chat.id,
        name = chat.name,
        provider = chat.provider,
        providerName = provider?.name ?: chat.provider,
        model = chat.model,
        trust = client.trust.wire,
        limit = client.limit(policies, context.redaction != null),
        proposes = client.writeMode != WriteMode.NONE,
        problem = problem?.let(::sentence),
        budget = problem != null && context.chat?.spentUp(chat) == true,
    )
}

private fun view(
    context: OwnerContext,
    turns: ChatTurns,
    conversation: Conversation,
): ConversationView {
    val snapshot = context.snapshot()
    val running = turns.running(conversation.id) != null
    return view(snapshot, conversation, running).copy(
        cost = cost(context, conversation),
        chat =
            turns
                .chats()
                .firstOrNull { it.first.id == conversation.client }
                ?.let { (chat, problem) -> chatView(context, context.policies(snapshot), chat, problem) },
        // While it answers, the page offers Stop, not another message.
        closed = if (running) null else turns.closed(conversation)?.let(::sentence),
    )
}

private fun view(
    snapshot: VaultSnapshot,
    conversation: Conversation,
    running: Boolean,
) = ConversationView(
    id = conversation.id,
    title = conversation.title,
    client = conversation.client,
    clientName = conversation.clientName,
    created = conversation.created,
    updated = conversation.updated,
    items = conversation.items.map { item(snapshot, it) },
    inputTokens = conversation.inputTokens,
    outputTokens = conversation.outputTokens,
    calls = conversation.calls,
    running = running,
)

/**
 * [item] for the page, with its document's title as the owner sees it: the owner may read every
 * title, whatever the chat's model was given.
 */
private fun item(
    snapshot: VaultSnapshot,
    item: ChatItem,
): ChatItemView =
    ChatItemView(
        kind = item.kind,
        text = item.text,
        attached = item.attached.map { attached(snapshot, it) },
        call = item.call,
        tool = item.tool,
        args = item.args,
        decision = item.decision,
        doc = item.doc,
        docTitle =
            item.doc?.let { id ->
                snapshot.documents
                    .firstOrNull { it.meta.id == id }
                    ?.let { it.meta.title ?: it.fileName.substringBeforeLast('.') }
            },
        results = item.results,
        plan = item.plan,
        approval = item.approval,
        note = item.note,
        waits = item.waits,
    )
