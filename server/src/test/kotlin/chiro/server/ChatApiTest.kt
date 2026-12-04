package chiro.server

import chiro.core.chat.ChatClient
import chiro.core.config.Environment
import chiro.core.knownsecrets.KnownSecretsSource
import chiro.core.policy.Policies
import chiro.core.policy.TierResolver
import chiro.core.service.VaultService
import chiro.core.vault.Location
import com.sun.net.httpserver.HttpServer
import io.ktor.client.request.get
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.bodyAsChannel
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import io.ktor.utils.io.readLine
import kotlinx.coroutines.delay
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.net.InetSocketAddress
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.io.path.createTempDirectory
import kotlin.io.path.exists
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The Chat page's API: a chat is a client in `clients.yaml`, its model reads the vault through the
 * gateway, its answer comes as a stream, and a conversation lies outside the vault. The model is a
 * local server that speaks the OpenAI chat-completions API.
 */
class ChatApiTest {
    private val root = createTempDirectory("chiro-chat-page")
    private val vault = root.resolve("vault")
    private val data = root.resolve("data")
    private lateinit var service: VaultService

    /** The requests the model got: the key they carried and their body. */
    private val seen = CopyOnWriteArrayList<Pair<String?, JsonObject>>()

    /** Holds back the model's answer to a question until the test lets it go. */
    private val gate = CountDownLatch(1)

    private val model =
        HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/v1/chat/completions") { exchange ->
                val body = Json.parseToJsonElement(exchange.requestBody.readAllBytes().decodeToString()).jsonObject
                seen += exchange.requestHeaders.getFirst("Authorization") to body
                val messages = body["messages"]!!.jsonArray.map { it.jsonObject }
                val asked =
                    messages
                        .last { it["role"]!!.jsonPrimitive.content == "user" }["content"]!!
                        .jsonPrimitive.content
                val searched = messages.last()["role"]!!.jsonPrimitive.content == "tool"
                exchange.responseHeaders.add("Content-Type", "text/event-stream")
                exchange.sendResponseHeaders(200, 0)
                exchange.responseBody.use { out ->
                    fun send(vararg data: String) {
                        out.write(data.joinToString("") { "data: $it\n\n" }.encodeToByteArray())
                        out.flush()
                    }
                    when {
                        // A question it answers slowly: a first piece, then nothing until the gate opens.
                        "langsam" in asked -> {
                            send("""{"choices":[{"delta":{"role":"assistant","content":"Moment"}}]}""")
                            gate.await(20, TimeUnit.SECONDS)
                            send(
                                """{"choices":[{"delta":{"content":" noch."}}]}""",
                                """{"choices":[{"delta":{},"finish_reason":"stop"}]}""",
                                "[DONE]",
                            )
                        }
                        // Asked to read: after its search it reads the first hit, then says so.
                        "lies" in asked && searched -> {
                            val answers =
                                messages
                                    .takeLastWhile { it["role"]!!.jsonPrimitive.content != "user" }
                                    .filter { it["role"]!!.jsonPrimitive.content == "tool" }
                            if (answers.size == 1) {
                                val hit =
                                    Regex("\"id\":\"([0-9A-HJKMNP-TV-Z]{26})\"")
                                        .find(answers.single()["content"]!!.jsonPrimitive.content)!!
                                        .groupValues[1]
                                send(
                                    """{"choices":[{"delta":{"role":"assistant","tool_calls":[{"index":0,""" +
                                        """"id":"call_2","type":"function","function":{"name":"get_document",""" +
                                        """"arguments":"{\"id\":\"$hit\"}"}}]}}]}""",
                                    """{"choices":[{"delta":{},"finish_reason":"tool_calls"}]}""",
                                    "[DONE]",
                                )
                            } else {
                                send(
                                    """{"choices":[{"delta":{"role":"assistant","content":"Gelesen."}}]}""",
                                    """{"choices":[{"delta":{},"finish_reason":"stop"}]}""",
                                    "[DONE]",
                                )
                            }
                        }
                        // The search answered: the model says what it found, once the gate opens.
                        searched -> {
                            gate.await(20, TimeUnit.SECONDS)
                            send(
                                """{"choices":[{"delta":{"role":"assistant","content":"Der Vertrag liegt "}}]}""",
                                """{"choices":[{"delta":{"content":"bei Nordlicht Software."}}]}""",
                                """{"choices":[{"delta":{},"finish_reason":"stop"}]}""",
                                """{"choices":[],"usage":{"prompt_tokens":310,"completion_tokens":25}}""",
                                "[DONE]",
                            )
                        }
                        else ->
                            send(
                                """{"choices":[{"delta":{"role":"assistant","tool_calls":[{"index":0,"id":"call_1",""" +
                                    """"type":"function","function":{"name":"search","arguments":""}}]}}]}""",
                                """{"choices":[{"delta":{"tool_calls":[{"index":0,"function":""" +
                                    """{"arguments":"{\"query\":\"Arbeitsvertrag\"}"}}]}}]}""",
                                """{"choices":[{"delta":{},"finish_reason":"tool_calls"}]}""",
                                """{"choices":[],"usage":{"prompt_tokens":120,"completion_tokens":12}}""",
                                "[DONE]",
                            )
                    }
                }
            }
            start()
        }

    @AfterTest
    fun cleanUp() {
        gate.countDown()
        model.stop(0)
        root.toFile().deleteRecursively()
    }

    private fun ApplicationTestBuilder.chiro() {
        Path.of(System.getProperty("chiro.sampleVault") ?: "../sample-vault").toFile().copyRecursively(vault.toFile())
        service = VaultService(vault).also { it.sync() }
        application {
            chiroModule(
                service,
                data = data,
                ocrTools = null,
                piiDetector = null,
                secrets = KnownSecretsSource.NONE,
                importsRoot = root.resolve("imports"),
                onSetupLink = {},
                importFolder = null,
                environment = Environment.of(mapOf("CHIRO_AI_HOME_KEY" to KEY)),
            )
        }
    }

    /** Adds the test's model as a local provider and a chat at it; the chat's id. */
    private suspend fun OwnerBrowser.chatAtHome(): String {
        postJson(
            "/api/ai/providers",
            """{"id":"home","name":"Home model","type":"openai","baseUrl":"http://127.0.0.1:${model.address.port}/v1","trust":"local"}""",
        )
        return postJson(
            "/api/clients/chats",
            """{"name":"Home chat","provider":"home","model":"test-model"}""",
        ).str("id")!!
    }

    private suspend fun OwnerBrowser.conversation(id: String) = json("/api/chat/conversations/$id").obj

    /** Waits until the conversation answers no more, and gives it. */
    private suspend fun OwnerBrowser.finished(id: String): JsonObject {
        repeat(200) {
            val now = conversation(id)
            if (now.str("running") == "false") return now
            delay(50)
        }
        error("the conversation $id still answers")
    }

    @Test
    fun `a chat answers through the gateway, as a stream, and its conversation lies outside the vault`() =
        testApplication {
            chiro()
            startApplication()
            assertEquals(HttpStatusCode.Unauthorized, client.get("/api/chat").status)
            val owner = signedIn(vault, data)

            // The sample vault's chat is there, and says why it cannot answer: no key in the environment.
            val before = owner.json("/api/chat").obj
            val sample = before["chats"]!!.jsonArray.single().obj
            assertEquals("Claude (Chat)", sample.str("name"))
            assertEquals("cloud", sample.str("trust"))
            assertEquals(
                "No key is set (on the AI providers page, or as ANTHROPIC_API_KEY in chiro's environment).",
                sample.str("problem"),
            )
            assertEquals(0, before["conversations"]!!.jsonArray.size)
            assertEquals("7", before.str("retentionDays"))
            val refused = owner.post("/api/chat/conversations", """{"client":"${sample.str("id")}"}""")
            assertEquals(HttpStatusCode.Conflict, refused.status)
            assertTrue("ANTHROPIC_API_KEY" in refused.bodyAsText(), refused.bodyAsText())

            // A chat at a provider of the owner's: a client in clients.yaml with no token, as local as its provider.
            val chat = owner.chatAtHome()
            val entry = ChatClient.of(service.snapshot!!).single { it.id == chat }
            assertEquals("home", entry.provider)
            assertEquals("test-model", entry.model)
            assertEquals(null, entry.client.tokenSha256)
            val listed =
                owner
                    .json("/api/clients")
                    .obj["clients"]!!
                    .jsonArray
                    .single { it.str("id") == chat }
            assertEquals("chat", listed.str("kind"))
            assertEquals("local", listed.str("trust"))
            assertEquals("ask", listed.str("limit"))
            assertEquals("approve", listed.str("writeMode"))
            assertEquals("false", listed.str("connects"))
            assertEquals("Home model", listed.str("providerName"))
            assertEquals(null, listed.str("providerProblem"))
            val offered =
                owner
                    .json("/api/chat")
                    .obj["chats"]!!
                    .jsonArray
                    .single { it.str("id") == chat }
            assertEquals(null, offered.str("problem"))
            assertEquals("true", offered.str("proposes"))

            val conversation = owner.postJson("/api/chat/conversations", """{"client":"$chat"}""").str("id")!!
            assertEquals(
                HttpStatusCode.BadRequest,
                owner.post("/api/chat/conversations/$conversation/messages", """{"text":"  "}""").status,
            )
            val question = "Wo liegt mein Arbeitsvertrag?"
            assertEquals(
                HttpStatusCode.Accepted,
                owner.post("/api/chat/conversations/$conversation/messages", """{"text":"$question"}""").status,
            )
            // One turn at a time.
            assertEquals(
                HttpStatusCode.Conflict,
                owner.post("/api/chat/conversations/$conversation/messages", """{"text":"Und noch etwas"}""").status,
            )
            assertEquals("true", owner.conversation(conversation).str("running"))

            // The turn as the page reads it: what you asked, the tool call running and decided, the
            // answer piece by piece, and its end.
            val events = mutableListOf<JsonObject>()
            owner.client.prepareGet("/api/chat/conversations/$conversation/events?after=0").execute { response ->
                assertEquals(HttpStatusCode.OK, response.status)
                val lines = response.bodyAsChannel()
                while (true) {
                    val line = lines.readLine() ?: break
                    if (!line.startsWith("data: ")) continue
                    events += Json.parseToJsonElement(line.removePrefix("data: ")).jsonObject
                    // The page is watching: now the model may answer.
                    gate.countDown()
                }
            }
            assertEquals((1..events.size).toList(), events.map { it.str("n")!!.toInt() })
            assertEquals("user", events.first()["item"]!!.str("kind"))
            val calls = events.filter { it["item"]?.str("kind") == "tool" }.map { it["item"]!!.obj }
            assertEquals(listOf("running", "released"), calls.map { it.str("decision") })
            assertEquals("search", calls.last().str("tool"))
            assertTrue(calls.last().str("results")!!.toInt() > 0, calls.last().toString())
            assertEquals(
                "Der Vertrag liegt bei Nordlicht Software.",
                events.filter { it.str("type") == "delta" }.joinToString("") { it.str("text")!! },
            )
            assertEquals("done", events.last().str("type"))
            assertEquals("done", events.last().str("status"))

            // The conversation as it is kept: titled by its first question, with what it cost.
            val kept = owner.finished(conversation)
            assertEquals(question, kept.str("title"))
            assertEquals(listOf("user", "tool", "answer"), kept["items"]!!.jsonArray.map { it.str("kind") })
            assertEquals("Der Vertrag liegt bei Nordlicht Software.", kept["items"]!!.jsonArray.last().str("text"))
            assertEquals("430", kept.str("inputTokens"))
            assertEquals("37", kept.str("outputTokens"))
            assertEquals("2", kept.str("calls"))
            // It names its chat as it is now, and takes another question.
            assertEquals("Home model", kept["chat"]!!.obj.str("providerName"))
            assertEquals("ask", kept["chat"]!!.obj.str("limit"))
            assertEquals(null, kept.str("closed"))
            // With nothing running, the events end at once.
            val idle = owner.get("/api/chat/conversations/$conversation/events").bodyAsText()
            assertTrue("\"type\":\"done\"" in idle && "delta" !in idle, idle)

            // The model got the key from the environment, the gateway's tools and the search's answer;
            // the browser never got the key.
            assertEquals(listOf("Bearer $KEY", "Bearer $KEY"), seen.map { it.first })
            val tools =
                seen
                    .first()
                    .second["tools"]!!
                    .jsonArray
                    .map { it.obj["function"]!!.str("name") }
            assertTrue("search" in tools && "get_document" in tools && "plan_changes" in tools, tools.toString())
            assertFalse("add_to_inbox" in tools)
            val answer =
                seen
                    .last()
                    .second["messages"]!!
                    .jsonArray
                    .last()
                    .obj
            assertEquals("call_1", answer.str("tool_call_id"))
            assertTrue("Nordlicht Software" in answer.str("content")!!, answer.toString())
            for (page in listOf("/api/chat", "/api/clients", "/api/ai", "/api/chat/conversations/$conversation")) {
                assertFalse(KEY in owner.get(page).bodyAsText(), page)
            }
            assertFalse(KEY in events.toString())

            // Every model call is in the audit log, as the chat's: what left, and what came back.
            val records = service.audit()!!.read().filter { it.tool == "chat" }
            assertEquals(listOf("released", "answered", "released", "answered"), records.map { it.decision })
            assertTrue(records.all { it.by == "client:$chat" && it.model == "test-model" }, records.toString())
            assertEquals(listOf(120L, 310L), records.filter { it.decision == "answered" }.map { it.inputTokens })
            assertNotNull(service.audit()!!.read().firstOrNull { it.tool == "search" && it.by == "client:$chat" })

            // It lies in the data folder, where no client and no mirror reads, and nowhere in the vault.
            val files = data.resolve("chat").listDirectoryEntries("*.json")
            assertEquals(listOf("$conversation.json"), files.map { it.fileName.toString() })
            assertTrue(question in files.single().readText())
            assertFalse(vault.resolve(".chiro/chat").exists())
            assertFalse(KEY in files.single().readText())
        }

    @Test
    fun `a turn can be stopped, and conversations are kept for a time and removed`() =
        testApplication {
            chiro()
            startApplication()
            val owner = signedIn(vault, data)
            val chat = owner.chatAtHome()
            val conversation = owner.postJson("/api/chat/conversations", """{"client":"$chat"}""").str("id")!!

            owner.post("/api/chat/conversations/$conversation/messages", """{"text":"Antworte langsam."}""")
            val listed =
                owner
                    .json("/api/chat")
                    .obj["conversations"]!!
                    .jsonArray
                    .single()
            assertEquals("Antworte langsam.", listed.str("title"))
            assertEquals("true", listed.str("running"))
            // Stopped once the answer's first piece is on the page; the model goes on, unheard.
            val ends = mutableListOf<JsonObject>()
            owner.client.prepareGet("/api/chat/conversations/$conversation/events").execute { response ->
                val lines = response.bodyAsChannel()
                while (true) {
                    val line = lines.readLine() ?: break
                    if (!line.startsWith("data: ")) continue
                    val event = Json.parseToJsonElement(line.removePrefix("data: ")).jsonObject
                    ends += event
                    if (event.str("type") == "delta") {
                        assertEquals(
                            "Stopping.",
                            owner.postJson("/api/chat/conversations/$conversation/stop").str("message"),
                        )
                        gate.countDown()
                    }
                }
            }
            assertEquals("stopped", ends.last().str("status"))
            val stopped = owner.finished(conversation)
            val items = stopped["items"]!!.jsonArray
            assertEquals("stopped", items.last().str("note"))
            // What had come in by then stays.
            assertEquals(listOf("user", "answer", "note"), items.map { it.str("kind") })
            assertEquals("Moment", items[1].str("text"))
            assertEquals(
                "It is not answering.",
                owner.postJson("/api/chat/conversations/$conversation/stop").str("message"),
            )

            // How long conversations are kept is the owner's setting.
            assertEquals(HttpStatusCode.BadRequest, owner.post("/api/chat/retention", """{"days":-1}""").status)
            assertEquals(HttpStatusCode.BadRequest, owner.post("/api/chat/retention", """{"days":400}""").status)
            assertTrue("3 day(s)" in owner.postJson("/api/chat/retention", """{"days":3}""").str("message")!!)
            assertEquals("3", owner.json("/api/chat").obj.str("retentionDays"))
            assertEquals(
                "Conversations are kept until you remove them.",
                owner.postJson("/api/chat/retention", """{"days":0}""").str("message"),
            )
            assertEquals(1, data.resolve("chat").listDirectoryEntries("*.json").size)

            // What a conversation read was released for its provider and trust: a chat that moves
            // to another provider starts anew, and does not send it on.
            owner.postJson(
                "/api/ai/providers",
                """{"id":"router","name":"Router","type":"openai","baseUrl":"http://127.0.0.1:${model.address.port}/v1"}""",
            )
            assertEquals(
                "Home chat now asks other-model at Router.",
                owner
                    .postJson(
                        "/api/clients/$chat/model",
                        """{"provider":"router","model":"other-model"}""",
                    ).str("message"),
            )
            val moved =
                owner
                    .json("/api/clients")
                    .obj["clients"]!!
                    .jsonArray
                    .single { it.str("id") == chat }
            assertEquals("cloud", moved.str("trust"))
            assertEquals("open", moved.str("limit"))
            // The page learns it with the conversation, and with it the chat as it is now.
            val closed = owner.conversation(conversation)
            assertTrue("Start a new conversation" in closed.str("closed")!!, closed.str("closed"))
            assertEquals("Router", closed["chat"]!!.obj.str("providerName"))
            assertEquals("cloud", closed["chat"]!!.obj.str("trust"))
            val calls = seen.size
            val carried = owner.post("/api/chat/conversations/$conversation/messages", """{"text":"Und weiter?"}""")
            assertEquals(HttpStatusCode.Conflict, carried.status)
            assertTrue("Start a new conversation" in carried.bodyAsText(), carried.bodyAsText())
            assertEquals(calls, seen.size)
            assertEquals(3, owner.conversation(conversation)["items"]!!.jsonArray.size)

            // A revoked chat answers no more; what it said stays until it is removed.
            owner.postJson("/api/clients/$chat/revoke")
            val refused = owner.post("/api/chat/conversations/$conversation/messages", """{"text":"Noch da?"}""")
            assertEquals(HttpStatusCode.Conflict, refused.status, refused.bodyAsText())
            val left = owner.conversation(conversation)
            assertEquals(3, left["items"]!!.jsonArray.size)
            assertEquals(JsonNull, left["chat"])
            assertTrue("not set up" in left.str("closed")!!, left.str("closed"))

            assertEquals(
                "Removed the conversation.",
                owner.postJson("/api/chat/conversations/$conversation/remove").str("message"),
            )
            assertEquals(HttpStatusCode.NotFound, owner.get("/api/chat/conversations/$conversation").status)
            assertEquals(HttpStatusCode.NotFound, owner.get("/api/chat/conversations/..%2Fsettings").status)
            assertEquals(0, data.resolve("chat").listDirectoryEntries("*.json").size)
            assertEquals(
                "Removed 0 conversation(s).",
                owner.postJson("/api/chat/conversations/remove-all").str("message"),
            )
        }

    /** Sends [text] and reads the turn's events to its end; [each] sees every event as it comes. */
    private suspend fun OwnerBrowser.turn(
        conversation: String,
        text: String,
        each: suspend (JsonObject) -> Unit,
    ): List<JsonObject> {
        assertEquals(
            HttpStatusCode.Accepted,
            post("/api/chat/conversations/$conversation/messages", """{"text":"$text"}""").status,
        )
        val events = mutableListOf<JsonObject>()
        client.prepareGet("/api/chat/conversations/$conversation/events").execute { response ->
            val lines = response.bodyAsChannel()
            while (true) {
                val line = lines.readLine() ?: break
                if (!line.startsWith("data: ")) continue
                val event = Json.parseToJsonElement(line.removePrefix("data: ")).jsonObject
                events += event
                each(event)
            }
        }
        return events
    }

    @Test
    fun `a document that asks for approval is decided in the conversation`() =
        testApplication {
            chiro()
            startApplication()
            val owner = signedIn(vault, data)
            val chat = owner.chatAtHome()
            val conversation = owner.postJson("/api/chat/conversations", """{"client":"$chat"}""").str("id")!!

            /** The states of the turn's `get_document` call, in the order the page saw them. */
            fun List<JsonObject>.reading() = mapNotNull { it["item"]?.obj }.filter { it.str("call") == "call_2" }

            // The turn waits at the request: it is the one on Approvals, and approving it there lets the turn go on.
            val approved =
                owner.turn(conversation, "Bitte lies den Arbeitsvertrag.") { event ->
                    val item = event["item"]?.obj ?: return@turn
                    if (item.str("waits") != "true") return@turn
                    val waiting = owner.json("/api/approvals").jsonArray.single { it.str("id") == item.str("approval") }
                    assertEquals("pending", waiting.str("status"))
                    assertEquals("Home chat", waiting.str("clientName"))
                    assertEquals("true", owner.conversation(conversation).str("running"))
                    owner.postJson("/api/approvals/${item.str("approval")}", """{"action":"once"}""")
                }
            assertEquals(
                listOf("running", "approval_required", "approved"),
                approved.reading().map { it.str("decision") },
            )
            assertEquals(listOf(null, "true", null), approved.reading().map { it.str("waits") })
            val kept = owner.finished(conversation)
            val read = kept["items"]!!.jsonArray.single { it.str("call") == "call_2" }
            assertEquals("approved", read.str("decision"))
            assertEquals("false", read.str("waits"))
            assertEquals("Gelesen.", kept["items"]!!.jsonArray.last().str("text"))
            // The model got the text only after the approval.
            val given =
                seen
                    .last()
                    .second["messages"]!!
                    .jsonArray
                    .last { it.str("role") == "tool" }
            assertTrue("<<<chiro-document" in given.str("content")!!, given.toString())

            // "Not now": the turn goes on without the document, and the request stays for the Approvals page.
            var asked: String? = null
            val skipped =
                owner.turn(conversation, "Bitte lies den Arbeitsvertrag noch einmal.") { event ->
                    val item = event["item"]?.obj ?: return@turn
                    if (item.str("waits") != "true") return@turn
                    asked = item.str("approval")
                    assertEquals(
                        "It goes on without that document.",
                        owner
                            .postJson("/api/chat/conversations/$conversation/skip", """{"approval":"$asked"}""")
                            .str("message"),
                    )
                }
            assertEquals(
                listOf("running", "approval_required", "approval_required"),
                skipped.reading().map { it.str("decision") },
            )
            assertEquals("done", skipped.last().str("status"))
            assertEquals(
                "pending",
                owner
                    .json("/api/approvals")
                    .jsonArray
                    .single { it.str("id") == asked }
                    .str("status"),
            )
            owner.finished(conversation)
            assertEquals(
                "It is not answering.",
                owner
                    .postJson(
                        "/api/chat/conversations/$conversation/skip",
                        """{"approval":"$asked"}""",
                    ).str("message"),
            )
        }

    @Test
    fun `a question carries documents and folders, and the page says what the chat may have of each`() =
        testApplication {
            chiro()
            startApplication()
            val owner = signedIn(vault, data)
            val chat = owner.chatAtHome()
            gate.countDown()
            val snapshot = service.snapshot!!
            val resolver = TierResolver(Policies.of(snapshot)!!, snapshot.folderNotes)

            fun of(tier: String) =
                snapshot.documents.first {
                    it.location.zone == Location.Zone.VAULT &&
                        it.meta.id != null &&
                        resolver.resolve(it).effective == tier
                }
            val open = of("open")
            val sealed = of("sealed")
            val bank = "10-19 Finanzen/11 Bank & Depot/11.01 Hanse Direktbank"
            val papers = "90-99 Persönlich/91 Ausweise"
            val documents =
                """{"kind":"document","target":"${open.meta.id}"},{"kind":"document","target":"${sealed.meta.id}"}"""
            val attached = """[$documents,{"kind":"folder","target":"$bank"},{"kind":"folder","target":"$papers/"}]"""

            // Before anything is sent: each as the owner reads it, and what this chat may have of it.
            val chips = owner.postJson("/api/chat/attached", """{"client":"$chat","attached":$attached}""").jsonArray
            assertEquals(listOf("full", "hidden", "full", "hidden"), chips.map { it.str("access") })
            assertEquals(listOf(open.meta.title, sealed.meta.title, null, null), chips.map { it.str("title") })
            assertEquals(listOf(open.meta.id, sealed.meta.id, bank, papers), chips.map { it.str("target") })
            assertTrue(chips.none { it.str("gone") == "true" })
            assertTrue(chips[2].str("seen")!!.toInt() in 1..chips[2].str("documents")!!.toInt(), chips[2].toString())
            assertEquals("0", chips[3].str("seen"))
            assertTrue(chips[3].str("documents")!!.toInt() > 0)
            val gone =
                owner
                    .postJson(
                        "/api/chat/attached",
                        """{"client":"$chat","attached":[{"kind":"folder","target":"10-19 Finanzen/19 Gibt es nicht"}]}""",
                    ).jsonArray
                    .single()
            assertEquals("true" to "hidden", gone.str("gone") to gone.str("access"))

            suspend fun refused(body: String) = owner.post("/api/chat/attached", body).status
            assertEquals(HttpStatusCode.NotFound, refused("""{"client":"nobody","attached":$attached}"""))
            assertEquals(
                HttpStatusCode.BadRequest,
                refused("""{"client":"$chat","attached":[{"kind":"tag","target":"strom"}]}"""),
            )
            assertEquals(
                HttpStatusCode.BadRequest,
                refused("""{"client":"$chat","attached":[{"kind":"document","target":"../clients.yaml"}]}"""),
            )
            val many = (1..9).joinToString(",") { """{"kind":"folder","target":"10-19 Finanzen/1$it"}""" }
            assertEquals(HttpStatusCode.BadRequest, refused("""{"client":"$chat","attached":[$many]}"""))

            val conversation = owner.postJson("/api/chat/conversations", """{"client":"$chat"}""").str("id")!!
            val question = "Was ist das?"
            assertEquals(
                HttpStatusCode.BadRequest,
                owner
                    .post(
                        "/api/chat/conversations/$conversation/messages",
                        """{"text":"$question","attached":[$many]}""",
                    ).status,
            )
            assertEquals(
                HttpStatusCode.Accepted,
                owner
                    .post(
                        "/api/chat/conversations/$conversation/messages",
                        """{"text":"$question","attached":$attached}""",
                    ).status,
            )
            val asked =
                owner
                    .finished(conversation)["items"]!!
                    .jsonArray
                    .first()
                    .obj
            // The conversation shows the question as it was written, and what it points at with
            // the titles the owner may read, whatever the chat sees.
            assertEquals(question, asked.str("text"))
            val shown = asked["attached"]!!.jsonArray
            assertEquals(listOf(open.meta.title, sealed.meta.title, null, null), shown.map { it.str("title") })
            assertEquals(listOf(open.meta.id, sealed.meta.id, bank, papers), shown.map { it.str("target") })
            assertTrue(shown.all { it.str("access") == null })

            // The model got chiro's note under the question: an id and a folder's number for what
            // the chat sees, and nothing of the sealed document or the folder it may not browse.
            val sent =
                seen
                    .first()
                    .second["messages"]!!
                    .jsonArray
                    .last { it.str("role") == "user" }
                    .str("content")!!
            assertTrue(sent.startsWith(question), sent)
            assertTrue("- document ${open.meta.id}" in sent && "- folder 11.01" in sent, sent)
            assertEquals(2, Regex("you may not see").findAll(sent).count(), sent)
            assertFalse(sealed.meta.id!! in sent || sealed.meta.title!! in sent || "Ausweise" in sent, sent)

            // What is kept of the question is what it points at, and no title.
            val kept =
                Json
                    .parseToJsonElement(data.resolve("chat/$conversation.json").readText())
                    .obj["items"]!!
                    .jsonArray
                    .first()
                    .obj
            assertEquals(question, kept.str("text"))
            assertEquals(
                """[$documents,{"kind":"folder","target":"$bank"},{"kind":"folder","target":"$papers"}]""",
                kept["attached"].toString(),
            )
        }

    @Test
    fun `a provider's monthly budget stops new calls, and a conversation shows what it used`() =
        testApplication {
            chiro()
            startApplication()
            val owner = signedIn(vault, data)
            gate.countDown()
            val chat = owner.chatAtHome()
            // 400 tokens a month, and prices: 2 a million going in, 10 a million coming out.
            owner.postJson("/api/ai/providers/home/budget", """{"budgetTokens":400,"inputPrice":2,"outputPrice":10}""")
            val conversation = owner.postJson("/api/chat/conversations", """{"client":"$chat"}""").str("id")!!
            assertEquals("0.0", owner.conversation(conversation).str("cost"))

            // One question, two model calls: 132 tokens, then 335. The second starts, since tokens were left.
            val asked =
                owner.post(
                    "/api/chat/conversations/$conversation/messages",
                    """{"text":"Wo liegt mein Arbeitsvertrag?"}""",
                )
            assertEquals(HttpStatusCode.Accepted, asked.status)
            val kept = owner.finished(conversation)
            assertEquals("430", kept.str("inputTokens"))
            assertEquals("37", kept.str("outputTokens"))
            val cost = (430 * 2.0 + 37 * 10.0) / 1_000_000.0
            assertEquals(cost, kept["cost"]!!.jsonPrimitive.content.toDouble(), 1e-12)
            assertEquals("Der Vertrag liegt bei Nordlicht Software.", kept["items"]!!.jsonArray.last().str("text"))

            // The month is used up: the chat says so, with the day it starts again.
            val day =
                java.time.YearMonth
                    .now()
                    .plusMonths(1)
                    .atDay(1)
                    .format(
                        java.time.format.DateTimeFormatter
                            .ofPattern("d MMMM", java.util.Locale.ENGLISH),
                    )
            val why =
                "Monthly budget of \"Home model\" is used up (467 of 400 tokens). " +
                    "It starts again on $day, or raise it under AI providers."
            val overview = owner.json("/api/chat").obj
            val offered = overview["chats"]!!.jsonArray.single { it.str("id") == chat }
            assertEquals(why, offered.str("problem"))
            assertEquals("true", offered.str("budget"))
            // A chat whose key is missing has another reason.
            assertEquals("false", overview["chats"]!!.jsonArray.single { it.str("id") != chat }.str("budget"))
            val listed = overview["conversations"]!!.jsonArray.single()
            assertEquals("430", listed.str("inputTokens"))
            assertEquals("37", listed.str("outputTokens"))
            assertEquals(
                cost,
                listed.obj["cost"]!!
                    .jsonPrimitive.content
                    .toDouble(),
                1e-12,
            )

            // A new message gets no model call, and is not taken into the conversation.
            val calls = seen.size
            val refused =
                owner.post(
                    "/api/chat/conversations/$conversation/messages",
                    """{"text":"Und der Mietvertrag?"}""",
                )
            assertEquals(HttpStatusCode.Conflict, refused.status)
            assertTrue(why in refused.bodyAsText().replace("\\\"", "\""), refused.bodyAsText())
            assertEquals(calls, seen.size)
            val after = owner.conversation(conversation)
            assertEquals(why, after.str("closed"))
            assertEquals(kept["items"]!!.jsonArray.size, after["items"]!!.jsonArray.size)

            // The AI providers page: this month's tokens against the budget, the estimate, and why nothing starts.
            fun JsonObject.home() = this["providers"]!!.jsonArray.single { it.str("id") == "home" }.obj
            val home = owner.json("/api/ai").obj.home()
            assertEquals("400", home.str("budgetTokens"))
            assertEquals("430", home.str("inputTokens"))
            assertEquals("37", home.str("outputTokens"))
            assertEquals("2", home.str("calls"))
            assertEquals(cost, home["cost"]!!.jsonPrimitive.content.toDouble(), 1e-12)
            assertEquals(why, home.str("exhausted"))
            // Its key is there: the budget is no reason to set one.
            assertEquals(null, home.str("unusable"))
            // The Clients page says the same of the chat's provider.
            val client =
                owner
                    .json("/api/clients")
                    .obj["clients"]!!
                    .jsonArray
                    .single { it.str("id") == chat }
            assertTrue("its monthly budget is used up (467 of 400 tokens)" in client.str("providerProblem")!!)

            // A higher budget, and the same conversation goes on.
            val raised = owner.postJson("/api/ai/providers/home/budget", """{"budgetTokens":100000}""")
            assertEquals("Home model may use 100k tokens a month; 467 are used.", raised.str("message"))
            assertEquals(
                null,
                owner
                    .json("/api/ai")
                    .obj
                    .home()
                    .str("exhausted"),
            )
            assertEquals(null, owner.conversation(conversation).str("closed"))
            val again = owner.post("/api/chat/conversations/$conversation/messages", """{"text":"Und wo noch?"}""")
            assertEquals(HttpStatusCode.Accepted, again.status)
            val more = owner.finished(conversation)
            assertEquals("860", more.str("inputTokens"))
            // The prices went with the budget's change: no estimate any more.
            assertEquals(null, more.str("cost"))
            assertEquals(
                "4",
                owner
                    .json("/api/ai")
                    .obj
                    .home()
                    .str("calls"),
            )

            // The counts lie in the data folder, beside the settings: not in the vault, and they hold no text.
            val counts = data.resolve("ai-usage.json").readText()
            assertTrue("\"home\"" in counts, counts)
            assertFalse("Arbeitsvertrag" in counts)
            assertFalse(vault.resolve(".chiro/ai-usage.json").exists())
        }

    @Test
    fun `a chat is as local as its provider, and making that provider local is yours to confirm`() =
        testApplication {
            chiro()
            startApplication()
            val owner = signedIn(vault, data)
            val chat = owner.chatAtHome()

            suspend fun listed() =
                owner
                    .json("/api/clients")
                    .obj["clients"]!!
                    .jsonArray
                    .single { it.str("id") == chat }

            fun entry() = ChatClient.of(service.snapshot!!).single { it.id == chat }
            val home = """"name":"Home model","baseUrl":"http://127.0.0.1:${model.address.port}/v1""""
            assertEquals(
                listOf("Home chat"),
                owner
                    .json("/api/ai")
                    .obj["providers"]!!
                    .jsonArray
                    .single { it.str("id") == "home" }
                    .obj["chats"]!!
                    .jsonArray
                    .map { it.jsonPrimitive.content },
            )

            // Set back to cloud, the chat follows at once: less reaches the model, so nothing to confirm.
            val stricter = owner.postJson("/api/ai/providers/home", """{$home,"trust":"cloud"}""")
            assertEquals("Saved Home model. Home chat is cloud now.", stricter.str("message"))
            assertEquals("cloud", entry().client.trust.wire)
            assertEquals("cloud", listed().str("trust"))
            assertEquals("open", listed().str("limit"))

            // Local again: the model would get text in clear, so chiro asks first and changes nothing until then.
            val asked = owner.post("/api/ai/providers/home", """{$home,"trust":"local"}""")
            assertEquals(HttpStatusCode.Conflict, asked.status)
            assertTrue("Home chat" in asked.bodyAsText() && "confirmation" in asked.bodyAsText(), asked.bodyAsText())
            assertEquals("cloud", listed().str("trust"))
            val looser = owner.postJson("/api/ai/providers/home", """{$home,"trust":"local","confirm":true}""")
            assertEquals("Saved Home model. Home chat is local now.", looser.str("message"))
            assertEquals("local", entry().client.trust.wire)
            assertEquals("ask", listed().str("limit"))

            // An entry edited by hand never outranks its provider, and never applies changes itself.
            owner.postJson("/api/ai/providers/home", """{$home,"trust":"cloud"}""")
            val file = vault.resolve("00-09 System/01 Chiro/clients.yaml")
            val edited = file.readText()
            val at = edited.indexOf("Home chat")
            file.writeText(
                edited.substring(0, at) +
                    edited
                        .substring(
                            at,
                        ).replaceFirst(
                            "trust: cloud",
                            "trust: local",
                        ).replaceFirst("write_mode: approve", "write_mode: auto"),
            )
            service.sync()
            assertEquals("local", entry().client.trust.wire)
            assertEquals("cloud", listed().str("trust"))
            assertEquals("open", listed().str("limit"))
            assertEquals("approve", listed().str("writeMode"))
        }

    private companion object {
        /** An invented key, as the environment would hold it. */
        const val KEY = "sk-invented-chat-key-0123456789"
    }
}
