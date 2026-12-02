package chiro.core.gateway

import chiro.core.clients.ClientRegistry
import chiro.core.policy.Policies
import chiro.core.policy.TierResolver
import chiro.core.service.VaultService
import chiro.core.vault.Location
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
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
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** `bulk_brake`: past N documents an hour, even Open text waits for approval. */
class BulkBrakeTest {
    private val sample = Path.of(System.getProperty("chiro.sampleVault") ?: "../sample-vault")
    private val vault: Path =
        createTempDirectory("chiro-brake").resolve("vault").also { sample.toFile().copyRecursively(it.toFile()) }

    private class MovingClock(
        var now: Instant = Instant.parse("2026-11-29T12:00:00Z"),
    ) : Clock() {
        override fun instant(): Instant = now

        override fun getZone(): ZoneId = ZoneOffset.UTC

        override fun withZone(zone: ZoneId?) = this
    }

    @AfterTest
    fun cleanUp() {
        vault.parent.toFile().deleteRecursively()
    }

    @Test
    fun `a client that reads too many documents in an hour has to ask, Open or not, and an hour later need not`() {
        val policiesFile = vault.resolve("00-09 System/01 Chiro/policies.yaml")
        policiesFile.writeText(policiesFile.readText().replace("  documents: 50", "  documents: 3"))
        val service = VaultService(vault).also { it.sync() }
        val policies = Policies.of(service.snapshot!!)!!
        assertEquals(3, policies.bulkBrake.documents)
        val clock = MovingClock()
        val gateway = Gateway(service, clock)
        val agent = ClientRegistry.of(service.snapshot!!).clients.single { it.name.startsWith("Lokaler Agent") }
        val resolver = TierResolver(policies, service.snapshot!!.folderNotes)
        val open =
            service.snapshot!!
                .documents
                .filter { it.location.zone == Location.Zone.VAULT && it.meta.id != null && it.meta.flags.isEmpty() }
                .filter { resolver.resolve(it).effective in setOf("open", "redacted") }
                .map { it.meta.id!! }
        assertTrue(open.size >= 4)

        fun read(id: String) = gateway.call(agent, Gateway.GET_DOCUMENT, JsonObject(mapOf("id" to JsonPrimitive(id))))

        open.take(3).forEach { assertTrue("<<<chiro-document" in read(it).text) }
        val fourth = read(open[3])
        assertFalse("<<<chiro-document" in fourth.text)
        assertTrue("bulk brake: 3 documents in the last hour" in fourth.text, fourth.text)
        assertEquals(
            Gateway.APPROVAL_REQUIRED,
            service
                .audit()!!
                .read()
                .last()
                .decision,
        )
        // One it read already is read again without counting twice.
        assertTrue("<<<chiro-document" in read(open[0]).text)

        clock.now = clock.now.plus(Duration.ofMinutes(61))
        assertTrue("<<<chiro-document" in read(open[3]).text)
    }

    @Test
    fun `kilobytes count every answer`() {
        val brake = BulkBrake(MovingClock())
        val limits = Policies.BulkBrake(documents = 50, kilobytes = 1)
        brake.record("c", null, 900)
        assertEquals(null, brake.stops("c", limits, "D1", 100))
        assertEquals("bulk brake: 1 KB in the last hour", brake.stops("c", limits, "D1", 200))
        assertEquals(null, brake.stops("other", limits, "D1", 200))
    }
}
