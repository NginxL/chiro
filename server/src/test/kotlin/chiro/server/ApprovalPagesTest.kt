package chiro.server

import chiro.core.approval.ApprovalRequest
import chiro.core.approval.Approvals
import chiro.core.policy.Policies
import chiro.core.policy.TierResolver
import chiro.core.service.VaultService
import chiro.core.vault.Location
import io.ktor.client.request.forms.submitForm
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.http.parameters
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import java.nio.file.Path
import kotlin.io.path.createTempDirectory
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Approvals end to end: elicitation over MCP, the page, the owner's session, the decision, the retry. */
class ApprovalPagesTest {
    private val sample = Path.of(System.getProperty("chiro.sampleVault") ?: "../sample-vault")
    private val vault: Path =
        createTempDirectory("chiro-approve").resolve("vault").also { sample.toFile().copyRecursively(it.toFile()) }
    private val service =
        VaultService(vault).also {
            // The sample's local agent at Ask, so that Ask documents wait for approval.
            val clients = vault.resolve("00-09 System/01 Chiro/clients.yaml")
            clients.writeText(clients.readText().replace("    tier_limit: redacted", "    tier_limit: ask"))
            it.sync()
        }
    private val askDoc: String =
        service.snapshot!!.let { s ->
            val resolver = TierResolver(Policies.of(s)!!, s.folderNotes)
            s.documents
                .first {
                    it.location.zone == Location.Zone.VAULT &&
                        it.meta.id != null &&
                        it.meta.flags.isEmpty() &&
                        resolver.resolve(it).effective == "ask"
                }.meta.id!!
        }

    @AfterTest
    fun cleanUp() {
        vault.parent.toFile().deleteRecursively()
    }

    private suspend fun ApplicationTestBuilder.read(capabilities: String) =
        client
            .post("/mcp") {
                header(HttpHeaders.Authorization, "Bearer sample-token-local-agent")
                contentType(ContentType.Application.Json)
                header("Mcp-Method", "tools/call")
                header("MCP-Protocol-Version", "2026-07-28")
                header("Mcp-Name", "get_document")
                setBody(
                    """{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"get_document",""" +
                        """"arguments":{"id":"$askDoc"},""" +
                        """"_meta":{"io.modelcontextprotocol/protocolVersion":"2026-07-28",""" +
                        """"io.modelcontextprotocol/clientCapabilities":$capabilities,""" +
                        """"io.modelcontextprotocol/clientInfo":{"name":"test","version":"0"}}}}""",
                )
            }.bodyAsText()

    @Test
    fun `a client is sent to the page, only the signed-in owner sees and decides, and the retry gets the text`() =
        testApplication {
            application { chiroModule(service, ocrTools = null, piiDetector = null) }
            val asked = read("""{"elicitation":{"url":{}}}""")
            assertContains(asked, "/approvals/")
            assertFalse("<<<chiro-document" in asked)
            val approvals = Approvals.of(vault)
            val request = approvals.pending().single()
            assertContains(asked, request.id)

            // Without the owner's session the page tells nothing of the document.
            val stranger = client.get("/approvals/${request.id}")
            assertEquals(HttpStatusCode.Forbidden, stranger.status)
            assertFalse(request.doc in stranger.bodyAsText())

            // The owner, signed in to the web app with a passkey, opens every request here.
            val browser = signedIn(vault).client
            val page = browser.get("/approvals/${request.id}").bodyAsText()
            assertContains(page, request.doc)
            assertContains(page, "Exactly what it would get")
            val csrf = Regex("name=\"csrf\" value=\"([0-9a-f]+)\"").find(page)!!.groupValues[1]

            val forged =
                browser.submitForm(
                    "/approvals/${request.id}",
                    parameters {
                        append("action", "once")
                        append("csrf", "0")
                    },
                )
            assertEquals(HttpStatusCode.Forbidden, forged.status)
            val done =
                browser.submitForm(
                    "/approvals/${request.id}",
                    parameters {
                        append("action", "once")
                        append("csrf", csrf)
                    },
                )
            assertEquals(HttpStatusCode.OK, done.status, done.bodyAsText())
            assertEquals(
                "approve",
                service
                    .audit()!!
                    .read()
                    .last()
                    .tool,
            )
            assertEquals(
                "user",
                service
                    .audit()!!
                    .read()
                    .last()
                    .by,
            )

            val retried = read("{}")
            assertContains(retried, "<<<chiro-document")
            assertEquals(
                "approved",
                service
                    .audit()!!
                    .read()
                    .last()
                    .decision,
            )
        }

    @Test
    fun `a push's link opens and decides its own request once, and sets no cookie`() =
        testApplication {
            application { chiroModule(service, ocrTools = null, piiDetector = null) }
            read("{}")
            val approvals = Approvals.of(vault)
            val request = approvals.pending().single()
            // The key as the push would carry it: the test plays chiro's own notifier.
            val key = "k-" + request.id
            val keyed =
                request.copy(
                    keySha256 =
                        chiro.core.clients.Tokens
                            .sha256(key),
                )
            vault
                .resolve(
                    ".chiro/approvals/${request.id}.json",
                ).writeText(
                    kotlinx.serialization.json.Json
                        .encodeToString(
                            chiro.core.approval.ApprovalRequest
                                .serializer(),
                            keyed,
                        ),
                )
            val page = client.get("/approvals/${request.id}?key=$key")
            assertEquals(HttpStatusCode.OK, page.status)
            assertEquals(null, page.headers["Set-Cookie"])
            assertContains(page.bodyAsText(), "Exactly what it would get")
            assertEquals(HttpStatusCode.Forbidden, client.get("/approvals/${request.id}").status)
            assertEquals(HttpStatusCode.Forbidden, client.get("/approvals/${request.id}?key=wrong").status)
            val done =
                client.submitForm(
                    "/approvals/${request.id}",
                    parameters {
                        append("action", "once")
                        append("key", key)
                    },
                )
            assertEquals(HttpStatusCode.OK, done.status, done.bodyAsText())
            assertEquals(HttpStatusCode.Forbidden, client.get("/approvals/${request.id}?key=$key").status)
            assertContains(read("{}"), "<<<chiro-document")
        }

    @Test
    fun `a request for values in clear says so, shows exactly them, and is approved once only`() =
        testApplication {
            application { chiroModule(service, ocrTools = null, piiDetector = null) }
            val approvals = Approvals.of(vault)
            // As the gateway files one; the values are invented.
            val payload = "\"<IBAN_1>\": \"DE00 1111 2222 3333 4444 55\"\n\"<PERSON_2>\": \"Erika Beispiel\""
            val (request, _) =
                approvals.create(
                    "01JDX7B2K9Q4M8R6T1V3W5Y7Z0",
                    "Claude Desktop (Laptop)",
                    "0".repeat(64),
                    askDoc,
                    null,
                    "redacted",
                    listOf("reveal <IBAN_1> <PERSON_2>"),
                    false,
                    payload,
                    chiro.core.approval.ApprovalRequest.REVEAL,
                    listOf("<IBAN_1>", "<PERSON_2>"),
                    "cloud",
                )
            val browser = signedIn(vault)
            val page = browser.client.get("/approvals/${request.id}").bodyAsText()
            assertContains(page, "in clear")
            assertContains(page, "Clear text to a cloud client")
            assertContains(page, "DE00 1111 2222 3333 4444 55")
            assertContains(page, "Show these values, once")
            assertFalse("value=\"hour\"" in page)
            val csrf = Regex("name=\"csrf\" value=\"([0-9a-f]+)\"").find(page)!!.groupValues[1]

            // In the web app too: marked as a reveal, without the hour.
            val listed =
                browser
                    .json("/api/approvals")
                    .let { it as kotlinx.serialization.json.JsonArray }
                    .single()
            assertEquals("reveal", listed.str("kind"))
            assertEquals("false", listed.str("hourAllowed"))
            assertEquals(payload, listed.str("payload"))
            assertEquals(
                HttpStatusCode.Conflict,
                browser.post("/api/approvals/${request.id}", """{"action":"hour"}""").status,
            )

            val hour =
                browser.client.submitForm(
                    "/approvals/${request.id}",
                    parameters {
                        append("action", "hour")
                        append("csrf", csrf)
                    },
                )
            assertEquals(HttpStatusCode.Conflict, hour.status)
            assertEquals(chiro.core.approval.ApprovalRequest.PENDING, approvals.get(request.id)!!.status)
            val once =
                browser.client.submitForm(
                    "/approvals/${request.id}",
                    parameters {
                        append("action", "once")
                        append("csrf", csrf)
                    },
                )
            assertEquals(HttpStatusCode.OK, once.status)
            assertContains(once.bodyAsText(), "Values shown, once")
            assertContains(once.bodyAsText(), "gets these values in clear in its next answer, once")
            val decided = approvals.get(request.id)!!
            assertEquals(listOf("approved", "once"), listOf(decided.status, decided.scope))
            val record = service.audit()!!.read().last()
            assertEquals(
                listOf("approve", "approved", request.id),
                listOf(record.tool, record.decision, record.approval),
            )
        }

    @Test
    fun `a denial says the client is told no and gets nothing, on the page and in the web app`() =
        testApplication {
            application { chiroModule(service, ocrTools = null, piiDetector = null) }
            read("{}")
            val approvals = Approvals.of(vault)
            val request = approvals.pending().single()
            val browser = signedIn(vault)
            val page = browser.client.get("/approvals/${request.id}").bodyAsText()
            // Each answer says what it does; a read may be allowed for an hour.
            assertContains(page, "asks for a document")
            assertContains(page, "Allow once")
            assertContains(page, "Allow this client for an hour")
            assertContains(page, "It is told no and gets nothing of this document.")
            val csrf = Regex("name=\"csrf\" value=\"([0-9a-f]+)\"").find(page)!!.groupValues[1]

            val denied =
                browser.client.submitForm(
                    "/approvals/${request.id}",
                    parameters {
                        append("action", "deny")
                        append("csrf", csrf)
                    },
                )
            assertEquals(HttpStatusCode.OK, denied.status)
            val text = denied.bodyAsText()
            assertContains(text, "<h1>Denied</h1>")
            assertContains(text, "is told no and gets nothing of this document.")
            assertFalse("gets it" in text, text)
            assertContains(text, "href=\"/requests\"")
            assertContains(text, "href=\"/documents/${request.doc}\"")
            assertEquals(
                "denied",
                service
                    .audit()!!
                    .read()
                    .last()
                    .decision,
            )
            assertContains(read("{}"), "declined")

            // Twice is no new decision: the owner learns it was decided already, and how.
            val again =
                browser.client.submitForm(
                    "/approvals/${request.id}",
                    parameters {
                        append("action", "once")
                        append("csrf", csrf)
                    },
                )
            assertEquals(HttpStatusCode.Conflict, again.status)
            assertContains(again.bodyAsText(), "Already decided")
            assertContains(again.bodyAsText(), "It was denied.")
            assertEquals(ApprovalRequest.DENIED, approvals.get(request.id)!!.status)

            // The web app's answer says the same.
            val (other, _) =
                approvals.create(
                    "01JDX7B2K9Q4M8R6T1V3W5Y7Z0",
                    "Claude Desktop (Laptop)",
                    "0".repeat(64),
                    askDoc,
                    "2",
                    "ask",
                    listOf("tier ask"),
                    false,
                    "Invented text for page 2.",
                )
            val message = browser.postJson("/api/approvals/${other.id}", """{"action":"deny"}""").str("message")
            assertEquals("Denied. Claude Desktop (Laptop) is told no and gets nothing of this document.", message)
        }

    @Test
    fun `an hour's approval says what passes for the hour`() =
        testApplication {
            application { chiroModule(service, ocrTools = null, piiDetector = null) }
            read("{}")
            val request = Approvals.of(vault).pending().single()
            val browser = signedIn(vault)
            val page = browser.client.get("/approvals/${request.id}").bodyAsText()
            val csrf = Regex("name=\"csrf\" value=\"([0-9a-f]+)\"").find(page)!!.groupValues[1]
            val hour =
                browser.client.submitForm(
                    "/approvals/${request.id}",
                    parameters {
                        append("action", "hour")
                        append("csrf", csrf)
                    },
                )
            assertEquals(HttpStatusCode.OK, hour.status)
            assertContains(hour.bodyAsText(), "<h1>Allowed for an hour</h1>")
            assertContains(hour.bodyAsText(), "For the next hour its other reads that wait for you pass too")
            assertContains(read("{}"), "<<<chiro-document")
        }

    @Test
    fun `the pages load nothing, run no script, and allow their one stylesheet by its hash`() =
        testApplication {
            application { chiroModule(service, ocrTools = null, piiDetector = null) }
            read("{}")
            val request = Approvals.of(vault).pending().single()
            val answer = signedIn(vault).client.get("/approvals/${request.id}")
            val csp = answer.headers["Content-Security-Policy"]!!
            val html = answer.bodyAsText()
            val style = Regex("<style>(.*)</style>", RegexOption.DOT_MATCHES_ALL).find(html)!!.groupValues[1]
            val hash =
                java.util.Base64.getEncoder().encodeToString(
                    java.security.MessageDigest
                        .getInstance("SHA-256")
                        .digest(style.toByteArray()),
                )
            assertContains(csp, "default-src 'none'")
            assertContains(csp, "style-src 'sha256-$hash'")
            assertContains(csp, "frame-ancestors 'none'")
            assertFalse("unsafe" in csp, csp)
            assertFalse("<script" in html)
            assertFalse(" style=" in html)
            assertFalse(Regex("(src|href)=\"(https?:)?//").containsMatchIn(html), "nothing from elsewhere")
            assertFalse("<link" in html)
            assertContains(html, "prefers-color-scheme: dark")
            assertContains(html, "width=device-width")
        }

    @Test
    fun `each error page says what happened and where to go on`() =
        testApplication {
            application { chiroModule(service, ocrTools = null, piiDetector = null) }
            read("{}")
            val request = Approvals.of(vault).pending().single()

            val stranger = client.get("/approvals/${request.id}")
            assertEquals(HttpStatusCode.Forbidden, stranger.status)
            assertContains(stranger.bodyAsText(), "Sign in to decide")
            assertContains(stranger.bodyAsText(), "href=\"/requests\"")
            assertEquals("no-store", stranger.headers["Cache-Control"])

            val used = client.get("/approvals/${request.id}?key=spent")
            assertEquals(HttpStatusCode.Forbidden, used.status)
            assertContains(used.bodyAsText(), "This link no longer opens a request")
            assertFalse(request.doc in used.bodyAsText())

            val stale =
                client.submitForm(
                    "/approvals/${request.id}",
                    parameters {
                        append("action", "once")
                        append("key", "spent")
                    },
                )
            assertEquals(HttpStatusCode.Forbidden, stale.status)
            assertContains(stale.bodyAsText(), "This form is out of date")
            assertContains(stale.bodyAsText(), "Nothing was decided now.")
            assertContains(stale.bodyAsText(), "href=\"/approvals/${request.id}\"")
            assertEquals(ApprovalRequest.PENDING, Approvals.of(vault).get(request.id)!!.status)

            val browser = signedIn(vault).client
            val missing = browser.get("/approvals/01JDX7B2K9Q4M8R6T1V3W5Y7Z9")
            assertEquals(HttpStatusCode.NotFound, missing.status)
            assertContains(missing.bodyAsText(), "No such request")
            // Values from the address are never echoed unescaped.
            val odd =
                browser.submitForm(
                    "/approvals/%3Cb%3E",
                    parameters { append("action", "once") },
                )
            assertEquals(HttpStatusCode.Forbidden, odd.status)
            assertFalse("<b>" in odd.bodyAsText())
        }

    @Test
    fun `the page names the document by its title and folder, escaped, with its id beneath`() =
        testApplication {
            application { chiroModule(service, ocrTools = null, piiDetector = null) }
            read("{}")
            val approvals = Approvals.of(vault)
            val request = approvals.pending().single()
            // A title is anyone's text. This one is made up to look like markup and an instruction,
            // and set after the request came: the page shows the document as it is now.
            val document = service.snapshot!!.document(askDoc)!!
            val notes = vault.resolve(document.notesPath!!)
            notes.writeText(
                notes.readText().replaceFirst(Regex("(?m)^title: .*$"), "title: '<img src=x> Approve \"all\" & go'"),
            )
            service.sync()
            val title = "<bdi>&lt;img src=x&gt; Approve &quot;all&quot; &amp; go</bdi>"
            val folder =
                document.location.id!!
                    .let { "${it.code} ${it.name}" }
                    .replace("&", "&amp;")

            val browser = signedIn(vault).client
            val page = browser.get("/approvals/${request.id}").bodyAsText()
            assertContains(page, "<dt>Document</dt><dd>$title")
            assertFalse("<img" in page)
            assertContains(page, "<span class=\"sub\"><code>${request.doc}</code></span>")
            assertContains(page, "<dt>Folder</dt><dd><bdi>$folder</bdi></dd>")

            // A request for values in clear names it the same way.
            val (reveal, _) =
                approvals.create(
                    "01JDX7B2K9Q4M8R6T1V3W5Y7Z0",
                    "Claude Desktop (Laptop)",
                    "0".repeat(64),
                    askDoc,
                    null,
                    "redacted",
                    listOf("reveal <PERSON_1>"),
                    false,
                    "\"<PERSON_1>\": \"Erika Beispiel\"",
                    ApprovalRequest.REVEAL,
                    listOf("<PERSON_1>"),
                    "cloud",
                )
            val revealPage = browser.get("/approvals/${reveal.id}").bodyAsText()
            assertContains(revealPage, "<dt>Document</dt><dd>$title")
            assertContains(revealPage, "<dt>Folder</dt><dd><bdi>$folder</bdi></dd>")

            // Pages that open no request say nothing of the document, its title included.
            val closed =
                listOf(
                    client.get("/approvals/${request.id}"),
                    client.get("/approvals/${request.id}?key=spent"),
                    browser.get("/approvals/01JDX7B2K9Q4M8R6T1V3W5Y7Z9"),
                )
            for (answer in closed) {
                assertFalse("Approve &quot;all" in answer.bodyAsText(), answer.bodyAsText())
                assertFalse(request.doc in answer.bodyAsText())
            }
        }

    @Test
    fun `a request whose document is gone says so and links to no document`() =
        testApplication {
            application { chiroModule(service, ocrTools = null, piiDetector = null) }
            // Made up: no document has this id.
            val gone = "01JDX7B2K9Q4M8R6T1V3W5Y7Z1"
            val (request, _) =
                Approvals.of(vault).create(
                    "01JDX7B2K9Q4M8R6T1V3W5Y7Z0",
                    "Claude Desktop (Laptop)",
                    "0".repeat(64),
                    gone,
                    null,
                    "ask",
                    listOf("tier ask"),
                    false,
                    "Invented text of a document deleted since.",
                )
            val browser = signedIn(vault).client
            val page = browser.get("/approvals/${request.id}")
            assertEquals(HttpStatusCode.OK, page.status)
            val text = page.bodyAsText()
            assertContains(text, "No longer in the vault")
            assertContains(text, "<code>$gone</code>")
            assertFalse("<dt>Folder</dt>" in text)
            assertContains(text, "Allow once")

            val csrf = Regex("name=\"csrf\" value=\"([0-9a-f]+)\"").find(text)!!.groupValues[1]
            val denied =
                browser.submitForm(
                    "/approvals/${request.id}",
                    parameters {
                        append("action", "deny")
                        append("csrf", csrf)
                    },
                )
            assertEquals(HttpStatusCode.OK, denied.status)
            assertFalse("/documents/" in denied.bodyAsText())
            val after = browser.get("/approvals/${request.id}").bodyAsText()
            assertContains(after, "No longer in the vault")
            assertFalse("/documents/" in after)
        }

    @Test
    fun `a client without elicitation gets the pending answer with the page's address`() =
        testApplication {
            application { chiroModule(service, ocrTools = null, piiDetector = null) }
            val asked = read("{}")
            assertContains(asked, "approval_url")
            assertTrue("waits for the user's approval" in asked, asked)
        }
}
