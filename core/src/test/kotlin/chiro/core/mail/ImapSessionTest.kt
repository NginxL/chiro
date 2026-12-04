package chiro.core.mail

import com.icegreen.greenmail.util.DummySSLServerSocketFactory
import com.icegreen.greenmail.util.ServerSetupTest
import jakarta.mail.AuthenticationFailedException
import jakarta.mail.Flags
import jakarta.mail.MessagingException
import org.junit.jupiter.api.Assertions.assertTimeoutPreemptively
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import java.security.cert.CertificateException
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import javax.net.ssl.SSLHandshakeException
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** How chiro connects to a mail server: encrypted or not at all, and silent about the password. */
class ImapSessionTest {
    private val account = MailAccount(id = "post", host = "localhost", user = "erika")

    @Test
    fun `TLS is on, the certificate and the server's name are checked, and nothing is logged`() {
        val tls = ImapSession.properties(account)
        assertEquals("true", tls["mail.imap.ssl.enable"])
        assertEquals("true", tls["mail.imap.ssl.checkserveridentity"])
        assertEquals("TLSv1.2 TLSv1.3", tls["mail.imap.ssl.protocols"])
        assertEquals("false", tls["mail.debug"])
        assertEquals("false", tls["mail.debug.auth"])
        assertEquals("true", tls["mail.imap.peek"])
        assertNull(tls["mail.imap.ssl.trust"], "no host is trusted without its certificate")
        assertNull(tls["mail.imap.ssl.socketFactory"], "the JVM's trust store decides")
        assertEquals(993, account.portInUse)

        val startTls = ImapSession.properties(account.copy(security = MailAccount.SECURITY_STARTTLS))
        assertEquals("true", startTls["mail.imap.starttls.enable"])
        assertEquals("true", startTls["mail.imap.starttls.required"], "no login without the upgrade")
        assertEquals("true", startTls["mail.imap.ssl.checkserveridentity"])
        assertNull(startTls["mail.imap.ssl.enable"])
        assertEquals(143, account.copy(security = MailAccount.SECURITY_STARTTLS).portInUse)
    }

    @Test
    fun `an account without TLS is no account chiro connects to`() {
        assertFailsWith<IllegalArgumentException> { ImapSession.properties(account.copy(security = "none")) }
        assertFailsWith<IllegalArgumentException> { ImapSession.properties(account.copy(security = "")) }
    }

    @Test
    fun `a certificate for another name means no login, though the certificate itself is trusted`() {
        val server = MailTestServer.start()
        try {
            server.setUser("erika@beispiel.example", "erika", PASSWORD)
            val byName = account.copy(port = server.imaps.port)
            ImapSession.connect(byName, PASSWORD, MailTestServer.trust).use { assertTrue("INBOX" in it.folders()) }
            // The same server by its address: the certificate names `localhost` only.
            val failure =
                assertFailsWith<MailFailure> {
                    ImapSession.connect(byName.copy(host = "127.0.0.1"), PASSWORD, MailTestServer.trust).close()
                }
            assertTrue("certificate" in failure.message!!, failure.message)
            assertFalse(failure.login)
        } finally {
            server.stop()
        }
    }

    @Test
    fun `STARTTLS upgrades the connection before the login, with the same checks`() {
        val server = MailTestServer.start(ServerSetupTest.IMAP)
        try {
            server.setUser("erika@beispiel.example", "erika", PASSWORD)
            val upgrading = account.copy(port = server.imap.port, security = MailAccount.SECURITY_STARTTLS)
            ImapSession.connect(upgrading, PASSWORD, MailTestServer.trust).use { assertTrue("INBOX" in it.folders()) }
            // Without trust in the certificate, or by a name it does not carry: no login.
            assertTrue(
                "certificate" in
                    assertFailsWith<MailFailure> { ImapSession.connect(upgrading, PASSWORD).close() }.message!!,
            )
            assertTrue(
                "certificate" in
                    assertFailsWith<MailFailure> {
                        ImapSession.connect(upgrading.copy(host = "127.0.0.1"), PASSWORD, MailTestServer.trust).close()
                    }.message!!,
            )
        } finally {
            server.stop()
        }
    }

    @Test
    fun `a server that offers no STARTTLS gets no login and no password`() {
        // A server without encryption, as someone between chiro and the real one would make it look.
        val heard = CopyOnWriteArrayList<String>()
        ServerSocket(0, 5, InetAddress.getLoopbackAddress()).use { listening ->
            val serving =
                thread(isDaemon = true) {
                    runCatching {
                        while (true) {
                            listening.accept().use { socket ->
                                socket.soTimeout = 5000
                                val out = socket.getOutputStream()

                                fun say(line: String) {
                                    out.write("$line\r\n".toByteArray())
                                    out.flush()
                                }
                                say("* OK IMAP4rev1 ready")
                                val lines = socket.getInputStream().bufferedReader()
                                while (true) {
                                    val line = lines.readLine() ?: break
                                    heard += line
                                    val tag = line.substringBefore(' ')
                                    when (line.substringAfter(' ').substringBefore(' ').uppercase()) {
                                        "CAPABILITY" -> {
                                            say("* CAPABILITY IMAP4rev1 AUTH=PLAIN")
                                            say("$tag OK done")
                                        }
                                        "LOGOUT" -> {
                                            say("* BYE")
                                            say("$tag OK done")
                                        }
                                        else -> say("$tag OK done")
                                    }
                                }
                            }
                        }
                    }
                }
            val plain = account.copy(port = listening.localPort, security = MailAccount.SECURITY_STARTTLS)
            val failure = assertFailsWith<MailFailure> { ImapSession.connect(plain, PASSWORD).close() }
            assertFalse(failure.login, "the login was never tried: ${failure.message}")
            assertEquals(
                "The server localhost:${listening.localPort} offers no STARTTLS, so chiro did not log in.",
                failure.message,
            )
            // And over TLS from the first byte, a server that speaks none is no server.
            val noTls =
                assertFailsWith<MailFailure> {
                    ImapSession
                        .connect(
                            plain.copy(security = MailAccount.SECURITY_TLS),
                            PASSWORD,
                        ).close()
                }
            assertFalse(noTls.login, noTls.message)
            listening.close()
            serving.join(2000)
        }
        assertTrue(heard.any { "CAPABILITY" in it }, "the server was asked what it can do: $heard")
        assertFalse(heard.any { "LOGIN" in it.uppercase() || "AUTHENTICATE" in it.uppercase() }, heard.toString())
        assertFalse(heard.any { PASSWORD in it || "erika" in it }, heard.toString())
    }

    /**
     * A limit on one read is none on an answer: a byte every now and then meets it each time. The
     * one thread that reads every account would wait on such a server for as long as it liked.
     */
    @Test
    fun `a server that sends a byte now and then is cut off when the login's time is over`() {
        val times = ImapTimes(login = Duration.ofSeconds(1))
        val late = "The mail server took more than 1 second to connect and log in."
        // Before any encryption: a greeting that does not end.
        Scripted(ServerSocket(0, 5, InetAddress.getLoopbackAddress())) { dribble(it.getOutputStream(), "* OK ") }.use {
            val waiting = account.copy(port = it.port, security = MailAccount.SECURITY_STARTTLS)
            val failure =
                assertTimeoutPreemptively<MailFailure>(PATIENCE) {
                    assertFailsWith<MailFailure> {
                        ImapSession.connect(waiting, PASSWORD, MailTestServer.trust, times).close()
                    }
                }
            assertEquals(late, failure.message)
            assertFalse(failure.login)
        }
        // In the encryption's own greeting: a record of the handshake that is announced and never whole.
        val record = byteArrayOf(0x16, 3, 3, 0x40, 0).toString(Charsets.ISO_8859_1)
        Scripted(ServerSocket(0, 5, InetAddress.getLoopbackAddress())) { dribble(it.getOutputStream(), record) }.use {
            val failure =
                assertTimeoutPreemptively<MailFailure>(PATIENCE) {
                    assertFailsWith<MailFailure> {
                        ImapSession.connect(account.copy(port = it.port), PASSWORD, MailTestServer.trust, times).close()
                    }
                }
            assertEquals(late, failure.message)
        }
    }

    @Test
    fun `a server that never ends an answer is cut off when the step's time is over`() {
        // Trusted, encrypted and logged in to: and then the answer to the next thing asked trickles in.
        MailTestServer.trust
        val listening =
            DummySSLServerSocketFactory.getDefault().createServerSocket(
                0,
                5,
                InetAddress.getLoopbackAddress(),
            )
        Scripted(listening) { socket ->
            val out = socket.getOutputStream()

            fun say(line: String) {
                out.write("$line\r\n".toByteArray())
                out.flush()
            }
            say("* OK IMAP4rev1 ready")
            val lines = socket.getInputStream().bufferedReader()
            while (true) {
                val line = lines.readLine() ?: break
                val tag = line.substringBefore(' ')
                when (line.substringAfter(' ').substringBefore(' ').uppercase()) {
                    "CAPABILITY" -> {
                        say("* CAPABILITY IMAP4rev1")
                        say("$tag OK done")
                    }
                    "LOGIN" -> say("$tag OK done")
                    else -> dribble(out, "* ")
                }
            }
        }.use {
            val times = ImapTimes(step = Duration.ofSeconds(1))
            val slow = account.copy(port = it.port)
            assertTimeoutPreemptively(PATIENCE) {
                ImapSession.connect(slow, PASSWORD, MailTestServer.trust, times).use { session ->
                    val failure = assertFailsWith<MailFailure> { session.folders() }
                    assertEquals("The mail server took more than 1 second to answer.", failure.message)
                    assertFalse(session.alive, "the connection is closed, not left to the server")
                }
            }
        }
    }

    @Test
    fun `a mail's header, a mail and a whole test each have an end of their own`() {
        val server = MailTestServer.start()
        val file = Files.createTempFile("chiro-mail", ".eml")
        try {
            server.setUser("erika@beispiel.example", "erika", PASSWORD).deliver(MailSamples.mail())
            val here = account.copy(port = server.imaps.port)

            fun <T> inbox(
                times: ImapTimes,
                block: (ImapSession.OpenFolder, Long) -> T,
            ): T =
                ImapSession.connect(here, PASSWORD, MailTestServer.trust, times).use { session ->
                    session.open("INBOX", write = false) { folder ->
                        block(
                            folder,
                            folder
                                .after(0, 10)
                                .first
                                .single()
                                .uid,
                        )
                    }
                }
            assertTrue(inbox(ImapTimes()) { folder, uid -> folder.download(uid, file, 1L shl 20) })
            assertEquals(
                "The mail server took more than 0 seconds to send one mail.",
                assertFailsWith<MailFailure> {
                    inbox(ImapTimes(download = Duration.ZERO)) { folder, uid -> folder.download(uid, file, 1L shl 20) }
                }.message,
            )
            assertEquals(
                "The mail server took more than 0 seconds to send a mail's header.",
                assertFailsWith<MailFailure> {
                    inbox(ImapTimes(head = Duration.ZERO)) { folder, uid -> folder.head(uid, 1000) }
                }.message,
            )
            assertEquals(
                "The mail server took more than 0 seconds to connect and log in.",
                assertFailsWith<MailFailure> {
                    ImapSession.connect(here, PASSWORD, MailTestServer.trust, ImapTimes(login = Duration.ZERO)).close()
                }.message,
            )
            // A test of an account: all of it together, whatever each step would be given.
            ImapSession.connect(here, PASSWORD, MailTestServer.trust).use { session ->
                assertTrue("INBOX" in session.folders())
                session.endWithin(Duration.ZERO, "the test of the connection")
                assertEquals(
                    "The mail server took more than 0 seconds for the test of the connection.",
                    assertFailsWith<MailFailure> { session.folders() }.message,
                )
                assertFalse(session.alive)
            }
        } finally {
            Files.deleteIfExists(file)
            server.stop()
        }
    }

    /** A stranger's mail is not fetched to read who it is from: not even its first megabyte. */
    @Test
    fun `only the header of a mail is asked for to decide on it, and the mail stays unread`() {
        val server = MailTestServer.start()
        try {
            val erika = server.setUser("erika@beispiel.example", "erika", PASSWORD)
            erika.deliver(MailSamples.mail(subject = "Ihre Abrechnung", body = "Zaehlerstand 4711\n".repeat(5_000)))
            ImapSession.connect(account.copy(port = server.imaps.port), PASSWORD, MailTestServer.trust).use { session ->
                session.open("INBOX", write = true) { folder ->
                    val uid =
                        folder
                            .after(0, 10)
                            .first
                            .single()
                            .uid
                    val head = folder.head(uid, 1 shl 20)!!.toString(Charsets.ISO_8859_1)
                    assertContains(head, "Subject: Ihre Abrechnung")
                    assertContains(head, "From: rechnung@stadtwerke-musterstadt.example")
                    assertContains(head, "Content-Type: multipart/mixed", message = "the header, to its end")
                    assertFalse("Zaehlerstand" in head, "and nothing of the mail's text")
                    assertEquals("rechnung@stadtwerke-musterstadt.example", MailIntake.sender(head.toByteArray()))
                    // No more of a header than was asked for, however long it is.
                    assertEquals(40, folder.head(uid, 40)!!.size)
                    assertNull(folder.head(uid + 100, 1 shl 20), "a mail that is gone")
                }
            }
            val mail =
                server.managers.imapHostManager
                    .getFolder(erika, "INBOX")
                    .messages
                    .single()
            assertFalse(mail.isSet(Flags.Flag.SEEN))
        } finally {
            server.stop()
        }
    }

    @Test
    fun `what a server says is shown on one line, cut, and never with the password`() {
        assertEquals(
            "Login failed for erika with (password)",
            ImapSession.masked("Login failed for erika\r\n  with $PASSWORD", PASSWORD),
        )
        // As a login sends it: quoted, and in base64 alone or with the login name.
        val user = "erika@postfach.example"
        val plain =
            java.util.Base64
                .getEncoder()
                .encodeToString("\u0000$user\u0000$PASSWORD".toByteArray())
        val alone =
            java.util.Base64
                .getEncoder()
                .encodeToString(PASSWORD.toByteArray())
        for (echo in listOf("BAD AUTHENTICATE PLAIN $plain", "NO $alone is wrong", "BAD LOGIN $user \"$PASSWORD\"")) {
            val said = ImapSession.masked(echo, PASSWORD, user)!!
            assertTrue("(password)" in said, said)
            assertFalse(PASSWORD in said || plain.trimEnd('=') in said || alone.trimEnd('=') in said, said)
        }
        assertEquals("NO \"(password)\"", ImapSession.masked("NO \"a\\\\b\\\"c\"", "a\\b\"c", user))
        assertNull(ImapSession.masked(" \r\n", PASSWORD))
        assertNull(ImapSession.masked(null, PASSWORD))
        assertEquals(301, ImapSession.masked("x".repeat(5000), PASSWORD)!!.length)
        // Invisible characters a server sends are no way to hide or reorder what the page shows.
        assertEquals("AUTHENTICATIONFAILED evil", ImapSession.masked("AUTHENTICATIONFAILED‮\u0007 evil", null))

        val refused =
            ImapSession.failure(
                AuthenticationFailedException("[AUTHENTICATIONFAILED] $PASSWORD is wrong"),
                PASSWORD,
                account,
            )
        assertTrue(refused.login)
        assertEquals("The mail server refused the login: [AUTHENTICATIONFAILED] (password) is wrong", refused.message)

        val untrusted =
            ImapSession.failure(
                MessagingException(
                    "handshake",
                    SSLHandshakeException("no").apply {
                        initCause(CertificateException("No name matching"))
                    },
                ),
                PASSWORD,
                account,
            )
        assertEquals(
            "The certificate of localhost:993 could not be verified, so chiro did not log in: No name matching",
            untrusted.message,
        )
    }

    /** A server on a port of its own that hands each connection to [serve], on a thread, until it is closed. */
    private class Scripted(
        private val listening: ServerSocket,
        serve: (Socket) -> Unit,
    ) : AutoCloseable {
        val port: Int get() = listening.localPort
        private val open = CopyOnWriteArrayList<Socket>()

        init {
            thread(isDaemon = true) {
                runCatching {
                    while (true) {
                        val socket = listening.accept()
                        open += socket
                        thread(isDaemon = true) { runCatching { socket.use(serve) } }
                    }
                }
            }
        }

        override fun close() {
            listening.close()
            open.forEach { runCatching { it.close() } }
        }
    }

    private companion object {
        const val PASSWORD = "nur-fuer-den-test-4Hk8vTz1"

        /** How long a test waits for chiro to cut a slow server off; far more than the limits it sets. */
        val PATIENCE: Duration = Duration.ofSeconds(30)

        /** [start], and then a byte ten times a second for as long as anyone listens: never the end of a line. */
        fun dribble(
            out: OutputStream,
            start: String,
        ) {
            out.write(start.toByteArray(Charsets.ISO_8859_1))
            while (true) {
                out.write('x'.code)
                out.flush()
                Thread.sleep(100)
            }
        }
    }
}
