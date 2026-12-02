package chiro.core.pii

import chiro.core.clients.Trust
import chiro.core.gateway.DocumentText
import chiro.core.policy.Policies
import chiro.core.policy.Release
import chiro.core.policy.TierResolver
import chiro.core.redaction.GatewayRedaction
import chiro.core.service.VaultService
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.io.path.createTempDirectory
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class PiiDetectorTest {
    private val sample = Path.of(System.getProperty("chiro.sampleVault") ?: "../sample-vault")
    private val temp: Path = createTempDirectory("chiro-pii")
    private var server: HttpServer? = null

    @AfterTest
    fun cleanUp() {
        server?.stop(0)
        temp.toFile().deleteRecursively()
    }

    /** A stand-in for the PII service: fixed answers, and what it was sent. */
    private fun service(
        ready: Boolean = true,
        analyze: (String) -> String,
    ): String {
        val s = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        s.createContext("/health") { ex ->
            val body = """{"ready": $ready, "version": "l-test"}""".toByteArray()
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        s.createContext("/analyze") { ex ->
            val text = ex.requestBody.readAllBytes().toString(Charsets.UTF_8)
            val body = analyze(text).toByteArray()
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        s.start()
        server = s
        return "http://127.0.0.1:${s.address.port}"
    }

    @Test
    fun `maps Presidio's entities to chiro's types, drops what chiro does not redact, and counts in chars`() {
        // "😀 Max Mustermann, Musterstadt, 12.03.2026": the emoji is one code point, two chars.
        val text = "😀 Max Mustermann, Musterstadt, 12.03.2026, Firma GmbH"
        val url =
            service {
                """{"version": "l-test", "ms": 1.0, "results": [
                  {"type": "PERSON", "start": 2, "end": 16, "score": 0.9},
                  {"type": "LOCATION", "start": 18, "end": 29, "score": 0.9},
                  {"type": "DATE_TIME", "start": 31, "end": 41, "score": 0.9},
                  {"type": "ORGANIZATION", "start": 43, "end": 53, "score": 0.9},
                  {"type": "DE_TAX_ID", "start": 2, "end": 5, "score": 0.2}]}"""
            }
        val analysis = PresidioDetector(url).analyze(text)
        assertEquals("l-test", analysis.version)
        val d = analysis.detections.single()
        assertEquals("PERSON", d.type)
        assertEquals("Max Mustermann", text.substring(d.start, d.end))
        assertEquals("l-test", PresidioDetector(url).version())
    }

    @Test
    fun `an unreachable or unready service is unavailable, never an empty answer`() {
        assertFailsWith<PiiUnavailable> { PresidioDetector("http://127.0.0.1:9").analyze("Max Mustermann") }
        val url = service(ready = false) { "{}" }
        assertFailsWith<PiiUnavailable> { PresidioDetector(url).version() }
        assertEquals(null, PiiDetector.fromEnvironment(emptyMap()))
    }

    @Test
    fun `a service that does not answer in time is busy, one that takes no connection is not reachable`() {
        val release = CountDownLatch(1)
        val url =
            service {
                release.await(10, TimeUnit.SECONDS)
                "{}"
            }
        try {
            val busy =
                assertFailsWith<PiiUnavailable> {
                    PresidioDetector(url, timeout = Duration.ofMillis(300)).analyze("Max Mustermann")
                }
            assertEquals("the PII service at $url is busy: no answer within 300 ms", busy.message)
        } finally {
            release.countDown()
        }
        val gone = assertFailsWith<PiiUnavailable> { PresidioDetector("http://127.0.0.1:9").analyze("Max Mustermann") }
        assertTrue(gone.message!!.startsWith("the PII service at http://127.0.0.1:9 is not reachable ("), gone.message)
    }

    /** Finds "Mustermann" wherever it is, and counts what it was asked. */
    private class FakeDetector(
        var version: String = "v1",
    ) : PiiDetector {
        var calls = 0

        override fun version() = version

        override fun analyze(text: String): Analysis {
            calls++
            val found =
                Regex(
                    "Mustermann",
                ).findAll(text).map { Detection(it.range.first, it.range.last + 1, "PERSON", 0.9) }.toList()
            return Analysis(version, found)
        }
    }

    @Test
    fun `the worker analyses every Redacted and Ask document once per text and version, and nothing else`() {
        val vault = temp.resolve("vault")
        sample.toFile().copyRecursively(vault.toFile())
        vault.resolve(".chiro").toFile().deleteRecursively()
        val service = VaultService(vault).also { it.sync() }
        val snapshot = service.snapshot!!
        val policies = Policies.of(snapshot)!!
        val resolver = TierResolver(policies, snapshot.folderNotes)
        val wanted = PiiWorker.needsDetection(snapshot.documents, policies, resolver)
        val releases = wanted.map { Trust.CLOUD.release(policies, resolver.resolve(it).effective) }.toSet()
        assertEquals(setOf(Release.REDACTED, Release.APPROVE_REDACTED), releases)
        val open = snapshot.documents.filter { resolver.resolve(it).effective == "open" }
        assertTrue(open.isNotEmpty() && open.none { it in wanted })

        val detector = FakeDetector()
        val store = PiiStore.of(vault)
        val worker = PiiWorker(service, detector, store)
        worker.pass()
        assertEquals("ready", worker.status)
        val text = DocumentText(vault)
        val segments =
            wanted.flatMap { text.segments(it) + GatewayRedaction.fieldsOf(it).joined() }.filter { it.isNotBlank() }
        assertTrue(segments.all { store.get(it, "v1") != null })
        assertEquals(segments.toSet().size, detector.calls)

        worker.pass()
        assertEquals(segments.toSet().size, detector.calls)
        detector.version = "v2"
        worker.pass()
        assertEquals(2 * segments.toSet().size, detector.calls)
        worker.close()
    }

    @Test
    fun `a service that is down leaves the worker waiting`() {
        val vault = temp.resolve("vault")
        sample.toFile().copyRecursively(vault.toFile())
        val service = VaultService(vault).also { it.sync() }
        val worker = PiiWorker(service, PresidioDetector("http://127.0.0.1:9"), retryMinutes = 60)
        worker.pass()
        assertTrue(worker.status.startsWith("waiting: the PII service"), worker.status)
        worker.close()
    }
}
