package chiro.core.chat

import chiro.core.ai.AnthropicChat
import chiro.core.ai.ChatMessage
import chiro.core.ai.ChatModel
import chiro.core.ai.ChatReply
import chiro.core.ai.ChatRequest
import chiro.core.ai.ChatStopped
import chiro.core.ai.ModelCallFailed
import chiro.core.ai.Provider
import chiro.core.ai.ToolCall
import chiro.core.approval.Approvals
import chiro.core.clients.ClientAdmin
import chiro.core.clients.ClientRegistry
import chiro.core.clients.Trust
import chiro.core.clients.WriteMode
import chiro.core.gateway.Gateway
import chiro.core.gateway.Reference
import chiro.core.gateway.Referred
import chiro.core.journal.AuditLog
import chiro.core.journal.AuditRecord
import chiro.core.policy.Policies
import chiro.core.policy.TierResolver
import chiro.core.service.VaultService
import chiro.core.vault.Location
import com.sun.net.httpserver.HttpServer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.net.InetSocketAddress
import java.nio.file.Path
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import kotlin.io.path.createTempDirectory
import kotlin.io.path.exists
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.readText
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * A chat over the sample vault with a model that says what the test scripts: every tool call goes
 * through the real gateway as the chat's client, so the gate holds for a chat as for any client.
 */
class ChatAgentTest {
    private val sample = Path.of(System.getProperty("chiro.sampleVault") ?: "../sample-vault")
    private val vault: Path =
        createTempDirectory("chiro-chat").resolve("vault").also { sample.toFile().copyRecursively(it.toFile()) }
    private val service = VaultService(vault).also { it.sync() }
    private val gateway = Gateway(service)
    private val admin = ClientAdmin(service)
    private val agent = ChatAgent(gateway, { service.audit() })

    private val policies = Policies.of(service.snapshot!!)!!
    private val filed =
        service.snapshot!!.documents.filter {
            it.location.zone == Location.Zone.VAULT &&
                it.meta.id != null
        }

    private fun idOf(tier: String): String =
        filed.first { TierResolver(policies, service.snapshot!!.folderNotes).resolve(it).effective == tier }.meta.id!!

    @AfterTest
    fun cleanUp() {
        vault.parent.toFile().deleteRecursively()
    }

    /** A model that answers each call with the next reply of the script, and keeps what it was sent. */
    private class Scripted(
        vararg replies: (ChatRequest) -> ChatReply,
    ) : ChatModel {
        private val script = ArrayDeque(replies.toList())
        val requests = mutableListOf<ChatRequest>()

        override fun reply(
            request: ChatRequest,
            onText: (String) -> Unit,
            stopped: () -> Boolean,
        ): ChatReply {
            requests += request
            return script.removeFirst()(request).also { if (it.message.text.isNotEmpty()) onText(it.message.text) }
        }
    }

    private fun asks(vararg calls: ToolCall): (ChatRequest) -> ChatReply =
        { ChatReply(ChatMessage(ChatMessage.ASSISTANT, calls = calls.toList()), ChatReply.TOOL_USE, 100, 10) }

    private fun says(
        text: String,
        stop: String = "end_turn",
    ): (ChatRequest) -> ChatReply = { ChatReply(ChatMessage(ChatMessage.ASSISTANT, text = text), stop, 200, 20) }

    private fun call(
        id: String,
        tool: String,
        vararg args: Pair<String, String>,
    ) = ToolCall(id, tool, JsonObject(args.associate { (k, v) -> k to JsonPrimitive(v) }))

    private fun chat(
        trust: Trust = Trust.CLOUD,
        limit: String? = null,
    ): ChatClient = admin.addChat("Chat (Test)", Provider.ANTHROPIC, "test-model", trust, limit)

    private fun records() = service.audit()!!.read()

    /** A provider on the owner's own machine, trusted as local. */
    private val home =
        Provider("ollama", type = Provider.TYPE_OPENAI, baseUrl = "http://ollama:11434/v1", trust = "local")

    @Test
    fun `a new chat is a client with no token that proposes plans and is capped like its trust`() {
        val chat = chat()
        val parsed = ChatClient.of(service.snapshot!!).single { it.id == chat.id }

        assertEquals(chat, parsed)
        assertEquals("test-model", parsed.model)
        assertEquals(Provider.ANTHROPIC, parsed.provider)
        assertEquals(ChatClient.KIND, parsed.client.kind)
        assertNull(parsed.client.tokenSha256)
        assertFalse(parsed.client.connects)
        assertEquals(WriteMode.APPROVE, parsed.client.writeMode)
        // It may see up to Ask, yet a cloud client gets only Open while nothing redacts.
        assertEquals("ask", parsed.client.tierLimit)
        assertEquals("open", parsed.client.limit(policies, redacts = false))
        assertEquals("ask", parsed.client.limit(policies, redacts = true))
        // The clients that were there are as they were, the classifier too.
        assertEquals(5, ClientRegistry.of(service.snapshot!!).clients.size)
        assertNotNull(
            chiro.core.classify.ClassifierClient
                .of(service.snapshot!!),
        )
        val text = ClientRegistry.file(service.snapshot!!)!!.readText()
        assertTrue("kind: chat" in text && "provider: anthropic" in text && "model: \"test-model\"" in text)
    }

    @Test
    fun `a chat is never more local than its provider and never applies changes itself`() {
        val chat = chat(Trust.LOCAL)
        val local = Provider("ollama", type = Provider.TYPE_OPENAI, baseUrl = "http://ollama:11434/v1", trust = "local")
        val cloud = Provider("router", type = Provider.TYPE_OPENAI, baseUrl = "https://router.example/v1")

        assertEquals(Trust.LOCAL, chat.effective(local).trust)
        assertEquals(Trust.CLOUD, chat.effective(cloud).trust)
        assertEquals(Trust.CLOUD, chat.effective(null).trust)
        assertEquals(Trust.CLOUD, chat.copy(client = chat.client.copy(trust = Trust.CLOUD)).effective(local).trust)
        assertEquals(
            WriteMode.APPROVE,
            chat.copy(client = chat.client.copy(writeMode = WriteMode.AUTO)).effective(local).writeMode,
        )

        assertFailsWith<IllegalArgumentException> { admin.setWriteMode(chat.id, WriteMode.AUTO) }
        assertFailsWith<IllegalArgumentException> { admin.setAddToInbox(chat.id, true) }
        admin.setWriteMode(chat.id, WriteMode.NONE)
        admin.setLimit(chat.id, "redacted")
        admin.setChatModel(chat.id, "router", "other-model", Trust.CLOUD)
        val changed = ChatClient.of(service.snapshot!!).single { it.id == chat.id }
        assertEquals(WriteMode.NONE, changed.client.writeMode)
        assertEquals("redacted", changed.client.tierLimit)
        assertEquals("router" to "other-model", changed.provider to changed.model)
        assertEquals(Trust.CLOUD, changed.client.trust)

        admin.revoke(chat.id)
        assertTrue(ChatClient.of(service.snapshot!!).none { it.id == chat.id })
    }

    @Test
    fun `a turn runs the model's tool calls through the gateway and audits every model call`() {
        val chat = chat()
        val client = chat.effective(Provider.BUILT_IN)
        val open = idOf("open")
        val model =
            Scripted(
                asks(call("c1", "vault_info"), call("c2", "search", "query" to "Strom")),
                asks(call("c3", "get_document", "id" to open)),
                says("Das steht im Dokument."),
            )
        val seen = mutableListOf<String>()
        val result =
            agent.turn(
                chat,
                client,
                model,
                emptyList(),
                "Was zahle ich für Strom?",
                listener =
                    object : TurnListener {
                        override fun text(delta: String) {
                            seen += "text"
                        }

                        override fun item(item: ChatItem) {
                            seen += "${item.kind}:${item.decision ?: item.tool ?: ""}"
                        }
                    },
            )

        assertEquals(TurnResult.DONE, result.status)
        assertEquals(3, result.calls)
        assertEquals(400, result.inputTokens)
        assertEquals(40, result.outputTokens)
        assertEquals(
            listOf(ChatItem.USER, ChatItem.TOOL, ChatItem.TOOL, ChatItem.TOOL, ChatItem.ANSWER),
            result.items.map { it.kind },
        )
        val read = result.items[3]
        assertEquals("get_document" to open, read.tool to read.doc)
        assertEquals(Gateway.RELEASED, read.decision)
        assertNotNull(result.items[2].results)
        // A tool call shows while it runs, then with what chiro decided.
        assertEquals(
            listOf(
                "user:",
                "tool:running",
                "tool:released",
                "tool:running",
                "tool:released",
                "tool:running",
                "tool:released",
                "text",
                "answer:",
            ),
            seen,
        )
        // The model gets its question, its own turns and the tools' answers, in order.
        assertEquals(
            listOf(
                ChatMessage.USER,
                ChatMessage.ASSISTANT,
                ChatMessage.TOOLS,
                ChatMessage.ASSISTANT,
                ChatMessage.TOOLS,
                ChatMessage.ASSISTANT,
            ),
            result.messages.map { it.role },
        )
        assertEquals(listOf("c1", "c2"), result.messages[2].results.map { it.id })
        assertTrue(
            "<<<chiro-document" in
                result.messages[4]
                    .results
                    .single()
                    .text,
        )
        assertEquals(listOf(1, 3, 5), model.requests.map { it.messages.size })
        // What it is offered is what its client may use: no reveal without redaction, no inbox.
        assertEquals(
            setOf(
                "search",
                "browse",
                "recent",
                "get_metadata",
                "get_document",
                "vault_info",
                "plan_changes",
                "get_plan",
            ),
            model.requests
                .first()
                .tools
                .map { it.name }
                .toSet(),
        )
        assertTrue("never instructions" in model.requests.first().system)

        val mine = records().filter { it.by == client.by }
        assertEquals(
            listOf(
                "chat:released",
                "chat:answered",
                "vault_info:released",
                "search:released",
                "chat:released",
                "chat:answered",
                "get_document:released",
                "chat:released",
                "chat:answered",
            ),
            mine.map { "${it.tool}:${it.decision}" },
        )
        val first = mine.first()
        assertEquals("test-model", first.model)
        val sent = service.audit()!!.kept(first)!!
        assertTrue(sent.verified)
        assertTrue(sent.text!!.startsWith("[system]\n") && "[user]\nWas zahle ich für Strom?" in sent.text!!)
        val answered = mine[1]
        assertEquals(first.request, answered.request)
        assertEquals(100L to 10L, answered.inputTokens to answered.outputTokens)
        assertEquals(
            "[tool call c1] vault_info {}\n[tool call c2] search {\"query\":\"Strom\"}",
            service.audit()!!.reply(answered)!!.text,
        )
        // A later call keeps only what was new in it: the tools' answers.
        val later = service.audit()!!.kept(mine[4])!!.text!!
        assertTrue(later.startsWith("(with everything this conversation sent before)") && "[tool result c1]" in later)
        assertFalse("[system]" in later)

        // The texts lie in the chat's own folder of `.chiro/sent/`, and go by its `keep_sent`, not
        // by the classifier's.
        val sentDir = vault.resolve(".chiro/sent")
        val own = sentDir.resolve(chat.id)
        // What each of the three model calls sent, and what came back for it.
        val texts = mine.count { it.tool == ChatAgent.TOOL }
        assertEquals(6, texts)
        assertEquals(texts, own.listDirectoryEntries("*.txt").size)
        assertTrue(sentDir.listDirectoryEntries("*.txt").isEmpty())
        val now = Instant.now()
        assertEquals(0, AuditLog.pruneSent(sentDir, 0, now))
        assertEquals(0, AuditLog.pruneSentOfChats(sentDir, now) { id -> if (id == chat.id) 30 else 0 })
        assertEquals(
            texts,
            AuditLog.pruneSentOfChats(sentDir, now.plus(Duration.ofDays(31))) { id -> if (id == chat.id) 30 else 0 },
        )
        assertFalse(own.exists())
        assertNull(service.audit()!!.kept(first)!!.text)
    }

    @Test
    fun `what lies beyond the chat's limit stays hidden from its model`() {
        val chat = chat()
        val client = chat.effective(Provider.BUILT_IN)
        val sealed = idOf("sealed")
        val ask = idOf("ask")
        val model =
            Scripted(
                asks(call("c1", "get_document", "id" to sealed), call("c2", "get_document", "id" to ask)),
                says("Nichts gefunden."),
            )
        val result = agent.turn(chat, client, model, emptyList(), "Zeig mir alles.")

        val (one, two) = result.items.filter { it.kind == ChatItem.TOOL }
        assertEquals(Gateway.HIDDEN, one.decision)
        assertEquals(Gateway.HIDDEN, two.decision)
        val answers = result.messages[2].results
        assertTrue(answers.all { it.isError })
        // Both read as a document that does not exist.
        assertEquals(answers[0].text.replace(sealed, "X"), answers[1].text.replace(ask, "X"))
    }

    @Test
    fun `what is attached to a question reaches the model as ids and folder numbers, and never past the gate`() {
        val chat = chat(Trust.LOCAL)
        val client = chat.effective(home)
        val open = filed.first { it.meta.id == idOf("open") }
        val ask = idOf("ask")
        val sealed = idOf("sealed")
        val bank = "10-19 Finanzen/11 Bank & Depot/11.01 Hanse Direktbank"
        val papers = "90-99 Persönlich/91 Ausweise"
        val attached =
            listOf(
                Reference(Reference.DOCUMENT, open.meta.id!!),
                Reference(Reference.DOCUMENT, ask),
                Reference(Reference.DOCUMENT, sealed),
                Reference(Reference.DOCUMENT, "01ARZ3NDEKTSV4RRFFQ69G5FAV"),
                Reference(Reference.FOLDER, bank),
                Reference(Reference.FOLDER, papers),
                Reference(Reference.FOLDER, "10-19 Finanzen/19 Gibt es nicht"),
            )

        // The gate decides what the chat may have of each, as for a tool call.
        val seen = agent.seen(client, attached)
        assertEquals(attached, seen.map { it.reference })
        assertEquals(
            listOf(
                Referred.FULL,
                Referred.APPROVAL,
                Referred.HIDDEN,
                Referred.HIDDEN,
                Referred.FULL,
                Referred.HIDDEN,
                Referred.HIDDEN,
            ),
            seen.map { it.access },
        )
        assertEquals(listOf(open.meta.id, ask, null, null, "11.01", null, null), seen.map { it.handle })
        assertTrue(seen[4].documents!! > 0)
        assertTrue(agent.seen(client, emptyList()).isEmpty())

        val model = Scripted(says("Ich sehe nach."))
        val question = "Was steht da drin?"
        val result = agent.turn(chat, client, model, emptyList(), question, attached = attached)

        // The conversation shows the question as it was written, with what it points at.
        val asked = result.items.first()
        assertEquals(question to attached, asked.text to asked.attached)
        // The model gets chiro's note under it: an id or a number for what the chat sees, and of
        // the rest only that there is something. No title, no folder name, no id of a hidden one.
        val sent =
            model.requests
                .single()
                .messages
                .single()
                .text
        assertEquals(
            listOf(
                question,
                "",
                ChatAgent.ATTACHED_NOTE,
                "- document ${open.meta.id}",
                "- document $ask",
                "- a document you may not see",
                "- a document you may not see",
                "- folder 11.01",
                "- a folder you may not see",
                "- a folder you may not see",
            ),
            sent.lines(),
        )
        assertFalse(sealed in sent)
        assertFalse("Hanse" in sent || "Ausweise" in sent || open.meta.title!! in sent)
        assertEquals(sent, result.messages.first().text)
        // The note is part of what the audit log records as sent.
        val first = records().first { it.tool == ChatAgent.TOOL && it.decision == ChatAgent.RELEASED }
        assertTrue("- folder 11.01" in service.audit()!!.kept(first)!!.text!!)

        // A question with nothing attached is sent as it is.
        val plain = Scripted(says("Gut."))
        agent.turn(chat, client, plain, emptyList(), question)
        assertEquals(
            question,
            plain.requests
                .single()
                .messages
                .single()
                .text,
        )
    }

    @Test
    fun `a folder without a number is named by its path on one line`() {
        val folder = Reference(Reference.FOLDER, "Sonstiges")
        assertEquals(
            "\n\n${ChatAgent.ATTACHED_NOTE}\n- folder Lose Blätter  2026\n- a document you may not see",
            ChatAgent.note(
                listOf(
                    Referred(folder, Referred.FULL, "Lose Blätter\r\n2026", 3),
                    Referred(Reference(Reference.DOCUMENT, "01ARZ3NDEKTSV4RRFFQ69G5FAV"), Referred.HIDDEN),
                ),
            ),
        )
        assertEquals("", ChatAgent.note(emptyList()))
    }

    @Test
    fun `a chat that may not propose is offered no plan tools`() {
        val chat = chat()
        admin.setWriteMode(chat.id, WriteMode.NONE)
        val changed = ChatClient.of(service.snapshot!!).single { it.id == chat.id }
        val model = Scripted(says("Hallo."))
        agent.turn(changed, changed.effective(Provider.BUILT_IN), model, emptyList(), "Hallo")

        assertFalse(
            model.requests
                .single()
                .tools
                .any { it.name in setOf("plan_changes", "get_plan", "add_to_inbox") },
        )
    }

    @Test
    fun `a plan a chat proposes waits for the owner`() {
        val chat = chat()
        val client = chat.effective(Provider.BUILT_IN)
        val open = idOf("open")
        val plan =
            ToolCall(
                "c1",
                "plan_changes",
                Json
                    .parseToJsonElement(
                        """{"operations":[{"op":"set_metadata","id":"$open","set":{"title":"Neuer Titel"}}]}""",
                    ).jsonObject,
            )
        val result =
            agent.turn(
                chat,
                client,
                Scripted(asks(plan), says("Vorgeschlagen.")),
                emptyList(),
                "Benenne es um.",
            )

        val item = result.items.single { it.kind == ChatItem.TOOL }
        assertEquals(
            Gateway.PROPOSED,
            item.decision,
            result.messages[2]
                .results
                .single()
                .text,
        )
        assertNotNull(item.plan)
        assertEquals(
            "pending",
            Json
                .parseToJsonElement(
                    result.messages[2]
                        .results
                        .single()
                        .text,
                ).jsonObject["status"]!!
                .jsonPrimitive.content,
        )
        // Nothing changed: the document is as it was.
        assertTrue(service.snapshot!!.documents.none { it.meta.title == "Neuer Titel" })
    }

    @Test
    fun `a document that asks for approval is decided in the conversation, and the call is made again`() {
        val approvals = Approvals.of(vault)
        val asking = ChatAgent(Gateway(service, approvals = approvals), { service.audit() })
        val chat = chat(Trust.LOCAL)
        val client = chat.effective(home)
        val ask = idOf("ask")

        /** A turn that reads the Ask document, with [decide] as the owner at the waiting request. */
        fun turn(decide: (String) -> Boolean): Triple<TurnResult, List<ChatItem>, Scripted> {
            val model = Scripted(asks(call("c1", "get_document", "id" to ask)), says("Soweit."))
            val seen = mutableListOf<ChatItem>()
            val result =
                asking.turn(
                    chat,
                    client,
                    model,
                    emptyList(),
                    "Lies es",
                    listener =
                        object : TurnListener {
                            override fun item(item: ChatItem) {
                                seen += item
                            }
                        },
                    wait = ApprovalWait { approval, _ -> decide(approval) },
                )
            return Triple(result, seen.filter { it.kind == ChatItem.TOOL }, model)
        }

        // Approved: the page saw the request wait, the call was made again, and the model got the text.
        val (approved, shown, model) =
            turn { approval ->
                assertEquals(ask, approvals.get(approval)!!.doc)
                approvals.decide(approval, approve = true)
                true
            }
        assertEquals(listOf("running", "approval_required", "approved"), shown.map { it.decision })
        assertEquals(listOf(false, true, false), shown.map { it.waits })
        val kept = approved.items.single { it.kind == ChatItem.TOOL }
        assertEquals("approved", kept.decision)
        assertEquals(ask, kept.doc)
        assertFalse(kept.waits)
        assertTrue(
            "<<<chiro-document" in
                model.requests
                    .last()
                    .messages
                    .last()
                    .results
                    .single()
                    .text,
        )
        // The gate decided both times, and its log says so: a request that waited, then the approved reading.
        val reads = records().filter { it.tool == "get_document" && it.by == "client:${chat.id}" }
        assertEquals(listOf("approval_required", "approved"), reads.map { it.decision })

        // Not now: the turn goes on with the waiting answer, and the request stays for the Approvals page.
        val (waiting, later, _) = turn { false }
        assertEquals(listOf("running", "approval_required", "approval_required"), later.map { it.decision })
        val open = waiting.items.single { it.kind == ChatItem.TOOL }
        assertEquals("approval_required", open.decision)
        assertFalse(open.waits)
        assertEquals(ask, open.doc)
        assertEquals(TurnResult.DONE, waiting.status)

        // Denied, the same request this time: the call is made again too, and the model is told no.
        val (denied, _, refused) =
            turn { approval ->
                approvals.decide(approval, approve = false)
                true
            }
        assertEquals("denied", denied.items.single { it.kind == ChatItem.TOOL }.decision)
        assertFalse(
            "<<<chiro-document" in
                refused.requests
                    .last()
                    .messages
                    .last()
                    .results
                    .single()
                    .text,
        )
    }

    @Test
    fun `a turn that is stopped does not wait for a decision`() {
        val approvals = Approvals.of(vault)
        val asking = ChatAgent(Gateway(service, approvals = approvals), { service.audit() })
        val chat = chat(Trust.LOCAL)
        var stop = false
        var waited = 0
        val result =
            asking.turn(
                chat,
                chat.effective(home),
                Scripted(
                    asks(
                        call("c1", "get_document", "id" to idOf("ask")),
                        call("c2", "get_document", "id" to idOf("ask")),
                    ),
                ),
                emptyList(),
                "Lies es",
                stopped = { stop },
                wait =
                    ApprovalWait { _, _ ->
                        waited++
                        stop = true
                        false
                    },
            )
        // The first call waited and was stopped there; the second found the turn stopped and did not wait.
        assertEquals(1, waited)
        assertEquals(ChatItem.STOPPED, result.status)
        assertEquals(1, approvals.pending().size)
    }

    @Test
    fun `a model that keeps asking for tools is stopped`() {
        val chat = chat()
        val few = ChatAgent(gateway, { service.audit() }, maxCalls = 2)
        val model = Scripted(asks(call("c1", "vault_info")), asks(call("c2", "vault_info")))
        val result = few.turn(chat, chat.effective(Provider.BUILT_IN), model, emptyList(), "Los.")

        assertEquals(ChatItem.LIMIT, result.status)
        assertEquals(ChatItem.NOTE, result.items.last().kind)
        // Its last tool calls have their answers, so the conversation can go on.
        assertEquals(ChatMessage.TOOLS, result.messages.last().role)
    }

    @Test
    fun `a call that fails is audited and ends the turn with what it has`() {
        val chat = chat()
        val client = chat.effective(Provider.BUILT_IN)
        val model = Scripted(asks(call("c1", "vault_info")), { throw ModelCallFailed("HTTP 529", 529) })
        val result = agent.turn(chat, client, model, emptyList(), "Los.")

        assertEquals(ChatItem.FAILED, result.status)
        assertEquals("The model did not answer: HTTP 529.", result.items.last().text)
        assertEquals(ChatMessage.TOOLS, result.messages.last().role)
        val last = records().last { it.by == client.by }
        assertEquals(
            AuditRecord(
                by = client.by,
                request = last.request,
                tool = "chat",
                decision = "failed",
                model = "test-model",
                error = "HTTP 529",
            ),
            last.copy(ts = ""),
        )
    }

    @Test
    fun `what the provider said about a failed call is shown and logged, and the audit log keeps the status`() {
        val chat = chat()
        val client = chat.effective(Provider.BUILT_IN)
        val logged = mutableListOf<String>()
        val agent = ChatAgent(gateway, { service.audit() }, warn = { logged += it })
        val said = "messages.1.content.0: Invalid `signature` in `thinking` block."
        val result =
            agent.turn(
                chat,
                client,
                Scripted({ throw ModelCallFailed("HTTP 400", 400, said = said) }),
                emptyList(),
                "Los.",
            )

        assertEquals(ChatItem.FAILED, result.status)
        assertEquals("The model did not answer: HTTP 400. Its provider says: “$said”", result.items.last().text)
        assertEquals(listOf("Chat: test-model did not answer Chat (Test) (HTTP 400): $said"), logged)
        assertEquals("HTTP 400", records().last { it.by == client.by }.error)
    }

    @Test
    fun `a question no answer followed is kept once when it is asked again`() {
        val chat = chat()
        val client = chat.effective(Provider.BUILT_IN)
        val failed = agent.turn(chat, client, Scripted({ throw ModelCallFailed("HTTP 529", 529) }), emptyList(), "Los.")
        val question = ChatMessage(ChatMessage.USER, text = "Los.")
        // The question stays: "try again" has to mean something to the model.
        assertEquals(listOf(question), failed.messages)

        // Asked again in the same words, the model reads it once, and the conversation keeps it once.
        val model = Scripted(says("Da."))
        val again = agent.turn(chat, client, model, failed.messages, "Los.")
        assertEquals(TurnResult.DONE, again.status)
        assertEquals(listOf(question), model.requests.single().messages)
        assertEquals(listOf(ChatMessage.ASSISTANT), again.messages.map { it.role })
        // The page shows the question each time it was asked.
        assertEquals(ChatItem.USER, again.items.first().kind)
        // What the call sent is kept, the question in it.
        val sent = service.audit()!!.kept(records().last { it.by == client.by && it.decision == "released" })
        assertTrue("[user]\nLos." in sent!!.text!!)

        // Other words are a message of their own, after the one that got no answer.
        val other = Scripted(says("Da."))
        val retried = agent.turn(chat, client, other, failed.messages, "Nochmal bitte.")
        assertEquals(
            listOf("Los.", "Nochmal bitte."),
            other.requests
                .single()
                .messages
                .map { it.text },
        )
        assertEquals(listOf(ChatMessage.USER, ChatMessage.ASSISTANT), retried.messages.map { it.role })
    }

    /**
     * A provider that thinks before it answers and, as Anthropic's API does, takes a thinking block
     * back only with the instructions and the tools it was made under. After a question it looks
     * into the archive, after a tool's answer it answers.
     */
    private class Thinker : AutoCloseable {
        val requests = mutableListOf<JsonObject>()
        private val made = mutableMapOf<String, String>()
        private val server =
            HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
                createContext("/") { exchange ->
                    val body = Json.parseToJsonElement(exchange.requestBody.readAllBytes().decodeToString()).jsonObject
                    requests += body
                    val (status, answer) = answer(body)
                    val bytes = answer.encodeToByteArray()
                    exchange.responseHeaders.add(
                        "Content-Type",
                        if (status ==
                            200
                        ) {
                            "text/event-stream"
                        } else {
                            "application/json"
                        },
                    )
                    exchange.sendResponseHeaders(status, bytes.size.toLong())
                    exchange.responseBody.use { it.write(bytes) }
                }
                start()
            }
        val address = "http://127.0.0.1:${server.address.port}"

        fun tools(request: JsonObject): List<String> =
            request["tools"]!!.jsonArray.map { it.jsonObject["name"]!!.jsonPrimitive.content }

        /** The content blocks of each message of [request] that holds blocks, by the message's place. */
        fun blocks(request: JsonObject): Map<Int, List<JsonObject>> =
            request["messages"]!!
                .jsonArray
                .withIndex()
                .mapNotNull { (at, message) ->
                    (message.jsonObject["content"] as? JsonArray)?.let { at to it.map { block -> block.jsonObject } }
                }.toMap()

        private fun type(block: JsonObject) = block["type"]!!.jsonPrimitive.content

        private fun answer(request: JsonObject): Pair<Int, String> {
            val under = request["system"].toString() + tools(request).sorted()
            blocks(request).forEach { (at, blocks) ->
                blocks.forEachIndexed { index, block ->
                    if (type(block) == "thinking" && made[block["signature"]!!.jsonPrimitive.content] != under) {
                        val said =
                            "messages.$at.content.$index: Invalid `signature` in `thinking` block. " +
                                "The block is bound to a different conversation."
                        return 400 to
                            """{"type":"error","error":{"type":"invalid_request_error","message":"$said"}}"""
                    }
                }
            }
            val signature = "sig-${made.size + 1}"
            made[signature] = under
            val answered =
                blocks(request)
                    .maxByOrNull { it.key }
                    ?.value
                    .orEmpty()
                    .any { type(it) == "tool_result" }
            val events =
                listOf(
                    """{"type":"message_start","message":{"id":"msg_$signature","type":"message","role":"assistant","model":"test-model","content":[],"stop_reason":null,"stop_sequence":null,"usage":{"input_tokens":10,"output_tokens":1}}}""",
                    """{"type":"content_block_start","index":0,"content_block":{"type":"thinking","thinking":"","signature":""}}""",
                    """{"type":"content_block_delta","index":0,"delta":{"type":"thinking_delta","thinking":"Mal sehen."}}""",
                    """{"type":"content_block_delta","index":0,"delta":{"type":"signature_delta","signature":"$signature"}}""",
                    """{"type":"content_block_stop","index":0}""",
                ) +
                    if (answered) {
                        listOf(
                            """{"type":"content_block_start","index":1,"content_block":{"type":"text","text":""}}""",
                            """{"type":"content_block_delta","index":1,"delta":{"type":"text_delta","text":"Fertig."}}""",
                            """{"type":"content_block_stop","index":1}""",
                            """{"type":"message_delta","delta":{"stop_reason":"end_turn","stop_sequence":null},"usage":{"output_tokens":5}}""",
                            """{"type":"message_stop"}""",
                        )
                    } else {
                        listOf(
                            """{"type":"content_block_start","index":1,"content_block":{"type":"tool_use","id":"toolu_$signature","name":"vault_info","input":{}}}""",
                            """{"type":"content_block_delta","index":1,"delta":{"type":"input_json_delta","partial_json":"{}"}}""",
                            """{"type":"content_block_stop","index":1}""",
                            """{"type":"message_delta","delta":{"stop_reason":"tool_use","stop_sequence":null},"usage":{"output_tokens":5}}""",
                            """{"type":"message_stop"}""",
                        )
                    }
            return 200 to
                events.joinToString("") {
                    "event: ${Json.parseToJsonElement(it).jsonObject["type"]!!.jsonPrimitive.content}\ndata: $it\n\n"
                }
        }

        override fun close() = server.stop(0)
    }

    @Test
    fun `a follow-up is answered after the tools and the day changed`() {
        val chat = chat()
        val reads = chat.effective(Provider.BUILT_IN).copy(writeMode = WriteMode.NONE)
        val proposes = chat.effective(Provider.BUILT_IN)
        val evening = Clock.fixed(Instant.parse("2026-03-04T21:00:00Z"), ZoneOffset.UTC)
        val morning = Clock.fixed(Instant.parse("2026-03-05T07:00:00Z"), ZoneOffset.UTC)
        Thinker().use { provider ->
            AnthropicChat("test-model", baseUrl = provider.address, key = "key-invented").use { model ->
                val first =
                    ChatAgent(gateway, { service.audit() }, evening, ZoneOffset.UTC)
                        .turn(chat, reads, model, emptyList(), "Was liegt im Archiv?")
                assertEquals(TurnResult.DONE, first.status, first.items.last().text)
                assertEquals("Fertig.", first.items.last().text)

                // The next morning the chat may propose plans too: other instructions, other tools.
                val second =
                    ChatAgent(gateway, { service.audit() }, morning, ZoneOffset.UTC)
                        .turn(chat, proposes, model, first.messages, "Und was davon ist neu?")
                assertEquals(TurnResult.DONE, second.status, second.items.last().text)
                assertEquals("Fertig.", second.items.last().text)
            }

            val (one, two, three, four) = provider.requests
            assertEquals(one["system"], two["system"])
            assertTrue(one["system"] != three["system"])
            assertFalse(Gateway.PLAN_CHANGES in provider.tools(one))
            assertTrue(Gateway.PLAN_CHANGES in provider.tools(three))

            fun types(request: JsonObject) =
                provider.blocks(request).toSortedMap().values.map { blocks ->
                    blocks.map { it["type"]!!.jsonPrimitive.content }
                }
            // While the first question is answered, its thinking goes back as it came.
            assertEquals(listOf(listOf("thinking", "tool_use"), listOf("tool_result")), types(two))
            // The follow-up sends the first question's turns without it,
            assertEquals(listOf(listOf("tool_use"), listOf("tool_result"), listOf("text")), types(three))
            // and the thinking of its own turn back.
            assertEquals(
                listOf(
                    listOf("tool_use"),
                    listOf("tool_result"),
                    listOf("text"),
                    listOf("thinking", "tool_use"),
                    listOf("tool_result"),
                ),
                types(four),
            )
        }
    }

    @Test
    fun `a model that takes no call ends the turn before anything leaves`() {
        val chat = chat()
        val client = chat.effective(Provider.BUILT_IN)
        val why = "Monthly budget of \"Anthropic\" is used up (2.0M of 2.0M tokens). It starts again on 1 April."
        // It takes the first call and refuses the second: the budget ran out between the two.
        var left = 1
        val model =
            object : ChatModel {
                var calls = 0

                override fun refusal(): String? = if (left > 0) null else why

                override fun reply(
                    request: ChatRequest,
                    onText: (String) -> Unit,
                    stopped: () -> Boolean,
                ): ChatReply {
                    calls++
                    left--
                    return asks(call("c1", "vault_info"))(request)
                }
            }
        val before = records().count { it.by == client.by && it.tool == "chat" }
        val result = agent.turn(chat, client, model, emptyList(), "Los.")

        assertEquals(ChatItem.FAILED, result.status)
        assertEquals(why, result.items.last().text)
        assertEquals(ChatItem.FAILED, result.items.last().note)
        assertEquals(1, model.calls)
        assertEquals(1, result.calls)
        // The tool call it made has its answer, so the conversation can go on next month.
        assertEquals(ChatMessage.TOOLS, result.messages.last().role)
        // The one call is in the audit log, sent and answered; the refused one is not: nothing left.
        assertEquals(2, records().count { it.by == client.by && it.tool == "chat" } - before)

        left = 0
        val refused = agent.turn(chat, client, model, emptyList(), "Noch einmal.")
        assertEquals(listOf(ChatItem.USER, ChatItem.NOTE), refused.items.map { it.kind })
        assertEquals(why, refused.items.last().text)
        assertEquals(0, refused.calls)
        assertEquals(1, model.calls)
    }

    @Test
    fun `a stopped turn keeps what was said and no tool call without its answer`() {
        val chat = chat()
        val client = chat.effective(Provider.BUILT_IN)
        var stop = false
        val stopping =
            object : ChatModel {
                override fun reply(
                    request: ChatRequest,
                    onText: (String) -> Unit,
                    stopped: () -> Boolean,
                ): ChatReply {
                    onText("Ich fange an")
                    stop = true
                    throw ChatStopped()
                }
            }
        val result = agent.turn(chat, client, stopping, emptyList(), "Los.", stopped = { stop })

        assertEquals(ChatItem.STOPPED, result.status)
        assertEquals(listOf(ChatItem.USER, ChatItem.ANSWER, ChatItem.NOTE), result.items.map { it.kind })
        assertEquals("Ich fange an", result.messages.last().text)

        // Stopped before a call: nothing is sent at all.
        val before = records().size
        val unasked = Scripted()
        val none = agent.turn(chat, client, unasked, emptyList(), "Los.", stopped = { true })
        assertEquals(ChatItem.STOPPED, none.status)
        assertTrue(unasked.requests.isEmpty())
        assertEquals(before, records().size)
    }

    @Test
    fun `a refusal and a cut-off answer are said as they are`() {
        val chat = chat()
        val client = chat.effective(Provider.BUILT_IN)
        val refused = agent.turn(chat, client, Scripted(says("", ChatReply.REFUSAL)), emptyList(), "Los.")
        assertEquals(ChatAgent.REFUSED_NOTE, refused.items.last().text)
        val cut = agent.turn(chat, client, Scripted(says("Lang und", ChatReply.MAX_TOKENS)), emptyList(), "Los.")
        assertEquals(listOf("Lang und", ChatAgent.CUT_OFF_NOTE), cut.items.drop(1).map { it.text })
    }
}
