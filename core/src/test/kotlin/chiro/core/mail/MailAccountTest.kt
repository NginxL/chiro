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
