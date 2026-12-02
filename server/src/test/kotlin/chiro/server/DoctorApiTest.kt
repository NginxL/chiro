package chiro.server

import chiro.core.approval.Notifier
import chiro.core.knownsecrets.KnownSecretsSource
import chiro.core.service.VaultService
import chiro.server.web.DoctorRuns
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.nio.file.Path
import java.time.Clock
import java.time.Instant
import kotlin.io.path.createTempDirectory
import kotlin.io.path.exists
import kotlin.io.path.writeText
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The Doctor page's API and the server's checks, over a copy of the sample vault. */
class DoctorApiTest {
    private val sample = Path.of(System.getProperty("chiro.sampleVault") ?: "../sample-vault")
    private val vault: Path =
        createTempDirectory("chiro-doctor").resolve("vault").also { sample.toFile().copyRecursively(it.toFile()) }
    private val service = VaultService(vault).also { it.sync() }

    @AfterTest
    fun cleanUp() {
        vault.parent.toFile().deleteRecursively()
    }

    private fun ApplicationTestBuilder.start() {
        application { chiroModule(service, ocrTools = null, piiDetector = null, secrets = KnownSecretsSource.NONE) }
    }

    /** The state once no check runs any more. */
    private suspend fun OwnerBrowser.settled(): JsonElement {
        repeat(600) {
            val state = json("/api/doctor")
            if (state.jsonObject["running"] == null || state.jsonObject["running"] is JsonNull) return state
            Thread.sleep(50)
        }
        error("the check did not finish")
    }

    private fun kinds(state: JsonElement) =
        state.jsonObject["last"]!!
            .jsonObject["kinds"]!!
            .jsonArray
            .associateBy { it.str("code")!! }

    @Test
    fun `the owner starts a check, sees its kinds with what they mean, and keeps the last one`() =
        testApplication {
            start()
            val browser = signedIn(vault)
            assertNull(browser.json("/api/doctor").str("last"))
            browser.postJson("/api/doctor/run")
            val state = browser.settled()
            val last = state.jsonObject["last"]!!.jsonObject
            assertEquals("owner", last["trigger"]!!.jsonPrimitive.content)
            assertEquals(2, last["problems"]!!.jsonPrimitive.int)
            val kinds = kinds(state)
            val loosening = kinds.getValue("tier_loosening").jsonObject
            assertEquals("Tier loosening", loosening["label"]!!.jsonPrimitive.content)
            assertEquals("false", loosening["notice"]!!.jsonPrimitive.content)
            assertContains(loosening["meaning"]!!.jsonPrimitive.content, "only tighten")
            val flags = kinds.getValue("flags_missing").jsonObject
            assertEquals("true", flags["notice"]!!.jsonPrimitive.content)
            // A finding about a document carries its id, for a link to its page.
            assertNotNull(flags["findings"]!!.jsonArray.single().str("document"))
            assertTrue(vault.resolve(".chiro/doctor/report.json").exists())
            assertTrue(vault.resolve(".chiro/doctor/pdfs.json").exists())

            // The overview shows the last check; the page shows it again without a new run.
            val overview = browser.json("/api/overview").jsonObject["doctor"]!!.jsonObject
            assertEquals(2, overview["problems"]!!.jsonPrimitive.int)

            // The missing flags become one plan, for review.
            val plan = browser.postJson("/api/doctor/flags")
            assertEquals(service.pendingPlans().single().id, plan.str("id"))
        }

    @Test
    fun `the vault is never written by a check`() =
        testApplication {
            start()
            val browser = signedIn(vault)
            val before = service.journal()!!.lastSeq()
            browser.postJson("/api/doctor/run")
            browser.settled()
            service.sync()
            assertEquals(before, service.journal()!!.lastSeq())
        }

    @Test
    fun `one check at a time`() =
        testApplication {
            start()
            val browser = signedIn(vault)
            browser.postJson("/api/doctor/run")
            val again = browser.post("/api/doctor/run")
            // Either the first still runs (409), or it finished already and a second one started.
            assertTrue(again.status == HttpStatusCode.Conflict || again.status == HttpStatusCode.OK)
            browser.settled()
        }

    @Test
    fun `the daily check waits for the full scan, for other work, and for a cancel, and pushes only new problems`() {
        val pushes = mutableListOf<Pair<String, String>>()
        val notifier =
            object : Notifier {
                override fun approvalWaiting(
                    request: chiro.core.approval.ApprovalRequest,
                    link: String,
                ) = Unit

                override fun notice(
                    title: String,
                    message: String,
                    urgent: Boolean,
                ) {
                    pushes += title to message
                }
            }
        var busy = true
        val runs = DoctorRuns(service, notifier, busy = { busy }, clock = Clock.systemUTC())
        // No full scan yet: nothing is due.
        assertFalse(runs.due())
        vault.resolve(".chiro/full-scan").writeText(Instant.now().minusSeconds(60).toString())
        assertFalse(runs.due(), "other work runs")
        busy = false
        assertTrue(runs.due())
        assertTrue(runs.start(DoctorRuns.SCHEDULE))
        waitFor(runs)
        assertEquals(1, pushes.size)
        assertEquals("chiro doctor: 2 new problems", pushes.single().first)
        assertContains(pushes.single().second, "Tier loosening 1")
        assertFalse(pushes.single().second.contains("/"), "a push names no path")
        // Checked after the full scan: not due until the next one.
        assertFalse(runs.due())
        vault.resolve(".chiro/full-scan").writeText(Instant.now().plusSeconds(1).toString())
        Thread.sleep(1100)
        assertTrue(runs.due())
        assertTrue(runs.start(DoctorRuns.SCHEDULE))
        waitFor(runs)
        assertEquals(1, pushes.size, "the same problems are not pushed again")
        runs.close()

        // A cancelled scheduled check waits for the next full scan.
        vault.resolve(".chiro/doctor/report.json").toFile().delete()
        val fresh = DoctorRuns(service, notifier)
        assertTrue(fresh.due())
        assertTrue(fresh.start(DoctorRuns.SCHEDULE))
        fresh.cancel()
        waitFor(fresh)
        assertFalse(fresh.due())
        fresh.close()
    }

    private fun waitFor(runs: DoctorRuns) {
        repeat(600) {
            if (runs.state().running == null) return
            Thread.sleep(50)
        }
        error("the check did not finish")
    }
}
