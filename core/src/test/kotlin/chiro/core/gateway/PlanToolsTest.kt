package chiro.core.gateway

import chiro.core.approval.ApprovalRequest
import chiro.core.approval.Notifier
import chiro.core.clients.ClientRegistry
import chiro.core.clients.WriteMode
import chiro.core.plan.CreateNote
import chiro.core.plan.Plan
import chiro.core.policy.Policies
import chiro.core.policy.TierResolver
import chiro.core.service.VaultService
import chiro.core.vault.Document
import chiro.core.vault.Location
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import java.nio.file.Path
import kotlin.io.path.createTempDirectory
import kotlin.io.path.readText
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** AI writes through plans: proposed, never applied by a client; only what it may see and read. */
class PlanToolsTest {
    private val sample = Path.of(System.getProperty("chiro.sampleVault") ?: "../sample-vault")
    private val vault: Path =
        createTempDirectory("chiro-plans").resolve("vault").also { sample.toFile().copyRecursively(it.toFile()) }
    private val service = VaultService(vault).also { it.sync() }
    private val announced = mutableListOf<String>()
    private val gateway =
        Gateway(
            service,
            notifier =
                object : Notifier {
                    override fun approvalWaiting(
                        request: ApprovalRequest,
                        link: String,
                    ) = Unit

                    override fun planProposed(
                        plan: Plan,
                        clientName: String,
                    ) {
                        announced += plan.id
                    }
                },
        )
    private val registry = ClientRegistry.of(service.snapshot!!)
    private val readOnly = registry.clients.single { it.name.startsWith("Claude Desktop") }
    private val writer = readOnly.copy(writeMode = WriteMode.APPROVE)
    private val other =
        registry.clients
            .single {
                it.name.startsWith(
                    "Lokaler Agent",
                )
            }.copy(writeMode = WriteMode.APPROVE)
    private val policies = Policies.of(service.snapshot!!)!!
    private val resolver = TierResolver(policies, service.snapshot!!.folderNotes)
    private val filed =
        service.snapshot!!.documents.filter {
            it.location.zone == Location.Zone.VAULT &&
                it.meta.id != null
        }
    private val open =
        filed.first {
            resolver.resolve(it).effective == "open" &&
                it.meta.flags.isEmpty() &&
                it.kind == Document.Kind.FILE
        }
    private val sealed = filed.first { resolver.resolve(it).effective == "sealed" }

    @AfterTest
    fun cleanUp() {
        vault.parent.toFile().deleteRecursively()
    }

    private fun call(
        client: chiro.core.clients.ApiClient,
        tool: String,
        args: String,
    ) = gateway.call(client, tool, Json.parseToJsonElement(args).jsonObject)

    private fun json(out: ToolOutput) = Json.parseToJsonElement(out.text).jsonObject

    /** A plan of one operation, its fields as given: texts with line breaks and quotes need no escaping here. */
    private fun propose(vararg fields: Pair<String, String>) =
        gateway.call(
            writer,
            Gateway.PLAN_CHANGES,
            buildJsonObject {
                putJsonArray("operations") { addJsonObject { fields.forEach { (key, value) -> put(key, value) } } }
            },
        )

    @Test
    fun `a client without write_mode is offered no plan tools and can propose nothing`() {
        assertFalse(gateway.toolsFor(readOnly).any { it.name == Gateway.PLAN_CHANGES })
        assertTrue(gateway.toolsFor(writer).any { it.name == Gateway.PLAN_CHANGES })
        val out = call(readOnly, Gateway.PLAN_CHANGES, """{"operations":[{"op":"trash","id":"${open.meta.id}"}]}""")
        assertTrue(out.isError)
        assertEquals(Gateway.NO_WRITES_MESSAGE, out.text)
        assertTrue(service.pendingPlans().isEmpty())
    }

    @Test
    fun `a client written for the earlier schema may still send a summary, and chiro still ignores it`() {
        val schema = gateway.toolsFor(writer).single { it.name == Gateway.PLAN_CHANGES }.inputSchema
        assertFalse("summary" in schema["properties"]!!.jsonObject)
        assertFalse("additionalProperties" in schema)
        val out =
            call(
                writer,
                Gateway.PLAN_CHANGES,
                """{"summary":"Tidy up","operations":[{"op":"rename","id":"${open.meta.id}","name":"renamed.pdf"}]}""",
            )
        assertFalse(out.isError, out.text)
        // What chiro's own checks say, now that the protocol layer leaves the arguments to it.
        val malformed =
            call(writer, Gateway.PLAN_CHANGES, """{"operations":[{"op":"set_metadata","id":"x","unset":[{}]}]}""")
        assertTrue(malformed.isError && "unset lists keys" in malformed.text, malformed.text)
    }

    @Test
    fun `a plan waits for the user, its client sees where it stands, and nothing changed`() {
        val before = vault.resolve(open.notesPath!!).readText()
        val out =
            call(
                writer,
                Gateway.PLAN_CHANGES,
                """{"operations":[{"op":"set_metadata","id":"${open.meta.id}","set":{"tags":["ki/vorschlag"]}}]}""",
            )
        assertFalse(out.isError, out.text)
        val plan = json(out)["plan"]!!.jsonPrimitive.content
        assertEquals(before, vault.resolve(open.notesPath!!).readText())
        assertEquals(writer.by, service.pendingPlans().single().by)
        assertEquals(
            Gateway.PROPOSED,
            service
                .audit()!!
                .read()
                .last()
                .decision,
        )
        assertEquals(
            plan,
            service
                .audit()!!
                .read()
                .last()
                .plan,
        )
        assertEquals(
            "pending",
            json(call(writer, Gateway.GET_PLAN, """{"plan":"$plan"}"""))["status"]!!.jsonPrimitive.content,
        )
        // Another client learns nothing of it.
        assertEquals(
            "gone",
            json(call(other, Gateway.GET_PLAN, """{"plan":"$plan"}"""))["status"]!!.jsonPrimitive.content,
        )
        service.apply(plan)
        assertEquals(
            "applied",
            json(call(writer, Gateway.GET_PLAN, """{"plan":"$plan"}"""))["status"]!!.jsonPrimitive.content,
        )
        assertTrue("ki/vorschlag" in vault.resolve(open.notesPath!!).readText())
    }

    @Test
    fun `the same plan asked again is the one that waits, announced to you once`() {
        val ask = """{"operations":[{"op":"trash","id":"${open.meta.id}"}]}"""
        val first = call(writer, Gateway.PLAN_CHANGES, ask)
        val again = call(writer, Gateway.PLAN_CHANGES, ask)
        assertFalse(again.isError, again.text)
        val plan = json(first)["plan"]!!.jsonPrimitive.content
        assertEquals(plan, json(again)["plan"]!!.jsonPrimitive.content)
        assertEquals("pending", json(again)["status"]!!.jsonPrimitive.content)
        assertEquals(listOf(plan), service.pendingPlans().map { it.id })
        assertEquals(listOf(plan), announced)
        // Another client asking the same is a plan of its own, for you to see.
        val theirs = json(call(other, Gateway.PLAN_CHANGES, ask))["plan"]!!.jsonPrimitive.content
        assertEquals(listOf(plan, theirs), announced)
    }

    @Test
    fun `what it cannot see, placeholders and notes it cannot read in full are refused`() {
        val hidden = call(writer, Gateway.PLAN_CHANGES, """{"operations":[{"op":"trash","id":"${sealed.meta.id}"}]}""")
        assertEquals("No document with id \"${sealed.meta.id}\" among those you may see.", hidden.text)
        val placeholder =
            call(
                writer,
                Gateway.PLAN_CHANGES,
                """{"operations":[{"op":"set_metadata","id":"${open.meta.id}","set":{"title":"Brief an <PERSON_1>"}}]}""",
            )
        assertTrue(placeholder.isError && "placeholder" in placeholder.text, placeholder.text)
        val redactedDoc = filed.first { resolver.resolve(it).effective == "redacted" }
        val note =
            call(
                other,
                Gateway.PLAN_CHANGES,
                """{"operations":[{"op":"edit_note","id":"${redactedDoc.meta.id}","body":"x"}]}""",
            )
        assertFalse(note.isError, note.text) // local at Redacted reads it in full
        val cloud =
            call(
                writer,
                Gateway.PLAN_CHANGES,
                """{"operations":[{"op":"edit_note","id":"${redactedDoc.meta.id}","body":"x"}]}""",
            )
        assertTrue(cloud.isError, cloud.text) // a cloud client at Open does not see it at all
        assertTrue(service.pendingPlans().none { it.by == writer.by })
    }

    @Test
    fun `a new note goes where the client can see, with the client as its author`() {
        val folder = open.location.folder
        val out =
            call(
                writer,
                Gateway.PLAN_CHANGES,
                """{"operations":[{"op":"create_note","folder":"$folder","title":"Notiz der KI","body":"Garantie bis 2028."}]}""",
            )
        assertFalse(out.isError, out.text)
        service.apply(json(out)["plan"]!!.jsonPrimitive.content)
        service.sync()
        val created = service.snapshot!!.documents.single { it.meta.title == "Notiz der KI" }
        assertEquals(writer.by, created.meta.raw["author"])
        val into =
            call(
                writer,
                Gateway.PLAN_CHANGES,
                """{"operations":[{"op":"create_note","folder":"${sealed.location.folder}","title":"x"}]}""",
            )
        assertTrue(into.isError && into.text.startsWith("No folder"), into.text)
    }

    @Test
    fun `a client's note keeps its formatting and nothing else, and its edit adds no backslash`() {
        val body =
            listOf(
                "## Offen",
                "- [ ] Zählerstand melden, siehe [Portal](https://example.org/portal)",
                "```dataviewjs",
                "dv.pages()",
                "```",
                "![](https://example.org/p.png?d=4711)",
                "Kundennummer #2231, Abschlag `84 €` <% tp.file.title %>",
            ).joinToString("\n")
        val written =
            listOf(
                "## Offen",
                "- [ ] Zählerstand melden, siehe [Portal](https://example.org/portal)",
                "\\`\\`\\`dataviewjs",
                "dv.pages()",
                "\\`\\`\\`",
                "!\\[](https://example.org/p.png?d=4711)",
                "Kundennummer \\#2231, Abschlag \\`84 €\\` \\<\\% tp.file.title %>",
            ).joinToString("\n")
        val out =
            propose(
                "op" to "create_note",
                "folder" to open.location.folder,
                "title" to "Anruf <% tp.date.now() %> [[Stadtwerke]] #strom",
                "body" to body,
            )
        assertFalse(out.isError, out.text)
        val plan = json(out)["plan"]!!.jsonPrimitive.content
        // The plan holds the text as it will be written: what the owner sees is what they approve.
        val proposed =
            service
                .pendingPlans()
                .single { it.id == plan }
                .ops
                .single() as CreateNote
        assertEquals(written, proposed.body)
        service.apply(plan)
        service.sync()
        val note = service.snapshot!!.documents.single { it.meta.id == proposed.id }
        val text = vault.resolve(note.path).readText()
        assertFalse("<%" in text, text)
        assertEquals("Anruf < % tp.date.now() %> [[Stadtwerke]] #strom", note.meta.title)
        val heading = "# Anruf \\<\\% tp.date.now() %> \\[\\[Stadtwerke]] \\#strom"
        assertTrue("\n$heading\n\n$written\n" in text, text)

        // The client reads the note as written and sends it back with a box ticked and a line added:
        // what it had stays as it is, backslashes and all.
        val ticked = written.replace("- [ ] ", "- [x] ")
        val edit =
            propose(
                "op" to "edit_note",
                "id" to note.meta.id!!,
                "body" to "$heading\n\n$ticked\nRückruf erledigt, Ticket #2232 [[Vertrag]]",
            )
        assertFalse(edit.isError, edit.text)
        service.apply(json(edit)["plan"]!!.jsonPrimitive.content)
        val edited = vault.resolve(note.path).readText()
        assertTrue(
            edited.trimEnd().endsWith("$heading\n\n$ticked\nRückruf erledigt, Ticket \\#2232 \\[\\[Vertrag]]"),
            edited,
        )
    }

    @Test
    fun `a client's edit of a document's notes is written the same way, the owner's markup in it too`() {
        val out =
            propose(
                "op" to "edit_note",
                "id" to open.meta.id!!,
                "body" to "Siehe [[Mietvertrag]] #wohnung\n- [x] Kaution zurück ![](https://example.org/k.png)",
            )
        assertFalse(out.isError, out.text)
        service.apply(json(out)["plan"]!!.jsonPrimitive.content)
        val text = vault.resolve(open.notesPath!!).readText()
        assertTrue(
            "## Notes\nSiehe \\[\\[Mietvertrag]] \\#wohnung\n- [x] Kaution zurück !\\[](https://example.org/k.png)\n" in
                text,
            text,
        )
    }

    @Test
    fun `a backslash at the end of a link's text in a client's note makes no link to another address`() {
        val out =
            propose(
                "op" to "create_note",
                "folder" to open.location.folder,
                "title" to "Rechnung ansehen",
                "body" to "[Rechnung\\](https://example.org) ansehen](obsidian://advanced-uri?commandid=x)",
            )
        assertFalse(out.isError, out.text)
        val plan = json(out)["plan"]!!.jsonPrimitive.content
        val proposed =
            service
                .pendingPlans()
                .single { it.id == plan }
                .ops
                .single() as CreateNote
        // The first `[` gets its backslash: no link at all, and none to the address at the end.
        val written = "\\[Rechnung\\](https://example.org) ansehen](obsidian://advanced-uri?commandid=x)"
        assertEquals(written, proposed.body)
        service.apply(plan)
        service.sync()
        val note = service.snapshot!!.documents.single { it.meta.id == proposed.id }
        val text = vault.resolve(note.path).readText()
        assertTrue("\n$written\n" in text, text)
    }
}
