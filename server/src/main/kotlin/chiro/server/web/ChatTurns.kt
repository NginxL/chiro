package chiro.server.web

import chiro.core.ai.AiSettings
import chiro.core.ai.ChatModel
import chiro.core.ai.Provider
import chiro.core.ai.Providers
import chiro.core.approval.ApprovalRequest
import chiro.core.approval.Approvals
import chiro.core.chat.ApprovalWait
import chiro.core.chat.ChatAgent
import chiro.core.chat.ChatClient
import chiro.core.chat.ChatItem
import chiro.core.chat.Conversation
import chiro.core.chat.Conversations
import chiro.core.chat.TurnListener
import chiro.core.chat.TurnResult
import chiro.core.clients.ApiClient
import chiro.core.gateway.Reference
import chiro.core.gateway.Referred
import chiro.core.service.VaultService
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.serialization.Serializable
import org.slf4j.LoggerFactory
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** One thing a running turn tells the page that watches it. */
@Serializable
data class ChatEvent(
    /** Its number within the turn, from 1: a page that lost its connection asks for what came after. */
    val n: Int,
    /** [DELTA], [ITEM] or [DONE]. */
    val type: String,
    /** For [DELTA]: a piece of the answer's text. */
    val text: String? = null,
    /** For [ITEM]: something to show; a tool call comes twice, running and decided. */
    val item: ChatItem? = null,
    /** For [DONE]: how the turn ended (`done`, `stopped`, `failed`, `limit`). The conversation is saved by then. */
    val status: String? = null,
) {
    companion object {
        const val DELTA = "delta"
        const val ITEM = "item"
        const val DONE = "done"
    }
}

/** A turn that runs, or just ran, in a conversation: what it told so far, for every page that watches. */
class RunningTurn(
    val conversation: String,
) {
    private val events = ArrayList<ChatEvent>()
    private val count = AtomicInteger()

    /** Rises with every event, so a watcher can wait for the next. */
    private val version = MutableStateFlow(0)

    @Volatile
    var stop = false

    @Volatile
    var done = false
        private set

    /** The approval requests you said "not now" to: the turn goes on without them. */
    private val skipped = ConcurrentHashMap.newKeySet<String>()

    fun skip(approval: String) {
        skipped += approval
    }

    fun skips(approval: String): Boolean = approval in skipped

    internal fun emit(
        type: String,
        text: String? = null,
        item: ChatItem? = null,
        status: String? = null,
    ) {
        synchronized(events) {
            events += ChatEvent(count.incrementAndGet(), type, text, item, status)
            if (type == ChatEvent.DONE) done = true
        }
        version.value = count.get()
    }

    /** The events after number [n]. */
    fun after(n: Int): List<ChatEvent> = synchronized(events) { events.filter { it.n > n } }

    /** Waits until there is an event after number [n]. */
    suspend fun await(n: Int) {
        version.first { it > n }
    }
}

/** A chat as it can run now: its entry, its provider and the client the gateway serves it as. */
class ReadyChat(
    val chat: ChatClient,
    val provider: Provider,
    val client: ApiClient,
)

/**
 * The Chat page's turns: each runs on a thread of its own, apart from the request that started
 * it, so it goes on when the page reloads or the phone's screen goes dark, and the page picks it
 * up again from its events. One turn at a time per conversation.
 */
class ChatTurns(
    private val vault: VaultService,
    private val providers: Providers,
    val conversations: Conversations,
    private val agent: ChatAgent,
    /** Days a conversation is kept after it was last written to, as the owner set them. */
    private val retention: () -> Int = { AiSettings.CHAT_RETENTION_DAYS },
    /** The model of a chat; tests give their own. */
    private val model: (Provider, String) -> ChatModel = providers::chatModel,
    /** The requests that wait for you: a turn that causes one waits for your decision in the conversation. */
    private val approvals: Approvals? = null,
    /** How long a turn waits for that decision before it goes on without the document. */
    private val patience: Duration = Duration.ofMinutes(10),
) : AutoCloseable {
    private val turns = ConcurrentHashMap<String, RunningTurn>()
    private val threads =
        Executors.newCachedThreadPool { run -> Thread(run, "chiro-chat").apply { isDaemon = true } }

    /** Removes the conversations whose time is up: a minute after the start, then once a day. */
    private val cleaner =
        Executors
            .newSingleThreadScheduledExecutor { run ->
                Thread(run, "chiro-chat-clean").apply { isDaemon = true }
            }.also {
                it.scheduleWithFixedDelay(::clean, 1, 24 * 60, TimeUnit.MINUTES)
            }

    private fun clean() {
        try {
            val days = retention()
            val gone = conversations.prune(days, busy())
            if (gone > 0) log.info("Chat: removed {} conversation(s) last written to over {} day(s) ago", gone, days)
        } catch (e: Exception) {
            log.warn("Chat: old conversations could not be removed: {}", e.message)
        }
    }

    /** The chats in `clients.yaml`, each with why it cannot answer now, if so. */
    fun chats(): List<Pair<ChatClient, String?>> =
        vault.snapshot?.let { ChatClient.of(it) }.orEmpty().map { chat ->
            val provider = providers.find(chat.provider)
            chat to
                when {
                    provider == null -> "its provider \"${chat.provider}\" is not set up"
                    else -> providers.keyless(provider) ?: providers.exhausted(provider)?.message()
                }
        }

    /** Whether [chat] cannot answer because its provider's monthly budget is used up, and nothing else is missing. */
    fun spentUp(chat: ChatClient): Boolean =
        providers.find(chat.provider)?.let { providers.keyless(it) == null && providers.exhausted(it) != null } ?: false

    /** The chat [id] ready to answer, or an [ApiException] that says why it cannot. */
    fun ready(id: String): ReadyChat {
        val chat =
            vault.snapshot
                ?.let { ChatClient.of(it) }
                .orEmpty()
                .firstOrNull { it.id == id }
                ?: throw ApiException(
                    io.ktor.http.HttpStatusCode.Conflict,
                    "This chat is not set up (any more), so it answers no more. Clients says which chats are.",
                )
        val provider =
            providers.find(chat.provider)
                ?: throw ApiException(
                    io.ktor.http.HttpStatusCode.Conflict,
                    "${chat.name} cannot answer: its provider \"${chat.provider}\" is not set up (AI providers).",
                )
        providers.keyless(provider)?.let {
            throw ApiException(io.ktor.http.HttpStatusCode.Conflict, "${chat.name} cannot answer: $it.")
        }
        // No new call starts once the month's budget is used up: said before a question is taken.
        providers.exhausted(provider)?.let { throw ApiException(io.ktor.http.HttpStatusCode.Conflict, it.message()) }
        return ReadyChat(chat, provider, chat.effective(provider))
    }

    /**
     * Why [conversation] takes no further message, as a sentence, or null when it does: its chat is
     * gone or cannot answer, or has another provider or trust than the conversation began with.
     */
    fun closed(conversation: Conversation): String? =
        try {
            val ready = ready(conversation.client)
            if (conversation.mayGoTo(ready.provider.id, ready.client.trust.wire)) null else moved(ready)
        } catch (e: ApiException) {
            e.message
        }

    private fun moved(ready: ReadyChat): String =
        "${ready.chat.name} has another provider or trust than when this conversation began, and what it read then " +
            "is not sent on. Start a new conversation."

    /**
     * What the chat [id] may have of each of [attached] now, in their order, whether or not it can
     * answer now; null when there is no such chat. For the page, before a question is sent.
     */
    fun seen(
        id: String,
        attached: List<Reference>,
    ): List<Referred>? {
        val chat =
            vault.snapshot
                ?.let { ChatClient.of(it) }
                .orEmpty()
                .firstOrNull { it.id == id } ?: return null
        return agent.seen(chat.effective(providers.find(chat.provider)), attached)
    }

    /** The turn running in [conversation], or null. */
    fun running(conversation: String): RunningTurn? = turns[conversation]?.takeUnless { it.done }

    /** The conversations a turn runs in. */
    fun busy(): Set<String> =
        turns.values
            .filterNot { it.done }
            .map { it.conversation }
            .toSet()

    /**
     * Starts a turn that answers [text] in [conversation]. Refused while one runs in it. [address]
     * is where the page reached chiro, for the links an answer gives. [attached] are the documents
     * and folders the question points at.
     */
    fun start(
        conversation: Conversation,
        text: String,
        address: String?,
        attached: List<Reference> = emptyList(),
    ): RunningTurn {
        val ready = ready(conversation.client)
        // What the gateway released into a conversation was released for one provider and one
        // trust: it is not sent on to another, least of all a local model's reading to a cloud one.
        if (!conversation.mayGoTo(ready.provider.id, ready.client.trust.wire)) {
            throw ApiException(io.ktor.http.HttpStatusCode.Conflict, moved(ready))
        }
        val turn = RunningTurn(conversation.id)
        val before = turns.putIfAbsent(conversation.id, turn)
        if (before != null && !before.done) {
            throw ApiException(
                io.ktor.http.HttpStatusCode.Conflict,
                "This conversation is still answering. Stop it first.",
            )
        }
        if (before != null) turns[conversation.id] = turn
        // A conversation is held with the provider and the trust of its first question. Its title
        // is there at once, so it shows in the list while it answers.
        val held =
            conversation.copy(
                title = conversation.title.ifEmpty { Conversations.title(text) },
                provider = ready.provider.id,
                trust = ready.client.trust.wire,
            )
        val titled = if (held != conversation) conversations.save(held) else conversation
        threads.execute { run(turn, titled, ready, text, address, attached) }
        return turn
    }

    private fun run(
        turn: RunningTurn,
        conversation: Conversation,
        ready: ReadyChat,
        text: String,
        address: String?,
        attached: List<Reference>,
    ) {
        val result =
            try {
                model(ready.provider, ready.chat.model).use { model ->
                    agent.turn(
                        ready.chat,
                        ready.client,
                        model,
                        conversation.messages,
                        text,
                        listener =
                            object : TurnListener {
                                override fun text(delta: String) = turn.emit(ChatEvent.DELTA, text = delta)

                                override fun item(item: ChatItem) = turn.emit(ChatEvent.ITEM, item = item)
                            },
                        stopped = { turn.stop },
                        address = address,
                        wait = waiter(turn),
                        attached = attached,
                    )
                }
            } catch (e: Exception) {
                log.error("Chat: a turn of {} failed", ready.chat.name, e)
                val note =
                    ChatItem(
                        ChatItem.NOTE,
                        text = "chiro could not finish this answer. Its log says why.",
                        note = ChatItem.FAILED,
                    )
                turn.emit(ChatEvent.ITEM, item = note)
                val asked = ChatItem(ChatItem.USER, text = text, attached = attached)
                TurnResult(listOf(asked, note), emptyList(), 0, 0, 0, ChatItem.FAILED)
            }
        try {
            // Read again: it may have been removed while the turn ran, and then stays removed.
            conversations.get(conversation.id)?.let { now ->
                conversations.save(
                    now.copy(
                        items = now.items + result.items,
                        messages = now.messages + result.messages,
                        inputTokens = now.inputTokens + result.inputTokens,
                        outputTokens = now.outputTokens + result.outputTokens,
                        calls = now.calls + result.calls,
                    ),
                )
            }
        } catch (e: Exception) {
            log.error("Chat: the conversation {} could not be saved", conversation.id, e)
        } finally {
            turn.emit(ChatEvent.DONE, status = result.status)
            // A page that watches holds the turn and reads it to its end; one that comes later
            // finds none, and reads the saved conversation.
            turns.remove(conversation.id, turn)
        }
    }

    /**
     * Waits for your decision on a request [turn] caused, looking every [POLL] milliseconds: you
     * decide it on the Chat page or on Approvals, and either way the store says so. It ends
     * undecided when you say "not now", the turn is stopped, [patience] is over, or the request is
     * gone.
     */
    private fun waiter(turn: RunningTurn): ApprovalWait? {
        val requests = approvals ?: return null
        return ApprovalWait { approval, stopped ->
            val until = System.nanoTime() + patience.toNanos()
            var decided: Boolean? = null
            while (decided == null) {
                decided =
                    when {
                        stopped() || turn.skips(approval) -> false
                        else ->
                            when (requests.get(approval)?.status) {
                                ApprovalRequest.PENDING -> if (System.nanoTime() >= until) false else null
                                ApprovalRequest.APPROVED, ApprovalRequest.DENIED -> true
                                else -> false
                            }
                    }
                if (decided == null) {
                    try {
                        Thread.sleep(POLL)
                    } catch (_: InterruptedException) {
                        // chiro is shutting down: the turn ends as a stopped one does.
                        Thread.currentThread().interrupt()
                        decided = false
                    }
                }
            }
            decided
        }
    }

    /**
     * Lets the turn running in [conversation] go on without the decision on [approval]: the model
     * is told that the request waits, as a client that connects would be.
     */
    fun skip(
        conversation: String,
        approval: String,
    ): Boolean = running(conversation)?.also { it.skip(approval) } != null

    /** Stops the turn running in [conversation], if one does: it ends with what it has. */
    fun stop(conversation: String): Boolean = running(conversation)?.also { it.stop = true } != null

    /** Forgets [conversation]'s turn, stopping it if it runs: for a conversation that is removed. */
    fun forget(conversation: String) {
        turns.remove(conversation)?.stop = true
    }

    override fun close() {
        turns.values.forEach { it.stop = true }
        cleaner.shutdownNow()
        threads.shutdownNow()
    }

    private companion object {
        val log = LoggerFactory.getLogger("chiro.chat")!!

        /** Milliseconds between two looks at a request a turn waits for. */
        const val POLL = 250L
    }
}
