package chiro.server

import chiro.core.config.Environment
import chiro.core.knownsecrets.Age
import chiro.core.knownsecrets.KnownSecretsSource
import chiro.core.mail.ImapSession
import chiro.core.mail.MailSamples
import chiro.core.mail.MailSamples.Attached
import chiro.core.mail.MailTestServer
import chiro.core.service.VaultService
import com.icegreen.greenmail.user.GreenMailUser
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.delay
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.createTempDirectory
import kotlin.io.path.exists
import kotlin.io.path.isRegularFile
import kotlin.io.path.readBytes
import kotlin.io.path.readText
import kotlin.io.path.writeBytes
import kotlin.io.path.writeText
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The Mail page's API against an IMAP server in the test's own process, over TLS, with invented
 * mails: accounts are settings, a password is only ever named, and what a mail brings waits in the
 * inbox like an upload.
 */
class MailApiTest {
    private val root = createTempDirectory("chiro-mail-page")
    private val vault = root.resolve("vault")
    private val data = root.resolve("data").createDirectories()
    private val key = Age.generateIdentity()
    private val server = MailTestServer.start()
    private val erika: GreenMailUser = server.setUser("erika@beispiel.example", "erika", PASSWORD)

    @AfterTest
    fun cleanUp() {
        server.stop()
        root.toFile().deleteRecursively()
    }

    private fun ApplicationTestBuilder.chiro(env: Map<String, String> = emptyMap()) {
        Path.of(System.getProperty("chiro.sampleVault") ?: "../sample-vault").toFile().copyRecursively(vault.toFile())
        application {
            chiroModule(
                VaultService(vault).also { it.sync() },
                data = data,
                ocrTools = null,
                piiDetector = null,
                secrets = KnownSecretsSource.NONE,
                importsRoot = root.resolve("imports"),
                onSetupLink = {},
                importFolder = null,
                mirrorsRoot = null,
                environment = Environment.of(mapOf("CHIRO_SECRETS_KEY" to key) + env),
                // The test server's own certificate, and chiro's checks of it switched on.
                mailConnect = { account, secret -> ImapSession.connect(account, secret, MailTestServer.trust) },
            )
        }
    }

    private fun account(
        id: String = ACCOUNT,
        name: String = "Post",
        more: String = "",
    ) = """{"id":"$id","name":"$name","host":"localhost","port":${server.imaps.port},"user":"erika",""" +
        """"folders":[{"folder":"INBOX","existing":true}]$more}"""

    private suspend fun OwnerBrowser.accounts(): Map<String, JsonObject> =
        json("/api/mail").obj["accounts"]!!.jsonArray.associate { it.str("id")!! to it.obj }

    /** The account once chiro has looked at it and is done. */
    private suspend fun OwnerBrowser.looked(
        id: String = ACCOUNT,
        until: (JsonObject) -> Boolean = { true },
    ): JsonObject {
        repeat(300) {
            val account = accounts().getValue(id)
            if (account.str("lastLook") != null && !account["running"]!!.jsonPrimitive.boolean && until(account)) {
                return account
            }
            delay(100)
        }
        error("chiro did not finish its look at $id: ${accounts()[id]}")
    }

    private suspend fun OwnerBrowser.fromMail(): List<JsonObject> =
        json("/api/inbox")
            .obj["documents"]!!
            .jsonArray
            .map { it.obj }
            .filter { it.str("source") == "mail:$ACCOUNT" }

    private fun invoice(number: Int) =
        MailSamples.mail(
            subject = "Ihre Abrechnung $number",
            files =
                listOf(
                    Attached("Abrechnung-$number.pdf", MailSamples.pdf("Abrechnung Nr. $number"), "application/pdf"),
                ),
        )

    /** Everything chiro wrote that a password must never be in. */
    private fun written(): String =
        listOf(vault, data).joinToString("\n") { folder ->
            Files.walk(folder).use { s -> s.filter { it.isRegularFile() }.toList() }.joinToString("\n") {
                runCatching { it.readText() }.getOrDefault("")
            }
        }

    private fun audit(tool: String): List<String> =
        Files
            .walk(vault)
            .use { s ->
                s
                    .filter { it.isRegularFile() && it.toString().endsWith(".jsonl") && "audit" in it.toString() }
                    .toList()
            }.flatMap { it.readText().lines() }
            .filter { "\"tool\":\"$tool\"" in it }

    @Test
    fun `an account is added, gets its password and brings a mail's attachment into the inbox`() =
        testApplication {
            chiro()
            startApplication()
            assertEquals(HttpStatusCode.Unauthorized, client.get("/api/mail").status)
            val owner = signedIn(vault, data)

            val page = owner.json("/api/mail").obj
            assertEquals(0, page["accounts"]!!.jsonArray.size)
            assertEquals("true", page["editable"]!!.jsonPrimitive.content)
            assertEquals(5, page["everyMinutes"]!!.jsonPrimitive.int)
            assertEquals("ready", page["store"]!!.str("state"))

            val added = owner.postJson("/api/mail/accounts", account(name = "  Post   von Erika "))
            assertEquals(
                "Added Post von Erika. Set its password next: chiro reads no mail from it until then.",
                added.str("message"),
            )
            val fresh = owner.accounts().getValue(ACCOUNT)
            assertEquals("Post von Erika", fresh.str("name"))
            assertEquals("tls", fresh.str("security"))
            assertEquals(server.imaps.port, fresh["portInUse"]!!.jsonPrimitive.int)
            assertEquals("CHIRO_MAIL_POSTFACH_PASSWORD", fresh["password"]!!.str("name"))
            assertNull(fresh["password"]!!.str("source"))

            // The Server page lists the keys that are set: this one is not yet.
            suspend fun keys() =
                owner
                    .json("/api/keys")
                    .obj["secrets"]!!
                    .jsonArray
                    .map { it.str("name") }
            assertFalse("CHIRO_MAIL_POSTFACH_PASSWORD" in keys())

            // Without a password: a test says so, and so does a look.
            val none = owner.postJson("/api/mail/accounts/postfach/test")
            assertEquals("false", none.str("ok"))
            assertContains(none.str("message")!!, "has no password yet")
            owner.postJson("/api/mail/accounts/postfach/check")
            assertEquals("Post von Erika has no password yet.", owner.looked().str("failure"))

            // A wrong one: the test says the login was refused, and never what was tried.
            owner.postJson("/api/keys/CHIRO_MAIL_POSTFACH_PASSWORD", """{"value":"$WRONG"}""")
            val refused = owner.postJson("/api/mail/accounts/postfach/test")
            assertEquals("false", refused.str("ok"))
            assertFalse(WRONG in refused.toString(), refused.toString())

            owner.postJson("/api/keys/CHIRO_MAIL_POSTFACH_PASSWORD", """{"value":"$PASSWORD"}""")
            assertEquals("app", owner.accounts().getValue(ACCOUNT)["password"]!!.str("source"))
            assertContains(keys(), "CHIRO_MAIL_POSTFACH_PASSWORD")
            val test = owner.postJson("/api/mail/accounts/postfach/test")
            assertEquals("true", test.str("ok"), test.toString())
            assertContains(test.obj["folders"]!!.jsonArray.map { it.jsonPrimitive.content }, "INBOX")
            assertNull(test.str("authserv"))

            erika.deliver(invoice(4711))
            assertEquals(
                "chiro looks at Post von Erika now.",
                owner.postJson("/api/mail/accounts/postfach/check").str("message"),
            )
            val after = owner.looked { it["taken"]!!.jsonPrimitive.int == 1 }
            assertNull(after.str("failure"))
            assertEquals(MailLimit.DAILY, after["allowed"]!!.jsonPrimitive.int)
            assertEquals(0, after["waiting"]!!.jsonPrimitive.int)
            val document = owner.fromMail().single()
            assertEquals("mail:postfach", document.str("source"))
            assertEquals("mail account Post von Erika", document.str("addedBy"))
            assertTrue(document["doc"]!!.str("fileName")!!.endsWith(".pdf"), document.toString())

            // Neither password is in anything chiro wrote or answered.
            val all = written() + owner.get("/api/mail").bodyAsText() + owner.get("/api/keys").bodyAsText()
            assertFalse(PASSWORD in all)
            assertFalse(WRONG in all)
            assertTrue(audit("mail").any { "\"decision\":\"account_added\"" in it && "\"target\":\"postfach\"" in it })
            assertTrue(audit("mail").any { "\"by\":\"mail:postfach\"" in it && "\"decision\":\"added\"" in it })
        }

    @Test
    fun `what cannot be saved says why, and changes nothing`() =
        testApplication {
            chiro()
            startApplication()
            val owner = signedIn(vault, data)
            owner.postJson("/api/mail/accounts", account())

            for ((body, why) in listOf(
                account(id = "Bad Id") to "An id is",
                account(id = "ohne").replace("\"host\":\"localhost\"", "\"host\":\" \"") to "server",
                account(id = "offen", more = ""","security":"none"""") to "tls or starttls",
                account(id = "weg").replace("\"existing\":true", "\"after\":\"move\"") to "needs the folder it goes to",
                account(id = "liste", more = ""","senders":["rechnung@stadtwerke-musterstadt.example"]""") to
                    "needs the name your mail provider writes",
                account(
                    id = "stern",
                    more = ""","senders":["*@musterbank.example"],"authserv":"mx.postfach.example"""",
                ) to
                    "A sender is an address",
                account(id = "viel", more = ""","dailyLimit":0""") to "daily limit",
            )) {
                val answer = owner.post("/api/mail/accounts", body)
                assertEquals(HttpStatusCode.BadRequest, answer.status, body)
                assertContains(answer.bodyAsText(), why)
            }
            assertEquals(HttpStatusCode.Conflict, owner.post("/api/mail/accounts", account()).status)
            assertEquals(HttpStatusCode.NotFound, owner.post("/api/mail/accounts/fremd/check", "{}").status)
            assertEquals(HttpStatusCode.NotFound, owner.post("/api/mail/accounts/fremd", account(id = "fremd")).status)
            assertEquals(setOf(ACCOUNT), owner.accounts().keys)

            assertEquals(HttpStatusCode.BadRequest, owner.post("/api/mail/rhythm", """{"everyMinutes":0}""").status)
            assertEquals(
                "chiro looks for mail every 15 minutes.",
                owner.postJson("/api/mail/rhythm", """{"everyMinutes":15}""").str("message"),
            )
            assertEquals(
                15,
                owner
                    .json("/api/mail")
                    .obj["everyMinutes"]!!
                    .jsonPrimitive.int,
            )

            // A list of senders with the provider's name is saved as written, in lower case.
            val listed =
                account(
                    more =
                        ""","senders":[" Rechnung@Stadtwerke-Musterstadt.example ","@musterbank.example",""],""" +
                            """"authserv":"MX.Postfach.example."""",
                )
            owner.postJson("/api/mail/accounts/postfach", listed)
            val saved = owner.accounts().getValue(ACCOUNT)
            assertEquals(
                listOf("rechnung@stadtwerke-musterstadt.example", "@musterbank.example"),
                saved["senders"]!!.jsonArray.map { it.jsonPrimitive.content },
            )
            assertEquals("mx.postfach.example", saved.str("authserv"))
        }

    @Test
    fun `an account that moves loses its password, and a removed one leaves its documents`() =
        testApplication {
            chiro()
            startApplication()
            val owner = signedIn(vault, data)
            owner.postJson("/api/mail/accounts", account())
            owner.postJson("/api/keys/CHIRO_MAIL_POSTFACH_PASSWORD", """{"value":"$PASSWORD"}""")
            erika.deliver(invoice(1))
            owner.postJson("/api/mail/accounts/postfach/check")
            owner.looked { it["taken"]!!.jsonPrimitive.int == 1 }

            // Another name and another limit: the password stays.
            val renamed =
                owner.postJson(
                    "/api/mail/accounts/postfach",
                    account(name = "Rechnungen", more = ""","dailyLimit":20"""),
                )
            assertEquals("Saved Rechnungen.", renamed.str("message"))
            assertEquals("app", owner.accounts().getValue(ACCOUNT)["password"]!!.str("source"))
            assertEquals(
                1,
                owner
                    .accounts()
                    .getValue(ACCOUNT)["taken"]!!
                    .jsonPrimitive.int,
            )

            // Another server: the password was set for the old one, and what chiro had read there means nothing.
            val moved =
                owner.postJson(
                    "/api/mail/accounts/postfach",
                    account(
                        name = "Rechnungen",
                    ).replace("\"host\":\"localhost\"", "\"host\":\"imap.postfach.example\""),
                )
            assertContains(moved.str("message")!!, "Its password was set here for the old login and is cleared")
            val there = owner.accounts().getValue(ACCOUNT)
            assertNull(there["password"]!!.str("source"))
            assertNull(there.str("lastLook"))
            assertEquals(0, there["taken"]!!.jsonPrimitive.int)

            owner.postJson("/api/keys/CHIRO_MAIL_POSTFACH_PASSWORD", """{"value":"$PASSWORD"}""")
            val removed = owner.postJson("/api/mail/accounts/postfach/remove")
            assertEquals(
                "Removed Rechnungen. The documents it brought stay. Its password in the web app is cleared too.",
                removed.str("message"),
            )
            assertEquals(0, owner.accounts().size)
            assertEquals("a removed mail account", owner.fromMail().single().str("addedBy"))
            assertFalse("CHIRO_MAIL_POSTFACH_PASSWORD" in data.resolve("settings.json").readText())
            assertTrue(data.resolve("settings.json").exists())
            assertFalse(PASSWORD in written())
            val changes = audit("mail").filter { "\"by\":\"user\"" in it }
            assertEquals(
                listOf("account_added", "account_changed", "account_changed", "account_removed"),
                changes.map { Regex("\"decision\":\"([a-z_]+)\"").find(it)!!.groupValues[1] },
            )
        }

    /**
     * A password the web app holds under an account's id was set for one login at one server. A
     * new account under that id, or the account pointed at another server, must never sign in with
     * it: whoever holds a signed-in browser could have it sent to a server of their own.
     */
    @Test
    fun `a password in the web app never reaches an account it was not set for`() =
        testApplication {
            chiro()
            startApplication()
            val owner = signedIn(vault, data)
            // Left behind by an account that is gone, or set before any account had the id.
            owner.postJson("/api/keys/CHIRO_MAIL_POSTFACH_PASSWORD", """{"value":"$PASSWORD"}""")
            val added = owner.postJson("/api/mail/accounts", account())
            assertEquals(
                "Added Post. Set its password next: chiro reads no mail from it until then.",
                added.str("message"),
            )
            assertNull(owner.accounts().getValue(ACCOUNT)["password"]!!.str("source"))
            val test = owner.postJson("/api/mail/accounts/postfach/test")
            assertContains(test.str("message")!!, "has no password yet")

            // The store cannot be read: chiro cannot clear what it may hold, so the account stays where it is.
            owner.postJson("/api/keys/CHIRO_MAIL_POSTFACH_PASSWORD", """{"value":"$PASSWORD"}""")
            val store = data.resolve("secrets.age")
            val sealed = store.readBytes()
            store.writeText("not what chiro wrote")
            val elsewhere = account().replace("\"host\":\"localhost\"", "\"host\":\"imap.anders.example\"")
            val refused = owner.post("/api/mail/accounts/postfach", elsewhere)
            assertEquals(HttpStatusCode.Conflict, refused.status)
            assertContains(refused.bodyAsText(), "Post was not changed")
            assertFalse("imap.anders.example" in data.resolve("settings.json").readText())
            val second = owner.post("/api/mail/accounts", account(id = "zweites"))
            assertEquals(HttpStatusCode.Conflict, second.status)
            assertContains(second.bodyAsText(), "Post was not added")
            assertFalse("zweites" in data.resolve("settings.json").readText())
            // A change that moves nothing needs no clearing.
            assertEquals(
                "Saved Briefe.",
                owner.postJson("/api/mail/accounts/postfach", account(name = "Briefe")).str("message"),
            )

            // Readable again: the move clears the password first, then saves.
            store.writeBytes(sealed)
            val moved = owner.postJson("/api/mail/accounts/postfach", elsewhere)
            assertContains(moved.str("message")!!, "is cleared")
            assertTrue("imap.anders.example" in data.resolve("settings.json").readText())
            assertNull(owner.accounts().getValue(ACCOUNT)["password"]!!.str("source"))
            assertFalse(PASSWORD in written())
        }

    @Test
    fun `the bulk brake holds mail back until the owner lifts it`() =
        testApplication {
            chiro()
            startApplication()
            val owner = signedIn(vault, data)
            owner.postJson("/api/mail/accounts", account(more = ""","dailyLimit":1"""))
            owner.postJson("/api/keys/CHIRO_MAIL_POSTFACH_PASSWORD", """{"value":"$PASSWORD"}""")
            assertEquals(HttpStatusCode.Conflict, owner.post("/api/mail/accounts/postfach/lift", "{}").status)

            erika.deliver(invoice(1))
            erika.deliver(invoice(2))
            owner.postJson("/api/mail/accounts/postfach/check")
            val held = owner.looked { it["held"]!!.jsonPrimitive.boolean }
            assertEquals(1, held["taken"]!!.jsonPrimitive.int)
            assertEquals(1, held["waiting"]!!.jsonPrimitive.int)
            assertEquals(1, owner.fromMail().size)

            assertEquals(
                "Post may bring 1 more document today.",
                owner.postJson("/api/mail/accounts/postfach/lift").str("message"),
            )
            val lifted = owner.looked { it["taken"]!!.jsonPrimitive.int == 2 }
            assertEquals(2, lifted["allowed"]!!.jsonPrimitive.int)
            assertFalse(lifted["held"]!!.jsonPrimitive.boolean)
            assertEquals(2, owner.fromMail().size)
        }

    private object MailLimit {
        const val DAILY = 50
    }

    private companion object {
        /** The tests' account. Not `post`: the sample vault has a document from that one already. */
        const val ACCOUNT = "postfach"

        /** Invented, and long enough that finding one in a file would not be chance. */
        const val PASSWORD = "nur-fuer-den-test-4Kx8pWq2"
        const val WRONG = "falsch-und-erfunden-9Zt3mBv6"
    }
}
