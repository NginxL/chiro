package chiro.core.ai

import chiro.core.config.Environment
import com.sun.net.httpserver.HttpServer
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.net.InetSocketAddress
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId
import kotlin.io.path.createTempDirectory
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** What chiro's calls to a provider use in a month, the budget held against it, and the estimate. */
class AiUsageTest {
    private val root = createTempDirectory("chiro-ai-usage")
    private val file = root.resolve("ai-usage.json")

    /** A clock the test moves. */
    private class Moving(
        var now: Instant,
        private val zone: ZoneId = ZoneId.of("Europe/Berlin"),
    ) : Clock() {
        override fun instant(): Instant = now

        override fun getZone(): ZoneId = zone

        override fun withZone(zone: ZoneId): Clock = Moving(now, zone)
    }

    private val clock = Moving(Instant.parse("2031-03-14T09:00:00Z"))
    private val usage = AiUsage(file, clock)

    /** The requests the provider got, and whether each answer names the tokens it used. */
    private var calls = 0
    private var reports = true

    private val server =
        HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/v1/chat/completions") { exchange ->
                val asked = exchange.requestBody.readAllBytes().decodeToString()
                calls++
                val used = if (reports) ""","usage":{"prompt_tokens":700,"completion_tokens":300}""" else ""
                val body =
                    if ("\"stream\":true" in asked.replace(" ", "")) {
                        "data: {\"choices\":[{\"delta\":{\"content\":\"Ja.\"}}]}\n\n" +
                            "data: {\"choices\":[{\"delta\":{},\"finish_reason\":\"stop\"}]}\n\n" +
                            "data: {\"choices\":[]$used}\n\n" +
                            "data: [DONE]\n\n"
                    } else {
                        """{"choices":[{"message":{"content":"{\"n\":1}"},"finish_reason":"stop"}]$used}"""
                    }
                val bytes = body.encodeToByteArray()
                exchange.sendResponseHeaders(200, bytes.size.toLong())
                exchange.responseBody.use { it.write(bytes) }
            }
            start()
        }

    private fun provider(
        budget: Long? = null,
        inputPrice: Double? = null,
        outputPrice: Double? = null,
    ) = Provider(
        id = "router",
        name = "Router",
        type = Provider.TYPE_OPENAI,
        baseUrl = "http://127.0.0.1:${server.address.port}/v1",
        budgetTokens = budget,
        inputPrice = inputPrice,
        outputPrice = outputPrice,
    )

    private var set = AiSettings()

    private val providers = Providers(settings = { set }, env = { Environment.of(emptyMap()) }, usage = usage)

    private val schema = buildJsonObject { put("type", "object") }

    @AfterTest
    fun cleanUp() {
        server.stop(0)
        root.toFile().deleteRecursively()
    }

    @Test
    fun `tokens are counted per provider and calendar month, and a new month starts at nothing`() {
        assertEquals(MonthUsage(), usage.of("router"))
        usage.add("router", 700, 300)
        usage.add("router", 50, null)
        usage.add("ollama", null, null)
        assertEquals(MonthUsage(inputTokens = 750, outputTokens = 300, calls = 2), usage.of("router"))
        assertEquals(1050, usage.of("router").tokens)
        // A provider that names no tokens still made a call.
        assertEquals(MonthUsage(calls = 1), usage.of("ollama"))

        // The month is the server's: 23:30 UTC on the 31st is April already in Berlin.
        clock.now = Instant.parse("2031-03-31T22:30:00Z")
        assertEquals(YearMonth.of(2031, 4), usage.month())
        assertEquals(MonthUsage(), usage.of("router"))
        usage.add("router", 10, 5)
        assertEquals(MonthUsage(10, 5, 1), usage.of("router"))
        assertEquals(MonthUsage(750, 300, 2), usage.of("router", YearMonth.of(2031, 3)))

        // Another view of the same file reads the same months: a command beside the server counts into them.
        assertEquals(MonthUsage(10, 5, 1), AiUsage(file, clock).of("router"))
        // The file holds counts and nothing else.
        assertEquals(
            setOf("months", "2031-03", "2031-04", "router", "ollama", "inputTokens", "outputTokens", "calls"),
            Regex("\"([^\"]+)\"").findAll(file.readText()).map { it.groupValues[1] }.toSet(),
        )
    }

    @Test
    fun `a year of months is kept, and a file that cannot be read counts from nothing`() {
        for (month in 0 until 14) {
            clock.now =
                LocalDate
                    .of(2031, 1, 15)
                    .plusMonths(month.toLong())
                    .atStartOfDay(ZoneId.of("UTC"))
                    .toInstant()
            usage.add("router", 1, 1)
        }
        assertEquals(MonthUsage(), usage.of("router", YearMonth.of(2031, 2)))
        assertEquals(MonthUsage(1, 1, 1), usage.of("router", YearMonth.of(2031, 3)))
        assertEquals(MonthUsage(1, 1, 1), usage.of("router", YearMonth.of(2032, 2)))

        file.writeText("not json")
        assertEquals(MonthUsage(), usage.of("router"))
        usage.add("router", 2, 3)
        assertEquals(MonthUsage(2, 3, 1), usage.of("router"))
    }

    @Test
    fun `a number of tokens is written short`() {
        assertEquals("0", TokenCount.short(0))
        assertEquals("950", TokenCount.short(950))
        assertEquals("1.0k", TokenCount.short(1_000))
        assertEquals("18.4k", TokenCount.short(18_400))
        assertEquals("100k", TokenCount.short(99_950))
        assertEquals("250k", TokenCount.short(250_000))
        assertEquals("1.0M", TokenCount.short(999_500))
        assertEquals("2.0M", TokenCount.short(2_000_000))
    }

    @Test
    fun `prices give an estimate, and a provider without prices gives none`() {
        assertNull(provider().estimate(1_000_000, 1_000_000))
        assertEquals(3.0 + 7.5, provider(inputPrice = 3.0, outputPrice = 15.0).estimate(1_000_000, 500_000))
        // One price alone counts what it is for.
        assertEquals(0.25, provider(outputPrice = 5.0).estimate(9_000_000, 50_000))
        assertEquals(0.0, provider(inputPrice = 0.0, outputPrice = 0.0).estimate(10, 10))

        assertEquals(emptyList(), provider(budget = 2_000_000, inputPrice = 0.8, outputPrice = 4.0).problems())
        assertTrue(provider(budget = 0).problems().single().startsWith("A monthly budget"))
        assertTrue(provider(budget = -5).problems().single().startsWith("A monthly budget"))
        assertTrue(provider(inputPrice = -1.0).problems().single().startsWith("A price per million tokens"))
        assertTrue(provider(outputPrice = Double.NaN).problems().single().startsWith("A price per million tokens"))
    }

    @Test
    fun `every call counts, and none starts once the month's budget is used up`() {
        set = AiSettings(providers = listOf(provider(budget = 1_500, inputPrice = 2.0, outputPrice = 10.0)))
        val router = providers.find("router")!!
        assertNull(providers.unusable(router))
        assertNull(providers.exhausted(router))
        assertEquals(LocalDate.of(2031, 4, 1), providers.spent(router).resets)

        providers.classifierModel(router, "small").let { model ->
            model.answer("system", "user", schema)
            assertEquals(MonthUsage(700, 300, 1), usage.of("router"))
            assertFalse(providers.spent(router).exhausted)
            // 1000 of 1500 are used: the next call still starts, and takes the month over its budget.
            model.answer("system", "user", schema)
            assertEquals(2, calls)
            assertEquals(MonthUsage(1400, 600, 2), usage.of("router"))

            val spent = providers.exhausted(router)!!
            assertEquals(
                "Monthly budget of \"Router\" is used up (2.0k of 1.5k tokens). " +
                    "It starts again on 1 April, or raise it under AI providers.",
                spent.message(),
            )
            assertEquals(
                "its monthly budget is used up (2.0k of 1.5k tokens); it starts again on 1 April, " +
                    "or raise it under AI providers",
                providers.unusable(router),
            )
            assertEquals((1400 * 2.0 + 600 * 10.0) / 1_000_000.0, spent.cost)

            // Nothing leaves: the provider is not asked.
            val refused = assertFailsWith<BudgetReached> { model.answer("system", "user", schema) }
            assertEquals(providers.unusable(router), refused.reason)
            assertEquals(2, calls)
            (model as AutoCloseable).close()
        }

        providers.chatModel(router, "small").use { chat ->
            assertEquals(providers.exhausted(router)!!.message(), chat.refusal())
            assertFailsWith<BudgetReached> {
                chat.reply(
                    ChatRequest("system", listOf(ChatMessage(ChatMessage.USER, "Hallo"))),
                )
            }
            assertEquals(2, calls)

            // A budget raised on the page counts at once, for a model that is open already.
            set = AiSettings(providers = listOf(provider(budget = 5_000)))
            assertNull(chat.refusal())
            assertEquals(
                "Ja.",
                chat.reply(ChatRequest("system", listOf(ChatMessage(ChatMessage.USER, "Hallo")))).message.text,
            )
            assertEquals(MonthUsage(2100, 900, 3), usage.of("router"))
        }

        // The next month starts at nothing.
        set = AiSettings(providers = listOf(provider(budget = 1_500)))
        assertTrue(providers.spent(providers.find("router")!!).exhausted)
        clock.now = Instant.parse("2031-04-02T09:00:00Z")
        assertNull(providers.unusable(providers.find("router")!!))
    }

    @Test
    fun `a provider without a budget is only counted, and one that names no tokens never reaches a budget`() {
        set = AiSettings(providers = listOf(provider()))
        val router = providers.find("router")!!
        providers.classifierModel(router, "small").let { model ->
            repeat(3) { model.answer("system", "user", schema) }
            (model as AutoCloseable).close()
        }
        assertEquals(MonthUsage(2100, 900, 3), usage.of("router"))
        assertNull(providers.exhausted(router))
        assertNull(providers.spent(router).cost)

        // 3000 are used. A call whose answer names no tokens is counted as a call and adds none.
        reports = false
        set = AiSettings(providers = listOf(provider(budget = 3_001)))
        providers.classifierModel(providers.find("router")!!, "small").let { model ->
            repeat(2) { model.answer("system", "user", schema) }
            (model as AutoCloseable).close()
        }
        assertEquals(MonthUsage(2100, 900, 5), usage.of("router"))
        assertNull(providers.exhausted(providers.find("router")!!))
    }

    @Test
    fun `Anthropic's API takes a budget and prices from a setting with its id, and nothing else`() {
        set =
            AiSettings(
                providers =
                    listOf(
                        Provider(
                            id = "anthropic",
                            name = "Something else",
                            type = Provider.TYPE_OPENAI,
                            baseUrl = "http://127.0.0.1:1/v1",
                            trust = "local",
                            budgetTokens = 2_000_000,
                            inputPrice = 1.0,
                            outputPrice = 5.0,
                        ),
                    ),
            )
        val builtIn = providers.all().single()
        assertEquals(Provider.BUILT_IN.copy(budgetTokens = 2_000_000, inputPrice = 1.0, outputPrice = 5.0), builtIn)
        assertTrue(builtIn.builtIn)
        assertNull(builtIn.address)

        // Without a place to count, no budget holds: nothing is known about the month.
        val uncounted = Providers(settings = { set }, env = { Environment.of(emptyMap()) })
        assertNull(uncounted.exhausted(builtIn))
        assertEquals(MonthUsage(), uncounted.spent(builtIn).used)
    }
}
