package chiro.core.mail

import kotlin.io.path.createTempDirectory
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** A mail account as a setting: what can be saved, and what its names are. */
class MailAccountTest {
    private val account =
        MailAccount(id = "post", name = "Post", host = "imap.beispiel.example", user = "erika@beispiel.example")

    @Test
    fun `a usual account can be saved`() {
        assertEquals(emptyList(), account.problems())
        assertEquals(emptyList(), account.copy(host = "192.0.2.10", port = 1993).problems())
        assertEquals(emptyList(), account.copy(host = "[2001:db8::10]", security = "starttls").problems())
        assertEquals("mail:post", account.source)
        assertEquals("CHIRO_MAIL_POST_PASSWORD", account.passwordVariable)
        assertEquals("CHIRO_MAIL_ZWEIT_POST_PASSWORD", account.copy(id = "zweit-post").passwordVariable)
    }

    @Test
    fun `an id is a short lowercase name`() {
        for (id in listOf(
            "",
            "Post",
            "1post",
            "post_fach",
            "post--fach",
            "-post",
            "post-",
            "post fach",
            "p".repeat(33),
            "pöst",
        )) {
            assertTrue(account.copy(id = id).problems().any { "An id is" in it }, id)
        }
        for (id in listOf("p", "post", "post-2", "a1-b2-c3", "p".repeat(32))) {
            assertEquals(emptyList(), account.copy(id = id).problems(), id)
        }
    }

    @Test
    fun `a server is a name or an address, and the connection is encrypted`() {
        for (host in listOf(
            "",
            "imaps://imap.beispiel.example",
            "imap.beispiel.example:993",
            "imap beispiel",
            "imap.beispiel.example/INBOX",
            "a\nb",
        )) {
            assertTrue(account.copy(host = host).problems().any { "The server is" in it }, host)
        }
        for (security in listOf("none", "plain", "", "TLS")) {
            assertTrue(account.copy(security = security).problems().any { "unencrypted" in it }, security)
        }
        assertTrue(account.copy(port = 0).problems().any { "A port" in it })
        assertTrue(account.copy(port = 70000).problems().any { "A port" in it })
        assertTrue(account.copy(user = " ").problems().any { "login name" in it })
        assertTrue(account.copy(dailyLimit = 0).problems().any { "daily limit" in it })
    }

    @Test
    fun `folders have one rule each, and finished mail never moves into a folder chiro reads`() {
        assertTrue(account.copy(folders = emptyList()).problems().any { "at least one folder" in it })
        assertTrue(
            account.copy(folders = listOf(MailFolder("INBOX"), MailFolder("inbox "))).problems().any {
                "listed twice" in
                    it
            },
        )
        assertTrue(
            account.copy(folders = listOf(MailFolder("INBOX", take = "everything"))).problems().any {
                "takes from a mail" in
                    it
            },
        )
        assertTrue(
            account.copy(folders = listOf(MailFolder("INBOX", after = "delete"))).problems().any {
                "After a mail is done" in
                    it
            },
        )
        assertTrue(
            account.copy(folders = listOf(MailFolder("INBOX", after = MailFolder.AFTER_MOVE))).problems().any {
                "needs the folder it goes to" in
                    it
            },
        )
        assertTrue(
            account
                .copy(folders = listOf(MailFolder("INBOX", after = MailFolder.AFTER_MOVE, moveTo = "Inbox")))
                .problems()
                .any { "cannot move into the folder it is read from" in it },
        )
        assertTrue(
            account
                .copy(
                    folders =
                        listOf(
                            MailFolder("INBOX", after = MailFolder.AFTER_MOVE, moveTo = "Rechnungen"),
                            MailFolder("Rechnungen"),
                        ),
                ).problems()
                .any { "would take the mail again" in it },
        )
        assertEquals(
            emptyList(),
            account
                .copy(
                    folders =
                        listOf(
                            MailFolder("INBOX", after = MailFolder.AFTER_MOVE, moveTo = "chiro-erledigt"),
                            MailFolder("Rechnungen"),
                        ),
                ).problems(),
        )
    }

    @Test
    fun `a list of senders holds addresses and domains, and needs the provider's name`() {
        val listed =
            account.copy(
                senders = listOf("rechnung@stadtwerke-musterstadt.example", "@musterbank.example"),
                authserv = "mx.postfach.example",
            )
        assertEquals(emptyList(), listed.problems())
        assertEquals(emptyList(), account.copy(authserv = "postfach.example").problems(), "a name without a list")
        assertTrue(listed.copy(authserv = null).problems().any { "needs the name" in it })
        assertTrue(listed.copy(authserv = " ").problems().any { "needs the name" in it })
        for (name in listOf("mx", "mx postfach.example", "https://mx.postfach.example", "mx.postfach.example/")) {
            assertTrue(listed.copy(authserv = name).problems().any { "is a host name" in it }, name)
        }
        for (sender in listOf(
            "",
            "stadtwerke-musterstadt.example",
            "Rechnung@stadtwerke-musterstadt.example",
            "rechnung@stadtwerke",
            "re chnung@stadtwerke-musterstadt.example",
            "rechnung@@stadtwerke-musterstadt.example",
            "*@stadtwerke-musterstadt.example",
            "@",
            "rechnung@stadtwerke-musterstadt.example ",
        )) {
            assertTrue(listed.copy(senders = listOf(sender)).problems().any { "A sender is" in it }, sender)
        }
        val many = (1..201).map { "a$it@beispiel.example" }
        assertTrue(listed.copy(senders = many).problems().any { "at most 200" in it })
    }

    @Test
    fun `a sender is on the list by the address or by its domain, never by a part of either`() {
        val listed =
            account.copy(
                senders = listOf("rechnung@stadtwerke-musterstadt.example", "@musterbank.example"),
                authserv = "mx.postfach.example",
            )
        assertTrue(account.allows("irgendwer@beispiel.example") && account.allows(null), "no list lets everyone in")
        assertTrue(listed.allows("rechnung@stadtwerke-musterstadt.example"))
        assertTrue(listed.allows("Rechnung@Stadtwerke-Musterstadt.example"))
        assertTrue(listed.allows("service@musterbank.example"))
        for (other in listOf(
            null,
            "",
            "service@stadtwerke-musterstadt.example",
            "rechnung@post.stadtwerke-musterstadt.example",
            "service@post.musterbank.example",
            "service@keinemusterbank.example",
            "service@musterbank.example.evil.example",
            "service@musterbank.example@evil.example",
            "musterbank.example",
            "@musterbank.example",
        )) {
            assertFalse(listed.allows(other), other.toString())
        }
    }

    @Test
    fun `the accounts are one part of the settings file, and no password is in it`() {
        val file = createTempDirectory("chiro-mail-settings").resolve("settings.json")
        try {
            file.writeText("""{"backup":{"targets":[]},"other":true}""")
            val store = MailSettingsStore(file)
            assertEquals(MailSettings(), store.get())
            store.save(MailSettings(listOf(account), everyMinutes = 15))
            assertEquals(MailSettings(listOf(account), everyMinutes = 15), store.get())
            val text = file.readText()
            assertTrue("\"other\"" in text && "\"backup\"" in text, "the other parts stay: $text")
            assertFalse("password" in text.lowercase(), text)
            assertTrue(MailSettings(listOf(account, account)).problems().any { "same id" in it })
            assertTrue(MailSettings(everyMinutes = 0).problems().any { "every 1 to" in it })
        } finally {
            file.parent.toFile().deleteRecursively()
        }
    }
}
