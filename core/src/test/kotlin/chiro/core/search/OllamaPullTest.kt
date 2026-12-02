package chiro.core.search

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Chiro gets its embedding model into Ollama itself, instead of `ollama pull` by hand. */
class OllamaPullTest {
    @Volatile
    private var has = false

    @Volatile
    private var pullAnswer: List<String> =
        listOf(
            """{"status":"pulling manifest"}""",
            """{"status":"pulling abc","total":200,"completed":50}""",
            """{"status":"pulling abc","total":200,"completed":200}""",
            """{"status":"success"}""",
        )
    private val pulls = AtomicInteger()

    /** Holds a pull's answer until released, to see the status meanwhile. */
    @Volatile
    private var hold: CountDownLatch? = null

    private fun HttpExchange.answer(
        code: Int,
        text: String,
    ) {
        val bytes = text.toByteArray()
        sendResponseHeaders(code, bytes.size.toLong())
        responseBody.use { it.write(bytes) }
    }

    private val server =
        HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/api/embed") { exchange ->
                val n =
                    Regex("\"input\":\\[(.*)]")
                        .find(exchange.requestBody.readAllBytes().decodeToString())!!
                        .groupValues[1]
                        .count { it == '"' } / 2
                if (!has) {
                    exchange.answer(404, """{"error":"model \"embeddinggemma\" not found, try pulling it first"}""")
                } else {
                    exchange.answer(200, """{"embeddings":[${List(n) { "[1.0,0.0]" }.joinToString(",")}]}""")
                }
            }
            createContext("/api/pull") { exchange ->
                pulls.incrementAndGet()
                exchange.requestBody.readAllBytes()
                exchange.sendResponseHeaders(200, 0)
                exchange.responseBody.use { out ->
                    pullAnswer.forEachIndexed { i, line ->
                        if (i == 2) hold?.await(5, TimeUnit.SECONDS)
                        // Ollama has the model before it says so.
                        if (line.contains("success")) has = true
                        out.write((line + "\n").toByteArray())
                        out.flush()
                    }
                }
            }
            executor =
                java.util.concurrent.Executors
                    .newFixedThreadPool(4)
            start()
        }
    private val embedder = OllamaEmbedder("http://127.0.0.1:${server.address.port}", "embeddinggemma")

    @AfterTest
    fun stop() = server.stop(0)

    @Test
    fun `documents wait while Ollama gets the model, then embed`() {
        val vectors = embedder.embedDocuments(listOf("a", "b"))
        assertEquals(2, vectors.size)
        assertEquals(1, pulls.get())
        assertNull(embedder.status)
        embedder.embedDocuments(listOf("c"))
        assertEquals(1, pulls.get(), "a model Ollama has is not got again")
    }

    @Test
    fun `the status says how far, and a search does not wait for it`() {
        hold = CountDownLatch(1)
        val failed = assertFailsWith<EmbeddingException> { embedder.embedQuery("Hundesteuer") }
        assertTrue(failed.message!!.contains("until then search uses words alone"))
        val deadline = System.currentTimeMillis() + 5000
        while (embedder.status != "getting embeddinggemma from Ollama: 25%" && System.currentTimeMillis() < deadline) {
            Thread.sleep(20)
        }
        assertEquals("getting embeddinggemma from Ollama: 25%", embedder.status)
        hold!!.countDown()
        while (embedder.status != null && System.currentTimeMillis() < deadline) Thread.sleep(20)
        assertNull(embedder.status)
        assertEquals(2, embedder.embedQuery("Hundesteuer").size)
        assertEquals(1, pulls.get())
    }

    @Test
    fun `a pull Ollama refuses is an embedding failure with its reason`() {
        pullAnswer =
            listOf("""{"status":"pulling manifest"}""", """{"error":"pull model manifest: file does not exist"}""")
        val failed = assertFailsWith<EmbeddingException> { embedder.embedDocuments(listOf("a")) }
        assertEquals("Ollama could not get embeddinggemma: pull model manifest: file does not exist", failed.message)
        assertNull(embedder.status)
    }
}
