package chiro.core.gateway

import chiro.core.clients.ClientRegistry
import chiro.core.clients.Trust
import chiro.core.knownsecrets.KnownSecretsSource
import chiro.core.knownsecrets.KnownSecretsUnavailable
import chiro.core.knownsecrets.foldForMatching
import chiro.core.pii.Analysis
import chiro.core.pii.Detection
import chiro.core.pii.PiiDetector
import chiro.core.pii.PiiStore
import chiro.core.pii.PiiWorker
import chiro.core.policy.ListedMetadata
import chiro.core.policy.Policies
import chiro.core.policy.TierResolver
import chiro.core.redaction.GatewayRedaction
import chiro.core.redaction.SamplePersona
import chiro.core.service.VaultService
import chiro.core.vault.Location
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.nio.file.Path
import kotlin.io.path.createTempDirectory
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The Redacted tier through the gateway: a cloud client gets Redacted
 * documents' titles and text with the sample owner's data and the detector's findings replaced,
 * never before the detector has analysed them, and the same placeholders throughout its window.
 */
class GatewayRedactionTest {
    private val sample = Path.of(System.getProperty("chiro.sampleVault") ?: "../sample-vault")
    private val vault: Path =
        createTempDirectory("chiro-redaction").resolve("vault").also { sample.toFile().copyRecursively(it.toFile()) }
    private val service = VaultService(vault).also { it.sync() }
    private val store = PiiStore.of(vault)
    private val secrets = SourceOf(SamplePersona.secrets)
    private val redaction = GatewayRedaction(secrets, store, { "fake-1" })
    private val registry = ClientRegistry.of(service.snapshot!!)
    private val cloud = registry.clients.single { it.name.startsWith("Claude Desktop") }.copy(tierLimit = "redacted")
    private val local = registry.clients.single { it.name.startsWith("Lokaler Agent") }
    private val policies = Policies.of(service.snapshot!!)!!
    private val resolver = TierResolver(policies, service.snapshot!!.folderNotes)
    private val redactedDocs =
        service.snapshot!!.documents.filter {
            it.location.zone == Location.Zone.VAULT &&
                it.meta.id != null &&
                resolver.resolve(it).effective == "redacted"
        }

    /** A known-secrets source that always answers [list]. */
    private class SourceOf(
        val list: chiro.core.knownsecrets.KnownSecrets,
    ) : KnownSecretsSource(null) {
        override fun current() = list
    }

    /** Finds "Musterstadt" and the bank's name, as a detector might: what the list does not know. */
    private class FakeDetector : PiiDetector {
        override fun version() = "fake-1"

        override fun analyze(text: String): Analysis =
            Analysis(
                "fake-1",
                Regex("Musterstadt|Hanse Direktbank")
                    .findAll(text)
                    .map {
                        Detection(it.range.first, it.range.last + 1, "ADDRESS", 0.9)
                    }.toList(),
            )
    }

    @AfterTest
    fun cleanUp() {
        vault.parent.toFile().deleteRecursively()
    }

    private fun call(
        gateway: Gateway,
        client: chiro.core.clients.ApiClient,
        tool: String,
        vararg args: Pair<String, String>,
    ) = gateway.call(client, tool, JsonObject(args.associate { (k, v) -> k to JsonPrimitive(v) }))

    private fun analyse() = PiiWorker(service, FakeDetector(), store).also { it.pass() }.close()

    @Test
    fun `without a detector Redacted stays hidden from a cloud client`() {
        val gateway = Gateway(service)
        assertTrue(redactedDocs.isNotEmpty())
        for (d in redactedDocs) {
            val out = call(gateway, cloud, Gateway.GET_DOCUMENT, "id" to d.meta.id!!)
            assertTrue(out.isError && out.text.startsWith("No document"), out.text)
        }
    }

    @Test
    fun `a document the owner points a client at is told as the gate decides, redacted for a cloud client`() {
        val d = redactedDocs.first()
        val folder = d.location.folder
        val pointed = listOf(Reference(Reference.DOCUMENT, d.meta.id!!), Reference(Reference.FOLDER, folder))

        // Without a detector a cloud client sees neither the document nor, by this pointer, its id.
        val blind = Gateway(service).referred(cloud, pointed)
        assertEquals(Referred.HIDDEN to null, blind[0].access to blind[0].handle)

        val redacting = Gateway(service, redaction = redaction).referred(cloud, pointed)
        assertEquals(Referred.REDACTED to d.meta.id, redacting[0].access to redacting[0].handle)
        // Its folder goes by its number: no name that would have to be redacted.
        assertEquals(Referred.FULL to Location.of(folder).number, redacting[1].access to redacting[1].handle)

        val clear = Gateway(service, redaction = redaction).referred(local, pointed)
        assertEquals(Referred.FULL to d.meta.id, clear[0].access to clear[0].handle)
        // Anything else is nothing a client is pointed at.
        assertEquals(
            Referred.HIDDEN,
            Gateway(service).referred(local, listOf(Reference("tag", "strom"))).single().access,
        )
    }

    @Test
    fun `nothing of a Redacted document goes out before the detector has analysed it`() {
        val gateway = Gateway(service, redaction = redaction)
        val d = redactedDocs.first()
        val out = call(gateway, cloud, Gateway.GET_DOCUMENT, "id" to d.meta.id!!)
        assertTrue(out.isError, out.text)
        assertEquals(Gateway.NOT_ANALYSED_MESSAGE, out.text)
        val meta =
            Json
                .parseToJsonElement(
                    call(gateway, cloud, Gateway.GET_METADATA, "id" to d.meta.id!!).text,
                ).jsonObject
        assertEquals(null, meta["title"])
        assertEquals(true, meta["redaction_pending"]?.jsonPrimitive?.content?.toBoolean())
        val record = service.audit()!!.read().last { it.tool == Gateway.GET_DOCUMENT }
        assertEquals(Gateway.FAILED, record.decision)
        assertEquals("not analysed", record.error)
    }

    @Test
    fun `a cloud client reads Redacted documents with the owner's data and the detector's findings replaced`() {
        analyse()
        val gateway = Gateway(service, redaction = redaction)
        val forbidden = SamplePersona.forbidden.map { foldForMatching(it) }
        var placeholders = 0
        for (d in redactedDocs) {
            val out = call(gateway, cloud, Gateway.GET_DOCUMENT, "id" to d.meta.id!!)
            assertFalse(out.isError, out.text)
            val folded = foldForMatching(out.text)
            for (f in forbidden) assertFalse(f in folded, "${d.path} leaks ${f.take(3)}…")
            // What only the detector finds is gone from the text; folder names pass the list alone.
            val block = out.text.substringAfter("<<<chiro-document")
            assertFalse("Musterstadt" in block, d.path)
            assertTrue(" redacted>>>" in out.text && Gateway.REDACTED_NOTE in out.text)
            placeholders += Regex("<[A-Z_]+_\\d+>").findAll(out.text).count()
            val record = service.audit()!!.read().last()
            assertEquals(Gateway.REDACTED, record.decision)
            assertEquals(out.text, service.audit()!!.released(record.request))
        }
        assertTrue(placeholders > 0)
    }

    @Test
    fun `titles in lists are redacted, and the same placeholder means the same person throughout`() {
        analyse()
        val gateway = Gateway(service, redaction = redaction)
        val listing = call(gateway, cloud, Gateway.SEARCH, "query" to "Hartmann")
        assertFalse("Hartmann" in listing.text, listing.text)
        val titles =
            Json
                .parseToJsonElement(call(gateway, cloud, Gateway.RECENT, "days" to "366").text)
                .jsonObject["results"]!!
                .jsonArray
                .mapNotNull { it.jsonObject["title"]?.jsonPrimitive?.content }
        assertTrue(titles.none { "Hartmann" in it || "Musterstadt" in it }, titles.toString())
        // A list with redacted entries is a redacted release, kept as it left.
        val listed = service.audit()!!.read().last()
        assertEquals(Gateway.RECENT to Gateway.REDACTED, listed.tool to listed.decision)
        assertTrue(service.audit()!!.released(listed.request)!!.contains("<"))
        val withJonas = redactedDocs.first { "Jonas Hartmann" in DocumentText(vault).segments(it).joinToString() }
        val a = call(gateway, cloud, Gateway.GET_DOCUMENT, "id" to withJonas.meta.id!!).text
        val b = call(gateway, cloud, Gateway.GET_DOCUMENT, "id" to withJonas.meta.id!!).text
        val person = Regex("<PERSON_\\d+>").find(a)!!.value
        assertTrue(person in b)
    }

    @Test
    fun `only an analysis by the detector's current version counts`() {
        analyse()
        val d = redactedDocs.first()
        val read = { v: String? ->
            call(
                Gateway(service, redaction = GatewayRedaction(secrets, store, { v })),
                cloud,
                Gateway.GET_DOCUMENT,
                "id" to d.meta.id!!,
            )
        }
        assertFalse(read("fake-1").isError)
        assertEquals(Gateway.NOT_ANALYSED_MESSAGE, read("fake-2").text)
        assertEquals(Gateway.NOT_ANALYSED_MESSAGE, read(null).text)
    }

    @Test
    fun `a local client still reads Redacted documents in full`() {
        analyse()
        assertEquals(Trust.LOCAL, local.trust)
        val gateway = Gateway(service, redaction = redaction)
        val withJonas = redactedDocs.first { "Jonas Hartmann" in DocumentText(vault).segments(it).joinToString() }
        val out = call(gateway, local, Gateway.GET_DOCUMENT, "id" to withJonas.meta.id!!)
        assertTrue("Jonas Hartmann" in out.text)
        assertEquals(
            Gateway.RELEASED,
            service
                .audit()!!
                .read()
                .last()
                .decision,
        )
    }

    /**
     * The flat's ID folder at Ask, its name holding the owner's street, and ask_search_metadata at
     * [level]: the PDFs in it, which all have a type and a date.
     */
    private fun flatAtAsk(level: ListedMetadata): List<chiro.core.vault.Document> {
        val note = vault.resolve("$FLAT/51.01 Kastanienallee 23.md")
        val atAsk = note.readText().replace("tier: ask\n", "").replaceFirst("chiro: 0\n", "chiro: 0\ntier: ask\n")
        note.writeText(atAsk)
        val policies = vault.resolve("00-09 System/01 Chiro/policies.yaml")
        policies.writeText(
            policies.readText().replace(
                Regex("""(?m)^ask_search_metadata: \S+"""),
                "ask_search_metadata: ${level.wire}",
            ),
        )
        service.sync()
        assertEquals(level, Policies.of(service.snapshot!!)!!.askSearchMetadata)
        return service.snapshot!!.documents.filter {
            it.location.folder == FLAT && it.meta.id != null && it.fileName.endsWith(".pdf")
        }
    }

    /** Every entry for one of [ids] in [answer]'s JSON. */
    private fun entries(
        answer: ToolOutput,
        ids: Set<String>,
    ): List<JsonObject> =
        objects(Json.parseToJsonElement(answer.text.substringBefore("\n\n")))
            .filter { it["id"]?.jsonPrimitive?.content in ids }

    private fun objects(e: kotlinx.serialization.json.JsonElement): List<JsonObject> =
        when (e) {
            is JsonObject -> listOf(e) + e.values.flatMap { objects(it) }
            is kotlinx.serialization.json.JsonArray -> e.flatMap { objects(it) }
            else -> emptyList()
        }

    @Test
    fun `a waiting document names its folder in every tool at minimal and title, redacted for a cloud client`() {
        analyse()
        val gateway = Gateway(service, redaction = redaction)
        val client = cloud.copy(tierLimit = "ask")
        for (level in listOf(ListedMetadata.MINIMAL, ListedMetadata.TITLE)) {
            val waiting = flatAtAsk(level)
            assertTrue(waiting.size >= 3)
            val ids = waiting.map { it.meta.id!! }.toSet()
            // Browse names the folder; every other tool names it the same, placeholder included.
            val browsed =
                Json
                    .parseToJsonElement(
                        call(gateway, client, Gateway.BROWSE, "folder" to "51.01").text,
                    ).jsonObject
            val folder = browsed["folder"]!!.jsonPrimitive.content
            assertTrue(Regex("""^50-59 Zuhause/51 Wohnung/51\.01 <ADDRESS_\d+>$""").matches(folder), folder)
            val answers =
                listOf(
                    call(gateway, client, Gateway.SEARCH, "query" to "Betriebskostenabrechnung", "folder" to "51.01"),
                    call(gateway, client, Gateway.RECENT, "days" to "3660", "limit" to "50"),
                ) +
                    waiting.flatMap { d ->
                        listOf(
                            call(gateway, client, Gateway.GET_METADATA, "id" to d.meta.id!!),
                            call(gateway, client, Gateway.GET_DOCUMENT, "id" to d.meta.id!!),
                        )
                    }
            val found = answers.flatMap { entries(it, ids) }
            assertTrue(found.size >= 2 * waiting.size + 2, "${level.wire}: ${found.size} entries")
            for (entry in found) {
                assertEquals("true", entry["requires_approval"]?.jsonPrimitive?.content, entry.toString())
                assertEquals(folder, entry["folder"]?.jsonPrimitive?.content, "${level.wire}: $entry")
                assertEquals(level == ListedMetadata.TITLE, "title" in entry, "${level.wire}: $entry")
                assertFalse("Kastanienallee" in entry.toString(), entry.toString())
            }
            assertTrue(answers.all { !it.isError }, answers.toString())
        }
    }

    @Test
    fun `a local client sees a waiting document's folder in clear`() {
        val waiting = flatAtAsk(ListedMetadata.MINIMAL)
        val gateway = Gateway(service, redaction = redaction)
        val client = local.copy(tierLimit = "ask")
        val answer = call(gateway, client, Gateway.GET_METADATA, "id" to waiting.first().meta.id!!)
        val entry = Json.parseToJsonElement(answer.text).jsonObject
        assertEquals(setOf("id", "date", "type", "folder", "requires_approval"), entry.keys)
        assertEquals(FLAT, entry["folder"]!!.jsonPrimitive.content)
    }

    @Test
    fun `an injection_suspect document shows its id, type, date and folder, and nothing more`() {
        val waiting = flatAtAsk(ListedMetadata.TITLE)
        val suspect = waiting.first()
        val notes = vault.resolve(suspect.notesPath!!)
        notes.writeText(notes.readText().replaceFirst("\nadded:", "\nflags: [injection_suspect]\nadded:"))
        service.sync()
        analyse()
        val gateway = Gateway(service, redaction = redaction)
        val id = suspect.meta.id!!
        for (client in listOf(cloud.copy(tierLimit = "ask"), local.copy(tierLimit = "ask"))) {
            val answers =
                listOf(
                    call(gateway, client, Gateway.GET_METADATA, "id" to id),
                    call(gateway, client, Gateway.GET_DOCUMENT, "id" to id),
                    call(gateway, client, Gateway.RECENT, "days" to "3660", "limit" to "50"),
                    call(gateway, client, Gateway.BROWSE, "folder" to "51.01"),
                )
            val found = answers.flatMap { entries(it, setOf(id)) }
            assertTrue(found.size >= 3, answers.toString())
            for (entry in found) {
                assertEquals(
                    setOf("id", "date", "type", "folder", "requires_approval"),
                    entry.keys - setOf("reasons", "message"),
                    entry.toString(),
                )
                val folder = entry["folder"]!!.jsonPrimitive.content
                assertTrue(folder.startsWith("50-59 Zuhause/51 Wohnung/51.01 "), folder)
                assertEquals(client.trust == Trust.LOCAL, "Kastanienallee" in folder, folder)
            }
        }
    }

    @Test
    fun `an unreadable known-secrets list releases nothing redacted`() {
        analyse()
        val broken =
            object : KnownSecretsSource(null) {
                override fun current(): chiro.core.knownsecrets.KnownSecrets =
                    throw KnownSecretsUnavailable("wrong key")
            }
        val gateway = Gateway(service, redaction = GatewayRedaction(broken, store, { "fake-1" }))
        val out = call(gateway, cloud, Gateway.GET_DOCUMENT, "id" to redactedDocs.first().meta.id!!)
        assertTrue(out.isError)
        assertFalse("Hartmann" in out.text)
    }

    private companion object {
        const val FLAT = "50-59 Zuhause/51 Wohnung/51.01 Kastanienallee 23"
    }
}
