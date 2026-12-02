package chiro.core.search

import com.sun.net.httpserver.HttpServer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.net.InetSocketAddress
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/** `search_model`: what the embedder tells a fake Ollama about keep_alive. */
class OllamaKeepAliveTest {
    private val bodies = LinkedBlockingQueue<JsonObject>()
    private val server =
        HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/api/embed") { exchange ->
                val body = Json.parseToJsonElement(exchange.requestBody.readAllBytes().decodeToString()).jsonObject
                bodies.add(body)
                val n = body["input"]!!.jsonArray.size
                val answer = """{"embeddings":[${List(n) { "[1.0,0.0]" }.joinToString(",")}]}""".toByteArray()
                exchange.sendResponseHeaders(200, answer.size.toLong())
                exchange.responseBody.use { it.write(answer) }
            }
            start()
        }
    private val embedder = OllamaEmbedder("http://127.0.0.1:${server.address.port}", "embeddinggemma")

    @AfterTest
    fun stop() = server.stop(0)

    private fun next() = assertNotNull(bodies.poll(5, TimeUnit.SECONDS), "no request to Ollama")

    private fun JsonObject.keepAlive() = this["keep_alive"]?.jsonPrimitive?.content

    @Test
    fun `idle sends no keep_alive and loads nothing`() {
        embedder.keepLoaded(false)
        embedder.embedQuery("Hundesteuer")
        val body = next()
        assertNull(body.keepAlive())
        assertEquals(1, body["input"]!!.jsonArray.size)
        assertNull(bodies.poll(200, TimeUnit.MILLISECONDS))
    }

    @Test
    fun `keep preloads once, every request keeps it, and idle unloads it`() {
        embedder.keepLoaded(true)
        val preload = next()
        assertEquals("-1", preload.keepAlive())
        assertEquals(0, preload["input"]!!.jsonArray.size)
        embedder.keepLoaded(true)
        assertNull(bodies.poll(200, TimeUnit.MILLISECONDS), "a second keep loads again")

        embedder.embedQuery("Hundesteuer")
        assertEquals("-1", next().keepAlive())
        embedder.embedDocuments(listOf("a", "b"))
        assertEquals("-1", next().keepAlive())

        embedder.keepLoaded(false)
        assertEquals("0", next().keepAlive())
        embedder.embedQuery("Hundesteuer")
        assertNull(next().keepAlive())
    }

    @Test
    fun `an unreachable Ollama is only logged`() {
        server.stop(0)
        embedder.keepLoaded(true)
        embedder.keepLoaded(false)
    }
}
