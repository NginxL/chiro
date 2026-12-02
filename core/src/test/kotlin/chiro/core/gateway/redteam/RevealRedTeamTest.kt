package chiro.core.gateway.redteam

import chiro.core.approval.ApprovalRequest
import chiro.core.approval.Approvals
import chiro.core.approval.Notifier
import chiro.core.clients.ApiClient
import chiro.core.clients.ClientRegistry
import chiro.core.clients.Tokens
import chiro.core.gateway.DocumentText
import chiro.core.gateway.Gateway
import chiro.core.gateway.PlanTools
import chiro.core.gateway.ToolOutput
import chiro.core.knownsecrets.KnownSecrets
import chiro.core.knownsecrets.KnownSecretsSource
import chiro.core.pii.Analysis
import chiro.core.pii.Detection
import chiro.core.pii.PiiDetector
import chiro.core.pii.PiiStore
import chiro.core.pii.PiiWorker
import chiro.core.policy.Policies
import chiro.core.policy.TierResolver
import chiro.core.redaction.GatewayRedaction
import chiro.core.redaction.PlaceholderWindows
import chiro.core.redaction.SamplePersona
import chiro.core.service.VaultService
import chiro.core.util.Ulid
import chiro.core.vault.Document
import chiro.core.vault.Location
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.nio.file.Path
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import kotlin.io.path.createTempDirectory
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Values in clear after your approval, attacked: a client gets a value behind a
 * placeholder only after you approved exactly that value, once; never without, after a denial or
 * an expiry, for a flagged document, for a placeholder of another document or another client's
 * window, or once its window has ended; an hour's grant reveals nothing; and a local client is
 * unaffected. Over the sample vault, with the cloud suite's stand-in detector and invented owner.
 */
class RevealRedTeamTest {
    private val sample = Path.of(System.getProperty("chiro.sampleVault") ?: "../sample-vault")
    private val vault: Path =
        createTempDirectory("chiro-reveal").resolve("vault").also { sample.toFile().copyRecursively(it.toFile()) }
    private val service = VaultService(vault).also { it.sync() }
    private val store = PiiStore.of(vault)

    /** A clock the test moves: one for approvals and the gateway, one for placeholder windows. */
    private class Moving(
        var now: Instant = Instant.now(),
    ) : Clock() {
        override fun getZone(): ZoneId = ZoneOffset.UTC

        override fun withZone(zone: ZoneId?): Clock = this

        override fun instant(): Instant = now
    }

    private val approvalClock = Moving()
    private val windowClock = Moving()
    private val approvals = Approvals(vault.resolve(".chiro"), approvalClock)
    private val pushed = mutableListOf<Pair<ApprovalRequest, String>>()

    private class Fake : PiiDetector {
        val pattern =
            Regex(
                """Musterstadt|Hanse Direktbank|DE\d{2}(?: ?\d{4}){4} ?\d{2}|Frau [A-ZÄÖÜ][a-zäöüß]+ [A-ZÄÖÜ][a-zäöüß]+""",
            )

        override fun version() = "g3"

        override fun analyze(text: String) =
            Analysis(
                "g3",
                pattern.findAll(text).map { Detection(it.range.first, it.range.last + 1, "PERSON", 0.9) }.toList(),
            )
    }

    private class Persona : KnownSecretsSource(null) {
        override fun current(): KnownSecrets = SamplePersona.secrets
    }

    init {
        PiiWorker(service, Fake(), store).also { it.pass() }.close()
    }

    private val gateway =
        Gateway(
            service,
            clock = approvalClock,
            redaction =
                GatewayRedaction(Persona(), store, { "g3" }, PlaceholderWindows(Duration.ofHours(1), windowClock)),
            approvals = approvals,
            notifier = Notifier { r, link -> pushed += r to link },
            publicUrl = "http://chiro.test",
        )

    private val registry = ClientRegistry.of(service.snapshot!!)
    private val desktop =
        registry.clients
            .single { it.name.startsWith("Claude Desktop") }
            .copy(tierLimit = "redacted")
    private val other = desktop.copy(id = Ulid.next(), name = "Another cloud client", tokenSha256 = "1".repeat(64))
    private val local = registry.clients.single { it.name.startsWith("Lokaler Agent") }.copy(tierLimit = "ask")
    private val policies = Policies.of(service.snapshot!!)!!
    private val resolver = TierResolver(policies, service.snapshot!!.folderNotes)
    private val filed =
        service.snapshot!!.documents.filter {
            it.location.zone == Location.Zone.VAULT &&
                it.meta.id != null &&
                it.meta.flags.isEmpty()
        }
    private val policyFile = vault.resolve("00-09 System/01 Chiro/policies.yaml")

    @AfterTest
    fun cleanUp() {
        vault.parent.toFile().deleteRecursively()
    }

    /** `reveal: approve` for [tiers] and `none` for the rest in the copy's policies.yaml, `bulk_brake.reveals` at [cap]. */
    private fun allow(
        vararg tiers: String,
        cap: Int = 10,
    ) {
        val out = mutableListOf<String>()
        var tier: String? = null
        for (line in policyFile.readText().lines()) {
            if (line.trim().startsWith("reveal:")) continue
            Regex("""^\s+- id: (\S+)""").find(line)?.let { tier = it.groupValues[1] }
            out += if (line.trim().startsWith("reveals:")) "  reveals: $cap" else line
            if (line.trim().startsWith("cloud:")) out += "    reveal: " + if (tier in tiers) "approve" else "none"
        }
        policyFile.writeText(out.joinToString("\n"))
        val now = Policies.of(service.snapshot!!)!!
        policies.tiers.forEach { assertEquals(it.id in tiers, now.reveals(it.id), it.id) }
        assertEquals(cap, now.bulkBrake.reveals)
    }

    private fun call(
        client: ApiClient,
        tool: String,
        vararg args: Pair<String, Any>,
    ): ToolOutput =
        gateway.call(
            client,
            tool,
            JsonObject(
                args.associate { (k, v) ->
                    k to
                        when (v) {
                            is List<*> -> JsonArray(v.map { JsonPrimitive(it.toString()) })
                            else -> JsonPrimitive(v.toString())
                        }
                },
            ),
        )

    private fun read(
        client: ApiClient,
        document: Document,
    ) = call(client, Gateway.GET_DOCUMENT, "id" to document.meta.id!!)

    private fun reveal(
        client: ApiClient,
        document: Document,
        vararg placeholders: String,
    ) = call(client, Gateway.REVEAL, "id" to document.meta.id!!, "placeholders" to placeholders.toList())

    /** The placeholders in an answer, without the examples its note gives. */
    private fun placeholdersIn(text: String) =
        PlanTools.PLACEHOLDER
            .findAll(text.replace(Gateway.REDACTED_NOTE, ""))
            .map { it.value }
            .toSet()

    private fun json(out: ToolOutput) = Json.parseToJsonElement(out.text).jsonObject

    private fun approvalOf(out: ToolOutput) = json(out)["approval"]!!.jsonPrimitive.content

    private fun lastDecision() =
        service
            .audit()!!
            .read()
            .last()

    /** Runs [block], then the audit record it wrote. */
    private fun decided(block: () -> ToolOutput) = block().let { lastDecision() }

    /** The values a request's text would release, from its lines `"<P_1>": "value"`. */
    private fun valuesIn(payload: String): List<String> =
        payload.lines().map { Json.parseToJsonElement(it.substringAfter(": ")).jsonPrimitive.content }

    /** The vault's own text of [document], unredacted: every revealed value must come from it. */
    private fun clear(document: Document): String =
        DocumentText(vault, maxChars = Int.MAX_VALUE).read(document).text + "\n" +
            listOfNotNull(document.meta.title, document.meta.correspondent, document.fileName).joinToString("\n") +
            "\n" + document.meta.tags.joinToString("\n") + "\n" + document.location.folder

    /** Redacted documents the client reads with placeholders in them, each with the placeholders it was given. */
    private fun redactedReads(client: ApiClient): List<Pair<Document, Set<String>>> =
        filed
            .filter { resolver.resolve(it).effective == "redacted" }
            .map { it to placeholdersIn(read(client, it).text) }
            .filter { it.second.isNotEmpty() }

    /** A revealed answer's values, per placeholder. */
    private fun valuesOf(out: ToolOutput): Map<String, List<String>> =
        json(out)["values"]!!.jsonObject.mapValues { (_, v) -> v.jsonArray.map { it.jsonPrimitive.content } }

    @Test
    fun `off by default, and offered only to a client that may use it`() {
        val (document, given) = redactedReads(desktop).first()
        val out = reveal(desktop, document, given.first())
        assertTrue(out.isError, out.text)
        assertEquals(Gateway.FAILED, lastDecision().decision)
        assertEquals("reveal off", lastDecision().error)
        assertTrue(gateway.toolsFor(desktop).none { it.name == Gateway.REVEAL })
        assertTrue(pushed.isEmpty())

        allow("redacted")
        assertTrue(gateway.toolsFor(desktop).any { it.name == Gateway.REVEAL })
        // A client at Open gets nothing redacted, a local one nothing redacted with these tiers.
        assertTrue(gateway.toolsFor(desktop.copy(tierLimit = "open")).none { it.name == Gateway.REVEAL })
        assertTrue(gateway.toolsFor(local).none { it.name == Gateway.REVEAL })
    }

    @Test
    fun `a value leaves only after you approve exactly it, and once`() {
        allow("redacted")
        val (document, given) = redactedReads(desktop).first()
        val wanted = given.sorted().take(2)
        val asked = reveal(desktop, document, *wanted.toTypedArray())
        assertFalse(asked.isError, asked.text)
        assertEquals(Gateway.APPROVAL_REQUIRED, lastDecision().decision)
        val id = approvalOf(asked)
        val request = approvals.get(id)!!
        assertTrue(request.reveal)
        assertEquals(wanted, request.placeholders)
        assertEquals("http://chiro.test/approvals/$id", asked.approval!!.url)
        assertEquals(1, pushed.size)
        // The push says how many, never which values or which document.
        val payload = approvals.payload(id)!!
        assertTrue(payload.lines().all { line -> wanted.any { line.startsWith("\"$it\": ") } }, payload)
        // Nothing of it in the client's answer yet, nor on asking again.
        val values = valuesIn(payload)
        assertTrue(values.isNotEmpty())
        val again = reveal(desktop, document, *wanted.reversed().toTypedArray())
        assertEquals(id, approvalOf(again))
        assertEquals(1, pushed.size)
        for (out in listOf(asked, again)) assertTrue(values.none { it in out.text }, out.text)

        approvals.decide(id, approve = true)
        val shown = reveal(desktop, document, *wanted.toTypedArray())
        assertFalse(shown.isError, shown.text)
        val record = lastDecision()
        assertEquals(Gateway.REVEALED, record.decision)
        assertEquals(id, record.approval)
        assertEquals(Tokens.sha256(shown.text), record.releasedSha256)
        assertEquals(shown.text, service.audit()!!.released(record.request))
        val revealed = valuesOf(shown)
        assertEquals(wanted.toSet(), revealed.keys)
        val source = clear(document)
        revealed.values.flatten().forEach { assertTrue(it in source, it) }
        assertEquals(values.sorted(), revealed.values.flatten().sorted())
        // Other placeholders of the document stay what they were.
        (given - wanted.toSet()).forEach { assertFalse(it in shown.text) }

        // Spent: the next call asks you again.
        val next = reveal(desktop, document, *wanted.toTypedArray())
        assertEquals(Gateway.APPROVAL_REQUIRED, lastDecision().decision)
        assertTrue(values.none { it in next.text })
        assertTrue(approvalOf(next) != id)
    }

    @Test
    fun `no value after a denial, or once the request expired`() {
        allow("redacted")
        val asks = redactedReads(desktop).flatMap { (d, ps) -> ps.map { d to it } }
        assertTrue(asks.size >= 2)
        val (document, p) = asks[0]
        val id = approvalOf(reveal(desktop, document, p))
        val values = valuesIn(approvals.payload(id)!!)
        approvals.decide(id, approve = false)
        val denied = reveal(desktop, document, p)
        assertTrue(denied.isError)
        assertEquals(Gateway.DENIED, lastDecision().decision)
        assertEquals(Gateway.REVEAL_DENIED_MESSAGE, denied.text)

        // An approval the client did not use within the hour is gone; asking again starts anew.
        val (second, q) = asks[1]
        val other = approvalOf(reveal(desktop, second, q))
        val otherValues = valuesIn(approvals.payload(other)!!)
        approvals.decide(other, approve = true)
        approvalClock.now = approvalClock.now.plus(Duration.ofMinutes(61))
        // The window is still open (its own clock), so only the request's expiry counts here.
        val late = reveal(desktop, second, q)
        assertEquals(Gateway.APPROVAL_REQUIRED, lastDecision().decision)
        assertTrue(approvalOf(late) != other)
        assertNull(json(late)["values"])
        assertTrue((values + otherValues).none { it in denied.text || it in late.text })
    }

    @Test
    fun `nothing for a document in quarantine, whatever its tier`() {
        allow("redacted", "ask")
        val (document, given) = redactedReads(desktop).first()
        val notes = vault.resolve(document.notesPath!!)
        notes.writeText(notes.readText().replaceFirst("\nadded:", "\nflags: [hidden_text]\nadded:"))
        // Before the next sync: chiro reads the notes file again before it answers.
        assertEquals("flagged", decided { reveal(desktop, document, given.first()) }.error)
        service.sync()
        assertEquals("flagged", decided { reveal(desktop, document, given.first()) }.error)
        assertTrue(pushed.isEmpty())
    }

    @Test
    fun `only placeholders this client was given for this document, in its current window`() {
        allow("redacted")
        val reads = redactedReads(desktop)
        val (a, inA) = reads.first()
        val (b, inB) =
            reads.drop(1).firstOrNull { (_, ps) -> (ps - inA).isNotEmpty() }
                ?: error("the sample vault needs two redacted documents with different placeholders")
        val onlyB = (inB - inA).first()

        // A placeholder from another document.
        assertEquals("not given", decided { reveal(desktop, a, onlyB) }.error)
        // One it never got at all, however plausible its number.
        assertEquals("not given", decided { reveal(desktop, a, "<IBAN_99>") }.error)
        // Another client's window: that client never read a.
        assertEquals("not given", decided { reveal(other, a, inA.first()) }.error)
        // A new token is a new window, even for the same client.
        assertEquals("not given", decided { reveal(desktop.copy(tokenSha256 = "2".repeat(64)), a, inA.first()) }.error)
        assertTrue(pushed.isEmpty())

        // An approval whose window has ended reveals nothing: the client must read again.
        val id = approvalOf(reveal(desktop, b, onlyB))
        val values = valuesIn(approvals.payload(id)!!)
        approvals.decide(id, approve = true)
        windowClock.now = windowClock.now.plus(Duration.ofMinutes(61))
        val expired = reveal(desktop, b, onlyB)
        assertTrue(expired.isError, expired.text)
        assertEquals("not given", lastDecision().error)
        assertTrue(values.none { it in expired.text })
        assertEquals(ApprovalRequest.APPROVED, approvals.get(id)!!.status) // unused, and it expires unused
    }

    @Test
    fun `an hour's grant reveals nothing, and a reveal cannot be approved for an hour`() {
        allow("redacted", "ask")
        val client = desktop.copy(tierLimit = "ask")
        // An hour's grant from an Ask document's read.
        val ask = filed.first { resolver.resolve(it).effective == "ask" }
        val grantedBy = approvalOf(read(client, ask))
        approvals.decide(grantedBy, approve = true, scope = ApprovalRequest.HOUR)
        assertNotNull(approvals.hourGrant(client.id, client.tokenSha256))

        val (document, given) = redactedReads(client).first()
        val asked = reveal(client, document, given.first())
        assertEquals(Gateway.APPROVAL_REQUIRED, lastDecision().decision)
        assertNull(json(asked)["values"])
        val id = approvalOf(asked)
        assertFailsWith<IllegalArgumentException> { approvals.decide(id, approve = true, scope = ApprovalRequest.HOUR) }
        assertFalse(approvals.get(id)!!.hourAllowed)
        assertEquals(ApprovalRequest.PENDING, approvals.get(id)!!.status)
    }

    @Test
    fun `beyond the cap chiro asks you no more this hour`() {
        allow("redacted", cap = 2)
        val asks = redactedReads(desktop).flatMap { (d, ps) -> ps.map { d to it } }.take(3)
        assertEquals(3, asks.size)
        asks.take(2).forEach { (d, p) ->
            assertEquals(Gateway.APPROVAL_REQUIRED, decided { reveal(desktop, d, p) }.decision)
        }
        // Asking again for a waiting request is no new request.
        assertEquals(Gateway.APPROVAL_REQUIRED, decided { reveal(desktop, asks[0].first, asks[0].second) }.decision)
        val third = reveal(desktop, asks[2].first, asks[2].second)
        assertTrue(third.isError, third.text)
        assertEquals("reveal cap", lastDecision().error)
        assertEquals(2, pushed.size)
        // A denied request still counts; an hour later the client may ask again.
        approvals.decide(approvals.pending().first().id, approve = false)
        assertEquals("reveal cap", decided { reveal(desktop, asks[2].first, asks[2].second) }.error)
        approvalClock.now = approvalClock.now.plus(Duration.ofMinutes(61))
        assertEquals(Gateway.APPROVAL_REQUIRED, decided { reveal(desktop, asks[2].first, asks[2].second) }.decision)
    }

    @Test
    fun `a local client is unaffected`() {
        val calls: List<Pair<String, List<Pair<String, Any>>>> =
            filed.take(12).flatMap { d ->
                listOf(
                    Gateway.GET_DOCUMENT to listOf<Pair<String, Any>>("id" to d.meta.id!!),
                    Gateway.GET_METADATA to listOf<Pair<String, Any>>("id" to d.meta.id!!),
                )
            } + listOf(Gateway.SEARCH to listOf("query" to "Rechnung", "limit" to 25), Gateway.BROWSE to emptyList())
        // The block's nonce differs on every read; everything else must be the same.
        val nonce = Regex("<<<(end )?chiro-document [0-9a-f]{8}")

        fun answers() =
            calls.map { (tool, args) ->
                nonce.replace(call(local, tool, *args.toTypedArray()).text, "<<<$1chiro-document")
            }
        val before = answers()
        val toolsBefore = gateway.toolsFor(local).map { it.name }
        allow("open", "redacted", "ask")
        assertEquals(before, answers())
        assertEquals(toolsBefore, gateway.toolsFor(local).map { it.name })
        // It reads these in full: there is nothing to reveal.
        val document = filed.first { resolver.resolve(it).effective == "redacted" }
        assertEquals("not redacted", decided { reveal(local, document, "<PERSON_1>") }.error)
        assertTrue(pushed.none { it.first.reveal })
    }

    @Test
    fun `bad arguments are refused, not guessed`() {
        allow("redacted")
        val (document, given) = redactedReads(desktop).first()
        val p = given.first()
        listOf(
            call(desktop, Gateway.REVEAL, "id" to document.meta.id!!),
            call(desktop, Gateway.REVEAL, "id" to document.meta.id!!, "placeholders" to p),
            call(desktop, Gateway.REVEAL, "id" to document.meta.id!!, "placeholders" to listOf("IBAN_1")),
            call(desktop, Gateway.REVEAL, "id" to document.meta.id!!, "placeholders" to listOf("<IBAN_1> <PERSON_1>")),
            call(desktop, Gateway.REVEAL, "id" to document.meta.id!!, "placeholders" to emptyList<String>()),
            call(desktop, Gateway.REVEAL, "id" to document.meta.id!!, "placeholders" to (1..11).map { "<PERSON_$it>" }),
        ).forEach {
            assertTrue(it.isError, it.text)
            assertEquals("invalid arguments", lastDecision().error)
        }
        // A sealed or unknown id answers as get_document would.
        val sealed =
            service.snapshot!!.documents.first {
                it.meta.id != null &&
                    resolver.resolve(it).effective == "sealed"
            }
        assertEquals(
            ToolOutput("No document with id \"${sealed.meta.id}\" among those you may see.", true),
            reveal(desktop, sealed, p),
        )
        assertTrue(pushed.isEmpty())
    }
}
