package chiro.core.chat

import chiro.core.ai.ChatMessage
import java.nio.file.Files
import java.nio.file.attribute.FileTime
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import kotlin.io.path.createTempDirectory
import kotlin.io.path.exists
import kotlin.io.path.writeText
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ConversationsTest {
    private val dir = createTempDirectory("chiro-conversations")

    private class Ticking(
        var now: Instant = Instant.parse("2031-03-04T09:00:00Z"),
    ) : Clock() {
        override fun instant(): Instant = now

        override fun getZone() = ZoneOffset.UTC

        override fun withZone(zone: java.time.ZoneId?) = this
    }

    private val clock = Ticking()
    private val store = Conversations(dir.resolve("chat"), clock)

    @AfterTest
    fun cleanUp() {
        dir.toFile().deleteRecursively()
    }

    @Test
    fun `a conversation is kept as written and listed newest first`() {
        val first = store.create("01HZX0000000000000000000AA", "Chat (Test)")
        clock.now += Duration.ofMinutes(1)
        val second = store.create("01HZX0000000000000000000AA", "Chat (Test)")
        clock.now += Duration.ofMinutes(1)
        val written =
            store.save(
                first.copy(
                    title = Conversations.title("Was zahle ich\nfür Strom?"),
                    items = listOf(ChatItem(ChatItem.USER, text = "Was zahle ich\nfür Strom?")),
                    messages = listOf(ChatMessage(ChatMessage.USER, "Was zahle ich\nfür Strom?")),
                    inputTokens = 12,
                    calls = 1,
                ),
            )

        assertEquals("Was zahle ich für Strom?", written.title)
        assertEquals(written, store.get(first.id))
        assertEquals(listOf(first.id, second.id), store.all().map { it.id })
        assertNull(store.get("../../etc/passwd"))
        assertNull(store.get("01HZX0000000000000000000ZZ"))
        assertEquals(80, Conversations.title("x".repeat(200)).length)
    }

    @Test
    fun `conversations go when their time is up, or when the owner removes them`() {
        val old = store.create("01HZX0000000000000000000AA", "Chat (Test)")
        clock.now += Duration.ofDays(6)
        val running = store.create("01HZX0000000000000000000AA", "Chat (Test)")
        val fresh = store.create("01HZX0000000000000000000AA", "Chat (Test)")
        // A file chiro cannot read goes by its own age.
        val broken = dir.resolve("chat").resolve("01HZX0000000000000000000BB.json")
        broken.writeText("{")
        Files.setLastModifiedTime(broken, FileTime.from(clock.now))
        clock.now += Duration.ofDays(2)

        assertEquals(1, store.prune(7))
        assertNull(store.get(old.id))
        assertEquals(setOf(running.id, fresh.id), store.all().map { it.id }.toSet())

        // At 0 days they stay until they are removed.
        assertEquals(0, store.prune(0))
        // A day later, all but the conversation a turn runs in are older than a day.
        clock.now += Duration.ofDays(1)
        assertEquals(2, store.prune(1, keep = setOf(running.id)))
        assertEquals(listOf(running.id), store.all().map { it.id })
        assertFalse(broken.exists())

        assertTrue(store.remove(running.id))
        assertFalse(store.remove(running.id))
        store.create("01HZX0000000000000000000AA", "Chat (Test)")
        store.create("01HZX0000000000000000000AA", "Chat (Test)")
        assertEquals(2, store.removeAll())
        assertTrue(store.all().isEmpty())
    }
}
