package chiro.core.clients

import chiro.core.journal.JournalEvent
import chiro.core.policy.Policies
import chiro.core.service.VaultService
import java.nio.file.Path
import kotlin.io.path.createTempDirectory
import kotlin.io.path.readText
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ClientsTest {
    private val sample = Path.of(System.getProperty("chiro.sampleVault") ?: "../sample-vault")
    private val system = sample.resolve("00-09 System/01 Chiro")
    private val clientsYaml = system.resolve("clients.yaml").readText()
    private val policies = Policies.load(system.resolve("policies.yaml"))
    private val temp: Path = createTempDirectory("chiro-clients")

    // The sample vault's tokens are synthetic, written by the generator (tools/sample-vault-gen).
    private val desktopToken = "sample-token-claude-desktop"
    private val agentToken = "sample-token-local-agent"

    @AfterTest
    fun cleanUp() {
        temp.toFile().deleteRecursively()
    }

    @Test
    fun `a token signs in as the client whose hash it has, never as the classifier or a chat`() {
        val registry = ClientRegistry.parse(clientsYaml)
        assertEquals(4, registry.clients.size)
        assertEquals("Claude Desktop (Laptop)", registry.authenticate(desktopToken)?.name)
        assertEquals(Trust.LOCAL, registry.authenticate(agentToken)?.trust)
        assertNull(registry.authenticate("sample-token-claude-desktop "))
        assertNull(registry.authenticate(""))
        assertNull(registry.authenticate(Tokens.sha256(desktopToken))) // the hash itself is no token
        // What chiro calls itself never connects, whatever a hand-written entry holds.
        for (kind in listOf("classifier", "chat")) {
            val own = registry.clients.single { it.kind == kind }
            assertFalse(own.connects)
            val withToken = own.copy(tokenSha256 = Tokens.sha256("x"))
            assertNull(ClientRegistry(listOf(withToken)).authenticate("x"))
        }
    }

    @Test
    fun `tokens are 256 random bits behind a prefix, kept as their SHA-256`() {
        val a = Tokens.generate()
        val b = Tokens.generate()
        assertTrue(Regex("^chiro_[A-Za-z0-9_-]{43}$").matches(a), a)
        assertNotEquals(a, b)
        assertEquals(64, Tokens.sha256(a).length)
        assertTrue(Tokens.sameHash(Tokens.sha256(a), Tokens.sha256(a).uppercase()))
        assertFalse(Tokens.sameHash(Tokens.sha256(a), Tokens.sha256(b)))
    }

    @Test
    fun `with a PII detector the limit reaches the tier before the server-only one`() {
        assertEquals("ask", ClientLimits.servable(policies, Trust.CLOUD, redacts = true))
        assertEquals("ask", ClientLimits.servable(policies, Trust.LOCAL, redacts = true))
        val client = ApiClient("01M9GHX1E0VWM8DPPA46AAT04C", "c", Trust.CLOUD, "ask")
        assertEquals("ask", client.limit(policies, redacts = true))
        assertEquals("ask", client.copy(tierLimit = "sealed").limit(policies, redacts = true)) // never sealed
    }

    @Test
    fun `without a PII detector a cloud client sees Open at most, a local one up to Ask`() {
        assertEquals("open", ClientLimits.servable(policies, Trust.CLOUD))
        assertEquals("ask", ClientLimits.servable(policies, Trust.LOCAL))
        val client = ApiClient("01M9GHX1E0VWM8DPPA46AAT04C", "c", Trust.CLOUD, "ask")
        assertEquals("open", client.limit(policies)) // capped
        assertEquals("open", client.copy(tierLimit = null).limit(policies)) // default Open
        assertEquals("open", client.copy(tierLimit = "nonsense").limit(policies)) // deny by default
        assertEquals("redacted", client.copy(trust = Trust.LOCAL, tierLimit = "redacted").limit(policies))
        assertEquals("ask", client.copy(trust = Trust.LOCAL, tierLimit = "sealed").limit(policies)) // never sealed
    }

    @Test
    fun `edits keep every other line of clients yaml as it was`() {
        val commented =
            clientsYaml.replace("    tier_limit: open\n", "    tier_limit: open   # only manuals\n") +
                "# kept at the end\n"
        val client =
            ApiClient(
                id = "01MA0000000000000000000000",
                name = "Agent \"Nord\"",
                trust = Trust.CLOUD,
                tierLimit = "open",
                tokenSha256 = Tokens.sha256("t"),
                created = "2026-12-20T10:00:00+01:00",
            )
        val added = ClientsFile.add(commented, client)
        assertTrue(added.startsWith(commented.removeSuffix("# kept at the end\n")), added)
        assertTrue(added.endsWith("# kept at the end\n"), added)
        assertEquals("Agent \"Nord\"", ClientRegistry.parse(added).authenticate("t")?.name)

        val limited = ClientsFile.setLimit(added, "01M9GHX1E0VWM8DPPA46AAT04C", "redacted")
        assertTrue("    tier_limit: redacted   # only manuals\n" in limited, limited)
        assertEquals(2, limited.lines().count { "tier_limit: redacted" in it }) // and the local agent's own

        val revoked = ClientsFile.revoke(limited, client.id, "2026-12-21T09:00:00+01:00")
        assertNull(ClientRegistry.parse(revoked).authenticate("t"))
        assertEquals(added.lines().size + 1, revoked.lines().size)

        val first = ClientsFile.add(ClientsFile.EMPTY, client)
        assertEquals("chiro: 0\nclients:\n  - id: ${client.id}", first.lines().take(3).joinToString("\n"))
        assertEquals(listOf(client), ClientRegistry.parse(first).clients)
        assertFailsWith<IllegalArgumentException> { ClientsFile.add(first, client) }
        assertFailsWith<IllegalArgumentException> { ClientsFile.revoke(first, "01MB0000000000000000000000", "x") }
    }

    @Test
    fun `the owner adds a client, changes its limit and revokes it, each journalled`() {
        val vault = temp.resolve("vault").also { sample.toFile().copyRecursively(it.toFile()) }
        val service = VaultService(vault).also { it.sync() }
        val admin = ClientAdmin(service)

        val created = admin.add("Claude Code (Mac)")
        assertEquals("open", created.client.tierLimit)
        assertEquals(Trust.CLOUD, created.client.trust)
        assertEquals(WriteMode.NONE, created.client.writeMode)
        assertEquals(
            created.client.id,
            admin
                .list()
                .let { ClientRegistry(it) }
                .authenticate(created.token)
                ?.id,
        )
        assertFalse(created.token in vault.resolve("00-09 System/01 Chiro/clients.yaml").readText())

        val refused = assertFailsWith<IllegalArgumentException> { admin.setLimit(created.client.id, "redacted") }
        assertTrue("no PII detector" in refused.message!!, refused.message)
        assertFailsWith<IllegalArgumentException> { admin.setLimit("0A81", "sealed") }

        val raise = admin.previewLimit("0A81", "ask") // the local agent, at redacted
        assertTrue(raise.raises)
        assertEquals(listOf("ask"), raise.documents.keys.toList())
        assertTrue(raise.documents.getValue("ask") > 0)
        admin.setLimit("0A81", "ask")
        assertEquals("ask", admin.list().single { it.id.endsWith("0A81") }.tierLimit)

        admin.revoke(created.client.id)
        assertNull(ClientRegistry(admin.list()).authenticate(created.token))
        assertFailsWith<IllegalArgumentException> { admin.revoke(created.client.id) }
        assertFailsWith<IllegalArgumentException> { admin.revoke("HZHX62") } // the classifier has no token

        val events = service.journal()!!.read().filter { it.type == JournalEvent.CLIENT_CHANGED }
        assertEquals(listOf("added", "tier_limit redacted -> ask", "revoked"), events.map { it.change })
        assertTrue(events.all { it.by == "user" })
    }
}
