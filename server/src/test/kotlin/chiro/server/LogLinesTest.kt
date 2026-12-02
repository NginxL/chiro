package chiro.server

import chiro.core.journal.JournalEvent
import java.net.InetSocketAddress
import java.nio.channels.ServerSocketChannel
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** What the server's log tells a self-hoster at start, and how it words the journal. */
class LogLinesTest {
    @Test
    fun `the first line names the version, the short commit and the port`() {
        assertEquals("chiro 1.4.0 (9f3c2ab), port 8080", LogLines.version(8080, "1.4.0", "9f3c2ab0d1e2f3a4b5c6"))
        assertEquals("chiro dev, port 8123", LogLines.version(8123, "dev", "unknown"))
    }

    @Test
    fun `a port another program listens on is said in one line, a free one passes`() {
        ServerSocketChannel.open().use { other ->
            other.bind(InetSocketAddress("0.0.0.0", 0))
            val port = (other.localAddress as InetSocketAddress).port
            val problem = assertNotNull(LogLines.portProblem(port))
            assertEquals(
                "Port $port is in use: another program, or another chiro, listens there. " +
                    "Stop it, or start chiro on another port (CHIRO_PORT).",
                problem,
            )
            assertFalse('\n' in problem)
        }
        val free = ServerSocketChannel.open().use { it.bind(InetSocketAddress("0.0.0.0", 0)).localAddress }
        assertNull(LogLines.portProblem((free as InetSocketAddress).port))
    }

    @Test
    fun `the address says whether passkeys work there`() {
        val unset = LogLines.address(null, 8080)
        assertTrue(unset.warn)
        assertContains(unset.text, "CHIRO_PUBLIC_URL is not set")
        assertContains(unset.text, "http://localhost:8080")

        val named = LogLines.address("https://archive.example.net/", 8080)
        assertFalse(named.warn)
        assertEquals("Address: https://archive.example.net (CHIRO_PUBLIC_URL)", named.text)

        val plain = LogLines.address("http://10.1.2.3:8080", 8080)
        assertTrue(plain.warn)
        assertContains(plain.text, "is http://10.1.2.3:8080, which is not https")

        val number = LogLines.address("https://10.1.2.3", 8080)
        assertTrue(number.warn)
        assertContains(number.text, "an IP address, not a name")

        assertFalse(LogLines.address("http://localhost:8080", 8080).warn)
    }

    @Test
    fun `pushes name the ntfy server, never the topic`() {
        val on = assertNotNull(LogLines.pushes(true, "https://push.example.org/secret-topic-name"))
        assertEquals("Pushes: on (ntfy topic at push.example.org)", on.text)
        assertFalse("secret-topic-name" in on.text)

        val off = assertNotNull(LogLines.pushes(false, null))
        assertContains(off.text, "Pushes: off (no CHIRO_NTFY_URL, no ntfy companion)")

        // A token it cannot read: the notifier has said so itself.
        assertNull(LogLines.pushes(false, "https://push.example.org/topic"))
    }

    @Test
    fun `the setup link is a block whose first line starts with Setup and whose link stands alone`() {
        val named = LogLines.setupLink("/setup#code=ABCD-EFGH", "https://archive.example.net/", 8080)
        val lines = named.lines()
        assertTrue(lines.first().startsWith("Setup: this chiro has no owner yet."))
        assertTrue("    https://archive.example.net/setup#code=ABCD-EFGH" in lines, named)

        val local = LogLines.setupLink("/setup#code=ABCD-EFGH", null, 8090)
        assertTrue(local.lines().first().startsWith("Setup: this chiro has no owner yet."))
        assertTrue("    http://localhost:8090/setup#code=ABCD-EFGH" in local.lines(), local)
        assertContains(local, "CHIRO_PUBLIC_URL")

        // An address where passkeys do not work gets localhost's link too.
        assertContains(LogLines.setupLink("/setup#code=X", "http://10.1.2.3:8090", 8090), "http://localhost:8090/")
    }

    @Test
    fun `without a passkey the log says how to enroll one`() {
        val none = LogLines.signIn(0, "/vault")
        assertTrue(none.warn)
        assertContains(none.text, "chiro passkeys enroll /vault --name <this device>")
        assertEquals(LogLines.Line("Sign-in: 1 passkey."), LogLines.signIn(1, "/vault"))
        assertEquals(LogLines.Line("Sign-in: 3 passkeys."), LogLines.signIn(3, "/vault"))
    }

    @Test
    fun `the journal line counts the changes by kind`() {
        val events =
            listOf("document.trashed", "document.metadata", "folder.created", "document.metadata")
                .map { JournalEvent(type = it, by = "user") }
        assertEquals("Journal: 4 change(s): 1 trashed, 2 metadata, 1 folder created", LogLines.journal(events))
    }
}
