package chiro.server

import chiro.core.knownsecrets.KnownSecretsSource
import chiro.core.service.VaultService
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.put
import java.nio.file.Path
import kotlin.io.path.createTempDirectory
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The Mirrors page's API: status, the text of mirrors.yaml, confirming a mirror that gets more. */
class MirrorsApiTest {
    private val root = createTempDirectory("chiro-mirrors-api")
    private val sample = Path.of(System.getProperty("chiro.sampleVault") ?: "../sample-vault")
    private val vault: Path = root.resolve("vault").also { sample.toFile().copyRecursively(it.toFile()) }
    private val mirrors: Path = root.resolve("mirrors")

    @AfterTest
    fun cleanUp() {
        root.toFile().deleteRecursively()
    }

    private suspend fun ApplicationTestBuilder.start(place: Path?) {
        val service = VaultService(vault).also { it.sync() }
        application {
            chiroModule(
                service,
                mirrorsRoot = place,
                ocrTools = null,
                piiDetector = null,
                secrets = KnownSecretsSource.NONE,
                importsRoot = root.resolve("imports"),
                onSetupLink = {},
                importFolder = null,
            )
        }
        startApplication()
    }

    @Test
    fun `the page shows each mirror, and a change that carries more needs the owner's word`() =
        testApplication {
            start(mirrors)
            val owner = signedIn(vault)
            var view = owner.json("/api/mirrors").obj
            assertEquals("true", view.str("available"))
            val names = view["mirrors"]!!.jsonArray.map { it.str("name") }
            assertEquals(listOf("pcloud", "syncthing-laptop"), names)
            val laptop = view["mirrors"]!!.jsonArray.single { it.str("name") == "syncthing-laptop" }.obj
            assertTrue(laptop.str("documents")!!.toInt() > 0)
            assertEquals(mirrors.resolve("syncthing-laptop").toString(), laptop.str("folder"))

            val text = view.str("text")!!
            val sha = view.str("sha256")!!
            // A looser limit is refused until confirmed, and journalled once saved.
            val looser = text.replace("tier_limit: open", "tier_limit: redacted")

            fun body(
                t: String,
                confirm: Boolean,
            ) = buildJsonObject {
                put("text", t)
                put("expected", sha)
                put("confirm", confirm)
            }.toString()
            val refused = owner.put("/api/mirrors", body(looser, false))
            assertEquals(HttpStatusCode.Conflict, refused.status)
            assertContains(refused.bodyAsText(), "pcloud")
            assertEquals(HttpStatusCode.OK, owner.put("/api/mirrors", body(looser, true)).status)
            assertContains(vault.resolve("00-09 System/01 Chiro/mirrors.yaml").readText(), "tier_limit: redacted")
            val journal =
                vault
                    .resolve("00-09 System/01 Chiro/journal")
                    .toFile()
                    .listFiles()!!
                    .single()
                    .readText()
            assertContains(journal, "\"type\":\"mirror.changed\",\"by\":\"user\"")

            // A stale hash, and a file the schema refuses, are refused.
            assertEquals(HttpStatusCode.Conflict, owner.put("/api/mirrors", body(looser, true)).status)
            view = owner.json("/api/mirrors").obj
            val fresh = view.str("sha256")!!
            val bad =
                buildJsonObject {
                    put("text", "chiro: 0\nmirrors:\n  - name: Bad Name\n")
                    put("expected", fresh)
                    put("confirm", true)
                }.toString()
            assertEquals(HttpStatusCode.BadRequest, owner.put("/api/mirrors", bad).status)

            // Nothing waits, so nothing to resume.
            assertEquals(HttpStatusCode.Conflict, owner.post("/api/mirrors/pcloud/resume").status)
        }

    @Test
    fun `the form adds, changes and retires mirrors, line by line, and asks before one carries more`() =
        testApplication {
            start(mirrors)
            val owner = signedIn(vault)
            val view = owner.json("/api/mirrors").obj
            assertEquals(listOf("open", "redacted", "ask"), view["tiers"]!!.jsonArray.map { it.str("id") })
            assertTrue(view["areas"]!!.jsonArray.map { it.str("number") }.containsAll(listOf("10-19", "50-59")))
            assertFalse(view["areas"]!!.jsonArray.any { it.str("number") == "00-09" })

            // A new mirror carries more: confirmed.
            val form = """{"name":"tablet","tierLimit":"open","areas":["10-19"],"syncTool":"Syncthing"}"""
            assertEquals(HttpStatusCode.Conflict, owner.post("/api/mirrors/entries", form).status)
            owner.postJson("/api/mirrors/entries", form.dropLast(1) + ""","confirm":true}""")
            val yaml = vault.resolve("00-09 System/01 Chiro/mirrors.yaml")
            assertContains(yaml.readText(), "name: tablet")
            assertEquals(
                HttpStatusCode.BadRequest,
                owner.post("/api/mirrors/entries", form.replace("tablet", "Tablet!")).status,
            )
            assertEquals(
                HttpStatusCode.BadRequest,
                owner.post("/api/mirrors/entries", form.replace("10-19", "00-09")).status,
            )
            assertEquals(
                HttpStatusCode.BadRequest,
                owner.post("/api/mirrors/entries", form.replace("open", "sealed")).status,
            )

            // Looser needs the word, narrower does not.
            val looser = """{"tierLimit":"ask","areas":null,"active":true}"""
            assertEquals(HttpStatusCode.Conflict, owner.put("/api/mirrors/entries/tablet", looser).status)
            assertEquals(
                HttpStatusCode.OK,
                owner
                    .put(
                        "/api/mirrors/entries/tablet",
                        looser.dropLast(1) + ""","confirm":true}""",
                    ).status,
            )
            assertEquals(
                HttpStatusCode.OK,
                owner
                    .put(
                        "/api/mirrors/entries/tablet",
                        """{"tierLimit":"open","areas":["10-19"],"active":false}""",
                    ).status,
            )
            val tablet =
                chiro.core.mirror.MirrorRegistry
                    .parse(yaml.readText())
                    .find("tablet")!!
            assertEquals(false, tablet.active)
            assertEquals(listOf("10-19"), tablet.areas)
            assertFalse(tablet.writeBack)

            // Write-back: on in the form, without a second click; nothing to answer while nothing waits.
            assertEquals(
                HttpStatusCode.OK,
                owner
                    .put(
                        "/api/mirrors/entries/tablet",
                        """{"tierLimit":"open","areas":["10-19"],"active":false,"writeBack":true}""",
                    ).status,
            )
            assertContains(yaml.readText(), "write_back: true")
            val shown =
                owner
                    .json("/api/mirrors")
                    .obj["mirrors"]!!
                    .jsonArray
                    .single { it.str("name") == "tablet" }
                    .obj
            assertEquals("true", shown.str("writeBack"))
            assertEquals(
                HttpStatusCode.Conflict,
                owner.post("/api/mirrors/tablet/device", """{"plans":true}""").status,
            )

            owner.postJson("/api/mirrors/entries/tablet/retire")
            assertTrue(
                chiro.core.mirror.MirrorRegistry
                    .parse(yaml.readText())
                    .find("tablet")!!
                    .revoked != null,
            )
            val journal =
                vault
                    .resolve("00-09 System/01 Chiro/journal")
                    .toFile()
                    .listFiles()!!
                    .single()
                    .readText()
            assertContains(journal, "added tablet")
            assertContains(journal, "tablet: tier_limit open -> ask, areas")
            assertContains(journal, "tablet: write_back false -> true")
            assertContains(journal, "retired tablet")
            // The sample's own entries and keys are untouched.
            assertContains(yaml.readText(), "name: syncthing-laptop")
        }

    @Test
    fun `without a place for mirrors the page says so, and nothing is written`() =
        testApplication {
            start(null)
            val owner = signedIn(vault)
            val view = owner.json("/api/mirrors").obj
            assertEquals("false", view.str("available"))
            assertEquals(HttpStatusCode.Conflict, owner.post("/api/mirrors/pcloud/resume").status)
            assertFalse(mirrors.exists())
        }
}
