package chiro.core.gateway

import chiro.core.approval.ApprovalRequest
import chiro.core.approval.Approvals
import chiro.core.approval.Notifier
import chiro.core.clients.ClientRegistry
import chiro.core.policy.Policies
import chiro.core.policy.TierResolver
import chiro.core.service.VaultService
import chiro.core.vault.Location
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.nio.file.Path
import kotlin.io.path.createTempDirectory
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Approvals: a request you approve once, for an hour, or deny; bound to the client's token. */
class ApprovalFlowTest {
    private val sample = Path.of(System.getProperty("chiro.sampleVault") ?: "../sample-vault")
    private val vault: Path =
        createTempDirectory("chiro-approvals").resolve("vault").also { sample.toFile().copyRecursively(it.toFile()) }
    private val service = VaultService(vault).also { it.sync() }
    private val approvals = Approvals.of(vault)
    private val pushed = mutableListOf<Pair<ApprovalRequest, String>>()
    private val gateway =
        Gateway(
            service,
            approvals = approvals,
            notifier = Notifier { r, link -> pushed += r to link },
            publicUrl = "http://chiro.test:8090",
        )
    private val agent =
        ClientRegistry
            .of(service.snapshot!!)
            .clients
            .single { it.name.startsWith("Lokaler Agent") }
            .copy(tierLimit = "ask")
    private val policies = Policies.of(service.snapshot!!)!!
    private val resolver = TierResolver(policies, service.snapshot!!.folderNotes)
    private val filed =
        service.snapshot!!.documents.filter {
            it.location.zone == Location.Zone.VAULT &&
                it.meta.id != null
        }
    private val ask =
        filed
            .filter {
                resolver.resolve(it).effective == "ask" && it.meta.flags.isEmpty()
            }.map { it.meta.id!! }
    private val flagged =
        filed
            .filter {
                it.meta.flags.isNotEmpty() && resolver.resolve(it).effective != "sealed"
            }.map { it.meta.id!! }

    @AfterTest
    fun cleanUp() {
        vault.parent.toFile().deleteRecursively()
    }

    private fun read(
        id: String,
        client: chiro.core.clients.ApiClient = agent,
    ) = gateway.call(client, Gateway.GET_DOCUMENT, JsonObject(mapOf("id" to JsonPrimitive(id))))

    private fun approvalOf(out: ToolOutput) =
        Json
            .parseToJsonElement(out.text)
            .jsonObject["approval"]!!
            .jsonPrimitive.content

    @Test
    fun `a waiting document asks once, and an approval releases exactly one read`() {
        val first = read(ask[0])
        assertFalse("<<<chiro-document" in first.text)
        val id = approvalOf(first)
        assertEquals("http://chiro.test:8090/approvals/$id", first.approval!!.url)
        assertEquals(1, pushed.size)
        assertTrue(pushed.single().second.startsWith("http://chiro.test:8090/approvals/$id?key="))
        // Asking again waits on the same request and pushes nothing new.
        assertEquals(id, approvalOf(read(ask[0])))
        assertEquals(1, pushed.size)
        assertEquals(
            Gateway.APPROVAL_REQUIRED,
            service
                .audit()!!
                .read()
                .last()
                .decision,
        )
        assertEquals(
            id,
            service
                .audit()!!
                .read()
                .last()
                .approval,
        )

        approvals.decide(id, approve = true)
        val released = read(ask[0])
        assertTrue("<<<chiro-document" in released.text)
        val record = service.audit()!!.read().last()
        assertEquals(Gateway.APPROVED, record.decision)
        assertEquals(id, record.approval)
        // Spent: the next read asks again.
        assertFalse("<<<chiro-document" in read(ask[0]).text)
        assertEquals(2, pushed.size)
    }

    @Test
    fun `an hour's grant covers the client's other documents, not flagged ones, and not another token`() {
        val id = approvalOf(read(ask[0]))
        approvals.decide(id, approve = true, scope = ApprovalRequest.HOUR)
        ask.forEach { assertTrue("<<<chiro-document" in read(it).text, it) }
        val rotated = agent.copy(tokenSha256 = "0".repeat(64))
        assertFalse("<<<chiro-document" in read(ask[1], rotated).text)
        if (flagged.isNotEmpty()) {
            val waiting = read(flagged[0])
            assertFalse("<<<chiro-document" in waiting.text)
            assertFailsWith<IllegalArgumentException> {
                approvals.decide(approvalOf(waiting), approve = true, scope = ApprovalRequest.HOUR)
            }
        }
    }

    @Test
    fun `a denial is the answer until the request expires`() {
        val id = approvalOf(read(ask[0]))
        approvals.decide(id, approve = false)
        val out = read(ask[0])
        assertTrue(out.isError)
        assertEquals(Gateway.DENIED_MESSAGE, out.text)
        assertEquals(
            Gateway.DENIED,
            service
                .audit()!!
                .read()
                .last()
                .decision,
        )
        assertEquals(null, approvals.payload(id))
    }

    @Test
    fun `the push's key opens its own request until it is decided, and pairs nothing`() {
        val out = read(ask[0])
        val id = approvalOf(out)
        val key = pushed.single().second.substringAfter("key=")
        assertTrue(approvals.keyFits(id, key))
        assertTrue(approvals.keyFits(id, key)) // opening it twice is fine
        assertFalse(approvals.keyFits(id, key + "x"))
        assertFalse(approvals.keyFits(approvalOf(read(ask[1])), key)) // not another request's
        val payload = approvals.payload(id)!!
        approvals.decide(id, approve = true)
        assertFalse(approvals.keyFits(id, key))
        assertTrue(payload in read(ask[0]).text)
    }
}
