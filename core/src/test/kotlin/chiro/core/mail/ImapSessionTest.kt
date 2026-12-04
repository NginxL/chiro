package chiro.core.mail

import com.icegreen.greenmail.util.ServerSetupTest
import jakarta.mail.AuthenticationFailedException
import jakarta.mail.MessagingException
import java.net.InetAddress
import java.net.ServerSocket
import java.security.cert.CertificateException
import java.util.concurrent.CopyOnWriteArrayList
import javax.net.ssl.SSLHandshakeException
import kotlin.concurrent.thread
import kotlin.test.Test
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

    private companion object {
        const val PASSWORD = "nur-fuer-den-test-4Hk8vTz1"
    }
}
