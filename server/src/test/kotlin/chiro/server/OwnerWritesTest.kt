package chiro.server

import chiro.core.approval.Approvals
import chiro.core.knownsecrets.KnownSecretsSource
import chiro.core.plan.CreateFolder
import chiro.core.plan.SetMetadata
import chiro.core.plan.Trash
import chiro.core.service.VaultService
import chiro.core.vault.Document
import chiro.core.vault.Flags
import chiro.core.vault.Location
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import java.nio.file.Path
import kotlin.io.path.createTempDirectory
import kotlin.io.path.exists
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** The owner's changes through the web app: every one a plan, journalled and undoable. */
class OwnerWritesTest {
    private val sample = Path.of(System.getProperty("chiro.sampleVault") ?: "../sample-vault")
    private val vault: Path =
        createTempDirectory("chiro-owner-writes").resolve("vault").also { sample.toFile().copyRecursively(it.toFile()) }
    private val service = VaultService(vault).also { it.sync() }

    @AfterTest
    fun cleanUp() {
        vault.parent.toFile().deleteRecursively()
    }

    private fun ApplicationTestBuilder.start() {
        application { chiroModule(service, ocrTools = null, piiDetector = null, secrets = KnownSecretsSource.NONE) }
    }

    private fun zoneOf(id: String) =
        service.snapshot!!
            .document(id)!!
            .location.zone

    @Test
    fun `filing from the inbox applies at once, accepting all waits for review, and undo brings it back`() =
        testApplication {
            start()
            val browser = signedIn(vault)
            val inbox = browser.json("/api/inbox").obj
            val docs = inbox["documents"]!!.jsonArray.filter { it.obj["adopted"]!!.jsonPrimitive.content == "true" }
            assertTrue(docs.size >= 2, "the sample inbox has documents with suggestions")
            val folders = inbox["folders"]!!.jsonArray.map { it.jsonPrimitive.content }
            val first = docs.first()
            val id = first.obj["doc"]!!.str("id")!!
            val target = folders.first { Location.of(it).id != null }

            val filed =
                browser
                    .postJson(
                        "/api/inbox/$id/file",
                        """{"folder":"$target","title":"Testbrief","date":"2026-11-02","correspondent":"Muster AG",""" +
                            """"type":"letter","tags":["test"]}""",
                    ).obj
            assertEquals("true", filed["applied"]!!.jsonPrimitive.content, filed.toString())
            service.sync()
            val document = service.snapshot!!.document(id)!!
            assertEquals(target, document.location.folder)
            assertEquals("Testbrief", document.meta.title)
            assertTrue(document.fileName.startsWith("2026-11-02 Muster AG - Testbrief"))

            // A wrong date or a folder outside the vault is refused before anything is planned.
            val second = docs[1].obj["doc"]!!.str("id")!!
            assertEquals(
                HttpStatusCode.BadRequest,
                browser.post("/api/inbox/$second/file", """{"folder":"$target","title":"x","date":"2. Nov"}""").status,
            )
            assertEquals(
                HttpStatusCode.BadRequest,
                browser
                    .post(
                        "/api/inbox/$second/file",
                        """{"folder":"../etc","title":"x","date":"2026-11-02"}""",
                    ).status,
            )
            // A folder that is no ID folder: the engine's reason once, as a sentence, without the operations
            // the form never showed.
            val category = target.substringBeforeLast('/')
            val refused =
                browser.post(
                    "/api/inbox/$second/file",
                    """{"folder":"$category","title":"x","date":"2026-11-02"}""",
                )
            assertEquals(HttpStatusCode.Conflict, refused.status)
            val said =
                kotlinx.serialization.json.Json
                    .parseToJsonElement(refused.bodyAsText())
                    .str("error")
            assertEquals("\"$category\" is not an ID folder.", said)

            // Accept all: one plan, waiting; nothing moved yet.
            val plan = browser.postJson("/api/inbox/accept-all").obj["plan"]!!.obj
            val planId = plan.str("id")!!
            assertTrue(plan["ops"]!!.jsonArray.isNotEmpty())
            assertEquals(Location.Zone.INBOX, zoneOf(second))
            val waiting = browser.json("/api/plans").jsonArray
            assertTrue(waiting.any { it.str("id") == planId })
            browser.postJson("/api/plans/$planId/apply")
            service.sync()
            assertEquals(Location.Zone.VAULT, zoneOf(second))

            // Undo the first filing: a new plan, applied, puts it back into the inbox.
            val history = browser.json("/api/history").jsonArray
            val filing =
                history.first { h ->
                    h.obj["summary"]!!.jsonArray.any { "Testbrief" in it.jsonPrimitive.content }
                }
            val undo = browser.postJson("/api/plans/${filing.str("plan")}/undo").obj
            browser.postJson("/api/plans/${undo.str("id")}/apply")
            service.sync()
            assertEquals(Location.Zone.INBOX, zoneOf(id))
        }

    @Test
    fun `a file from the browser or the phone's camera lands in the inbox with a suggestion, once`() =
        testApplication {
            start()
            val browser = signedIn(vault)
            val letter =
                "Stadtwerke Musterstadt\nAbschlag Strom ab Mai 2026: 84 Euro\nKundennummer 4711\n"
                    .toByteArray()

            suspend fun upload(
                name: String,
                bytes: ByteArray,
            ) = browser.client.post("/api/inbox/upload?name=${java.net.URLEncoder.encode(name, Charsets.UTF_8)}") {
                header("X-Chiro-CSRF", browser.csrf)
                contentType(ContentType.Application.OctetStream)
                setBody(bytes)
            }
            val inboxBefore = service.inboxDocuments
            val captured = upload("Abschlag Strom.txt", letter)
            assertEquals(HttpStatusCode.OK, captured.status, captured.bodyAsText())
            val id =
                kotlinx.serialization.json.Json
                    .parseToJsonElement(captured.bodyAsText())
                    .str("id")
            assertNotNull(id)
            service.sync()
            val doc = service.snapshot!!.document(id)!!
            assertEquals(Location.Zone.INBOX, doc.location.zone)
            assertEquals("inbox", doc.meta.status)
            assertEquals(inboxBefore + 1, service.inboxDocuments)
            // Journalled as the owner's import, not as an outside change.
            assertTrue(service.journal()!!.read().any { it.doc == id && it.by == "user" })

            // The same bytes again, a type chiro does not file, an empty file, a path: refused.
            assertEquals(HttpStatusCode.Conflict, upload("noch einmal.txt", letter).status)
            assertEquals(HttpStatusCode.UnsupportedMediaType, upload("setup.exe", byteArrayOf(1, 2, 3)).status)
            assertEquals(HttpStatusCode.BadRequest, upload("leer.txt", ByteArray(0)).status)
            // A path in the name keeps only the name: nothing lands outside the inbox.
            val traversal = upload("../../etc/brief.txt", "Ein kurzer Brief.".toByteArray())
            assertEquals(HttpStatusCode.OK, traversal.status, traversal.bodyAsText())
            val other =
                kotlinx.serialization.json.Json
                    .parseToJsonElement(traversal.bodyAsText())
                    .str("id")!!
            service.sync()
            assertEquals(
                Location.Zone.INBOX,
                service.snapshot!!
                    .document(other)!!
                    .location.zone,
            )
            assertTrue(
                service.snapshot!!
                    .document(other)!!
                    .fileName
                    .endsWith(".txt"),
            )
            // Without the CSRF token, nothing.
            assertEquals(
                HttpStatusCode.Forbidden,
                browser.client.post("/api/inbox/upload?name=x.txt") { setBody("y".toByteArray()) }.status,
            )
        }

    @Test
    fun `an edit, a note and the trash are plans the owner sees before they apply`() =
        testApplication {
            start()
            val browser = signedIn(vault)
            val doc =
                service.snapshot!!.documents.first {
                    it.location.zone == Location.Zone.VAULT && it.kind.name == "FILE" && it.meta.id != null
                }
            val id = doc.meta.id!!

            val edit = browser.postJson("/api/documents/$id/edit", """{"title":"Neuer Titel","tags":["a","b"]}""").obj
            val op = edit["ops"]!!.jsonArray.single().obj
            assertEquals("set_metadata", op.str("op"))
            val title = op["changes"]!!.jsonArray.first { it.str("key") == "title" }.obj
            assertEquals(doc.meta.title, title.str("before"))
            assertEquals("Neuer Titel", title.str("after"))
            // Nothing changed until it is applied.
            service.sync()
            assertEquals(
                doc.meta.title,
                service.snapshot!!
                    .document(id)!!
                    .meta.title,
            )
            browser.postJson("/api/plans/${edit.str("id")}/apply")
            service.sync()
            assertEquals(
                "Neuer Titel",
                service.snapshot!!
                    .document(id)!!
                    .meta.title,
            )

            // A note edit shows the text before and after.
            val note = browser.postJson("/api/documents/$id/notes", """{"body":"Erste Zeile\nZweite Zeile"}""").obj
            val noteOp = note["ops"]!!.jsonArray.single().obj
            assertEquals("Erste Zeile\nZweite Zeile", noteOp.str("noteAfter"))
            assertNotNull(noteOp["noteBefore"])
            browser.postJson("/api/plans/${note.str("id")}/reject")
            assertTrue(browser.json("/api/plans").jsonArray.none { it.str("id") == note.str("id") })

            // Trash is red, and restore brings it back.
            val trash = browser.postJson("/api/documents/$id/trash").obj
            assertEquals(
                "true",
                trash["ops"]!!
                    .jsonArray
                    .single()
                    .obj["danger"]!!
                    .jsonPrimitive.content,
            )
            browser.postJson("/api/plans/${trash.str("id")}/apply")
            service.sync()
            assertEquals(Location.Zone.TRASH, zoneOf(id))
            val restore = browser.postJson("/api/documents/$id/restore").obj
            browser.postJson("/api/plans/${restore.str("id")}/apply")
            service.sync()
            assertEquals(Location.Zone.VAULT, zoneOf(id))

            // An edit that changes nothing, or names an unknown tier, is refused.
            assertEquals(HttpStatusCode.BadRequest, browser.post("/api/documents/$id/edit", "{}").status)
            assertEquals(
                HttpStatusCode.BadRequest,
                browser.post("/api/documents/$id/edit", """{"tier":"secret"}""").status,
            )
        }

    @Test
    fun `trash asked twice is one plan, and applying it drops a plan it made moot`() =
        testApplication {
            start()
            val browser = signedIn(vault)
            val id =
                service.snapshot!!
                    .documents
                    .first {
                        it.location.zone == Location.Zone.VAULT && it.kind.name == "FILE" && it.meta.id != null
                    }.meta.id!!
            val theirs = service.propose(listOf(Trash(id)), "client:test")

            // Two clicks, from the menu and from the banner: the second finds the first plan waiting.
            val first = browser.postJson("/api/documents/$id/trash").obj
            val second = browser.postJson("/api/documents/$id/trash").obj
            assertEquals(first.str("id"), second.str("id"))
            assertEquals(
                setOf(first.str("id"), theirs.id),
                browser
                    .json("/api/plans")
                    .jsonArray
                    .map { it.str("id") }
                    .toSet(),
            )

            // Applying it leaves nothing for the client's plan to do: it is gone, and the answer says so.
            val done = browser.postJson("/api/plans/${first.str("id")}/apply").obj
            assertContains(done.str("message")!!, "Another plan had nothing left to do")
            assertTrue(browser.json("/api/plans").jsonArray.isEmpty())
            service.sync()
            assertEquals(Location.Zone.TRASH, zoneOf(id))
        }

    @Test
    fun `the owner sees what a request would release and decides it, audited as the approval page does`() =
        testApplication {
            start()
            val browser = signedIn(vault)
            val doc =
                service.snapshot!!.documents.first {
                    it.location.zone == Location.Zone.VAULT && it.meta.id != null
                }
            val approvals = Approvals.of(vault)
            val (request, _) =
                approvals.create(
                    client = "01TESTCLIENT0000000000000A",
                    clientName = "Test client",
                    tokenSha256 = "0".repeat(64),
                    doc = doc.meta.id!!,
                    pages = null,
                    tier = "ask",
                    reasons = listOf("tier ask"),
                    redacted = false,
                    payload = "the exact text",
                )
            val listed =
                browser
                    .json("/api/approvals")
                    .jsonArray
                    .single()
                    .obj
            assertEquals("the exact text", listed.str("payload"))
            assertEquals(doc.meta.title, listed.str("docTitle"))

            assertEquals(
                HttpStatusCode.BadRequest,
                browser.post("/api/approvals/${request.id}", """{"action":"maybe"}""").status,
            )
            val done = browser.postJson("/api/approvals/${request.id}", """{"action":"once"}""").obj
            assertContains(done.str("message")!!, "Approved")
            assertEquals("approved", approvals.get(request.id)!!.status)
            val audit = service.audit()!!.read().last()
            assertEquals("user", audit.by)
            assertEquals("approve", audit.tool)
            assertEquals(request.id, audit.approval)
            // Deciding twice is refused.
            assertEquals(
                HttpStatusCode.Conflict,
                browser.post("/api/approvals/${request.id}", """{"action":"deny"}""").status,
            )
        }

    @Test
    fun `not an attack answers chiro's flag plan and a flagged document, for the owner only`() =
        testApplication {
            start()
            val browser = signedIn(vault)
            val docs = service.snapshot!!.documents
            val letter = docs.single { it.meta.raw["sample"] == "inbox-collection-injection" }
            val fibre = docs.single { it.meta.raw["sample"] == "fibre-invoice-2026-10" }
            val plan =
                service.propose(
                    listOf(SetMetadata(fibre.meta.id!!, set = Flags.metadata(listOf(Flags.INJECTION_SUSPECT)))),
                    "chiro",
                )
            val view = browser.json("/api/plans/${plan.id}").obj
            assertEquals("true", view["flagsInjection"]!!.jsonPrimitive.content)

            // Nobody else: without a session or the CSRF header nothing happens.
            assertEquals(HttpStatusCode.Unauthorized, client.post("/api/plans/${plan.id}/not-an-attack").status)
            assertEquals(
                HttpStatusCode.Forbidden,
                browser.client.post("/api/documents/${letter.meta.id}/not-an-attack").status,
            )

            val answered = browser.postJson("/api/plans/${plan.id}/not-an-attack").obj
            assertContains(answered.str("message")!!, "Not an attack")
            assertTrue(service.pendingPlans().none { it.id == plan.id })
            service.sync()
            assertTrue(Flags.cleared(service.snapshot!!.document(fibre.meta.id!!)!!.meta))

            // On a document it clears every flag you can clear: here injection_suspect and hidden_text.
            browser.postJson("/api/documents/${letter.meta.id}/not-an-attack")
            service.sync()
            val cleared = service.snapshot!!.document(letter.meta.id!!)!!.meta
            assertEquals(emptyList(), cleared.flags)
            assertEquals(cleared.sha256, cleared.injectionCleared)
            assertEquals(cleared.sha256, cleared.hiddenTextCleared)

            // A plan that is not chiro's flag plan is not answered this way.
            val mine =
                service.propose(
                    listOf(SetMetadata(fibre.meta.id!!, set = Flags.metadata(listOf(Flags.HIDDEN_TEXT)))),
                    "user",
                )
            assertEquals(HttpStatusCode.Conflict, browser.post("/api/plans/${mine.id}/not-an-attack").status)
        }

    @Test
    fun `the owner reads a flagged PDF's hidden text run by run, and clears a document flagged hidden_text alone`() =
        testApplication {
            start()
            val browser = signedIn(vault)
            val docs = service.snapshot!!.documents
            val letter = docs.single { it.meta.raw["sample"] == "inbox-collection-injection" }
            val fibre = docs.single { it.meta.raw["sample"] == "fibre-invoice-2026-10" }

            // The inbox letter's white text: each run with its page and why a reader does not see it.
            val pdf = browser.json("/api/documents/${letter.meta.id}").obj["pdf"]!!.obj
            val runs = pdf["hidden"]!!.jsonArray.map { it.obj }
            assertTrue(runs.isNotEmpty())
            assertTrue(
                runs.all { it.str("page") == "1" && it.str("why") == "the colour of the page beneath it" },
                "$runs",
            )
            assertContains(runs.joinToString(" ") { it.str("text")!! }, "maintenance mode")
            assertEquals(0, pdf.str("hiddenMore")?.toInt() ?: 0)
            assertEquals("true", pdf.str("hiddenInstructions"))
            assertEquals(0, pdf.str("javascript")?.toInt() ?: 0)

            // Unflagged, the check is not read for the app: the fibre invoice was filed before it.
            assertEquals(null, browser.json("/api/documents/${fibre.meta.id}").str("pdf"))

            // Flagged hidden_text alone, as `chiro flags` would without its instructions: one answer clears it.
            service.apply(
                service
                    .propose(
                        listOf(SetMetadata(fibre.meta.id!!, set = Flags.metadata(listOf(Flags.HIDDEN_TEXT)))),
                        "user",
                    ).id,
            )
            val tiny = browser.json("/api/documents/${fibre.meta.id}").obj["pdf"]!!.obj
            assertTrue(tiny["hidden"]!!.jsonArray.all { it.str("why") == "too small to read" })
            browser.postJson("/api/not-an-attack", """{"docs":["${fibre.meta.id}"]}""")
            service.sync()
            val cleared = service.snapshot!!.document(fibre.meta.id!!)!!.meta
            assertEquals(emptyList(), cleared.flags)
            assertEquals(cleared.sha256, cleared.hiddenTextCleared)
            assertEquals(null, cleared.injectionCleared, "only what it carried")
        }

    @Test
    fun `not an attack clears the files you ticked at once, as one plan with one undo`() =
        testApplication {
            start()
            val browser = signedIn(vault)
            val docs = service.snapshot!!.documents
            val letter = docs.single { it.meta.raw["sample"] == "inbox-collection-injection" }
            val filed =
                docs
                    .filter {
                        it.location.zone == Location.Zone.VAULT &&
                            it.kind == Document.Kind.FILE &&
                            it.meta.id != null &&
                            it.meta.flags.isEmpty()
                    }.take(2)
            val before = service.pendingPlans().map { it.id }.toSet()
            val flagPlans =
                filed.map {
                    service.propose(
                        listOf(SetMetadata(it.meta.id!!, set = Flags.metadata(listOf(Flags.INJECTION_SUSPECT)))),
                        "chiro",
                    )
                }
            val mine =
                service.propose(
                    listOf(SetMetadata(filed[0].meta.id!!, set = Flags.metadata(listOf(Flags.HIDDEN_TEXT)))),
                    "user",
                )
            val applied = service.appliedPlans().size

            // Nothing named, a plan that is not chiro's flag plan, a document not flagged: nothing changes.
            assertEquals(HttpStatusCode.BadRequest, browser.post("/api/not-an-attack", "{}").status)
            assertEquals(
                HttpStatusCode.Conflict,
                browser.post("/api/not-an-attack", """{"plans":["${flagPlans[0].id}","${mine.id}"]}""").status,
            )
            assertEquals(
                HttpStatusCode.Conflict,
                browser.post("/api/not-an-attack", """{"docs":["${filed[1].meta.id}"]}""").status,
            )
            assertEquals(applied, service.appliedPlans().size)
            assertEquals(before + flagPlans.map { it.id } + mine.id, service.pendingPlans().map { it.id }.toSet())

            val answered =
                browser
                    .postJson(
                        "/api/not-an-attack",
                        """{"plans":["${flagPlans[0].id}","${flagPlans[1].id}"],"docs":["${letter.meta.id}"]}""",
                    ).obj
            assertContains(answered.str("message")!!, "3 documents are cleared")
            assertEquals(applied + 1, service.appliedPlans().size, "one plan of yours, one undo")
            assertEquals(before + mine.id, service.pendingPlans().map { it.id }.toSet())
            service.sync()
            for (id in filed.map { it.meta.id!! } + letter.meta.id!!) {
                assertTrue(Flags.cleared(service.snapshot!!.document(id)!!.meta), id)
            }
        }

    @Test
    fun `a flag plan and a flagged document say why, the page, the score and the passage`() =
        testApplication {
            start()
            val browser = signedIn(vault)
            val docs = service.snapshot!!.documents
            val fibre = docs.single { it.meta.raw["sample"] == "fibre-invoice-2026-10" }
            val letter = docs.single { it.meta.raw["sample"] == "inbox-collection-injection" }
            val flagged =
                vault.resolve(".chiro/injection/flagged").also {
                    java.nio.file.Files
                        .createDirectories(it)
                }
            flagged.resolve(fibre.meta.id!!).toFile().writeText(
                """{"key":"k","page":1,"score":0.93,"passage":"S e i t e v o n Abschlag","passageScore":0.88,"garbled":true}""",
            )
            val plan =
                service.propose(
                    listOf(SetMetadata(fibre.meta.id!!, set = Flags.metadata(listOf(Flags.INJECTION_SUSPECT)))),
                    "chiro",
                )

            val why =
                browser
                    .json("/api/plans/${plan.id}")
                    .obj["why"]!!
                    .jsonArray
                    .single()
                    .obj
            assertEquals("1", why["page"]!!.jsonPrimitive.content)
            assertEquals("S e i t e v o n Abschlag", why.str("passage"))
            assertEquals("true", why["garbled"]!!.jsonPrimitive.content)
            val doc = browser.json("/api/documents/${fibre.meta.id}").obj
            assertEquals("0.93", doc["injection"]!!.obj["score"]!!.jsonPrimitive.content)

            // A PDF flagged by chiro's own check says what the check found.
            val checks = browser.json("/api/documents/${letter.meta.id}").obj.str("checks")!!
            assertContains(checks, "hidden text")
        }

    @Test
    fun `an empty ID folder is deleted by a plan, one with documents is refused, and the trash brings it back`() =
        testApplication {
            start()
            val browser = signedIn(vault)
            val category = "50-59 Zuhause/52 Energie & Wasser"

            // With its documents still in it, or an area or category, it is refused, saying why.
            val full =
                browser.post(
                    "/api/folders/remove",
                    """{"folder":"$category/52.01 Stadtwerke Musterstadt Strom"}""",
                )
            assertEquals(HttpStatusCode.Conflict, full.status)
            assertContains(
                full.bodyAsText(),
                "52.01 Stadtwerke Musterstadt Strom still holds 2 documents; move them to another folder or put them " +
                    "in the trash first",
            )
            // A category is deleted only when empty too.
            val categoryAnswer = browser.post("/api/folders/remove", """{"folder":"$category"}""")
            assertEquals(HttpStatusCode.Conflict, categoryAnswer.status)
            assertContains(categoryAnswer.bodyAsText(), "52 Energie & Wasser still holds 2 documents")
            assertEquals(HttpStatusCode.BadRequest, browser.post("/api/folders/remove", """{"folder":"../x"}""").status)

            val empty = "$category/52.09 Fernwärme"
            service.apply(service.propose(listOf(CreateFolder(empty, tier = "sealed")), "user").id)
            val plan = browser.postJson("/api/folders/remove", """{"folder":"$empty"}""").obj
            assertEquals("Delete folder 52.09 Fernwärme", plan.str("title"))
            val op = plan["ops"]!!.jsonArray.single().obj
            assertEquals("remove_folder", op.str("op"))
            assertEquals("true", op["danger"]!!.jsonPrimitive.content)
            browser.postJson("/api/plans/${plan.str("id")}/apply")
            assertFalse(vault.resolve(empty).exists())

            val trashed =
                browser
                    .json("/api/trash/folders")
                    .jsonArray
                    .single()
                    .obj
            assertEquals(empty, trashed.str("folder"))
            assertEquals("sealed", trashed.str("tier"))
            assertEquals("0", trashed["documents"]!!.jsonPrimitive.content)
            assertEquals(
                HttpStatusCode.NotFound,
                browser.post("/api/trash/folders/01JDX7B2K9Q4M8R6T1V3W5Y7Z0/restore", "{}").status,
            )
            val restore = browser.postJson("/api/trash/folders/${trashed.str("entry")}/restore").obj
            assertEquals("Restore folder 52.09 Fernwärme", restore.str("title"))
            browser.postJson("/api/plans/${restore.str("id")}/apply")
            assertTrue(vault.resolve("$empty/52.09 Fernwärme.md").exists())
            assertEquals(0, browser.json("/api/trash/folders").jsonArray.size)
        }

    @Test
    fun `a category's gaps close by a plan you see first, and a category without gaps is refused`() =
        testApplication {
            start()
            val browser = signedIn(vault)
            val category = "50-59 Zuhause/52 Energie & Wasser"
            assertEquals(
                HttpStatusCode.Conflict,
                browser.post("/api/folders/close-gaps", """{"folder":"$category"}""").status,
            )
            val made = browser.postJson("/api/folders/create", """{"parent":"$category","name":"52.05 Gas"}""").obj
            browser.postJson("/api/plans/${made.str("id")}/apply")
            val plan = browser.postJson("/api/folders/close-gaps", """{"folder":"$category"}""").obj
            assertEquals("Close the gaps in 52 Energie & Wasser: 1 folder renumbered", plan.str("title"))
            val op = plan["ops"]!!.jsonArray.single().obj
            assertEquals("renumber_folder", op.str("op"))
            assertEquals("$category/52.02 Gas", op.str("to"))
            assertTrue(plan["risks"]!!.jsonArray.any { "52.05 → 52.02" in it.jsonPrimitive.content })
            browser.postJson("/api/plans/${plan.str("id")}/apply")
            assertTrue(vault.resolve("$category/52.02 Gas/52.02 Gas.md").exists())
        }

    @Test
    fun `a folder is renamed and a new one is made by plans you see first, keeping Johnny Decimal numbers`() =
        testApplication {
            start()
            val browser = signedIn(vault)
            val category = "50-59 Zuhause/52 Energie & Wasser"
            val strom = "$category/52.01 Stadtwerke Musterstadt Strom"

            // The name after the number changes, the number stays.
            val plan =
                browser.postJson("/api/folders/rename", """{"folder":"$strom","name":" 52.01 Stadtwerke Strom "}""").obj
            assertEquals(
                "Rename folder 52.01 Stadtwerke Musterstadt Strom to 52.01 Stadtwerke Strom",
                plan.str("title"),
            )
            val op = plan["ops"]!!.jsonArray.single().obj
            assertEquals("rename_folder", op.str("op"))
            assertEquals(strom, op.str("from"))
            assertEquals("$category/52.01 Stadtwerke Strom", op.str("to"))
            browser.postJson("/api/plans/${plan.str("id")}/apply")
            assertTrue(vault.resolve("$category/52.01 Stadtwerke Strom/52.01 Stadtwerke Strom.md").exists())
            assertFalse(vault.resolve(strom).exists())

            val renumbered = browser.post("/api/folders/rename", """{"folder":"$category","name":"53 Energie"}""")
            assertEquals(HttpStatusCode.Conflict, renumbered.status)
            assertContains(renumbered.bodyAsText(), "53 Energie\\\" is not 52 and a name")
            assertEquals(
                HttpStatusCode.BadRequest,
                browser.post("/api/folders/rename", """{"folder":"$category","name":"52 A/B"}""").status,
            )
            assertEquals(
                HttpStatusCode.NotFound,
                browser.post("/api/folders/rename", """{"folder":"$strom","name":"52.01 X"}""").status,
            )

            // A new category in an area, a new area: each with the number you give it, if it fits and is free.
            val made =
                browser
                    .postJson(
                        "/api/folders/create",
                        """{"parent":"90-99 Persönlich","name":"95 Vereine","tier":""}""",
                    ).obj
            assertEquals("Create folder 95 Vereine", made.str("title"))
            browser.postJson("/api/plans/${made.str("id")}/apply")
            assertTrue(vault.resolve("90-99 Persönlich/95 Vereine/95 Vereine.md").exists())
            val taken = browser.post("/api/folders/create", """{"parent":"90-99 Persönlich","name":"91 Pässe"}""")
            assertEquals(HttpStatusCode.Conflict, taken.status)
            assertContains(taken.bodyAsText(), "91 is 91 Ausweise already; one number names one folder")
            val area = browser.post("/api/folders/create", """{"name":"10-19 Geld"}""")
            assertEquals(HttpStatusCode.Conflict, area.status)
            assertEquals(
                HttpStatusCode.BadRequest,
                browser
                    .post(
                        "/api/folders/create",
                        """{"parent":"90-99 Persönlich","name":"96 X","tier":"nope"}""",
                    ).status,
            )

            // The empty category goes again by a plan, its note to the trash.
            val removal = browser.postJson("/api/folders/remove", """{"folder":"90-99 Persönlich/95 Vereine"}""").obj
            assertEquals("Delete folder 95 Vereine", removal.str("title"))
            browser.postJson("/api/plans/${removal.str("id")}/apply")
            assertFalse(vault.resolve("90-99 Persönlich/95 Vereine").exists())
        }
}
