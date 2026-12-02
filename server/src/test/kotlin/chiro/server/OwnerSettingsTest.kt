package chiro.server

import chiro.core.clients.ClientRegistry
import chiro.core.journal.JournalEvent
import chiro.core.knownsecrets.Age
import chiro.core.knownsecrets.KnownSecretsSource
import chiro.core.knownsecrets.KnownSecretsStore
import chiro.core.policy.Policies
import chiro.core.policy.TierResolver
import chiro.core.service.VaultService
import chiro.core.vault.Location
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.nio.file.Path
import kotlin.io.path.createTempDirectory
import kotlin.io.path.readText
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The owner's settings in the web app: trash, clients, policies, folder notes, known secrets. */
class OwnerSettingsTest {
    private val sample = Path.of(System.getProperty("chiro.sampleVault") ?: "../sample-vault")
    private val root = createTempDirectory("chiro-owner-settings")
    private val vault: Path = root.resolve("vault").also { sample.toFile().copyRecursively(it.toFile()) }
    private val service = VaultService(vault).also { it.sync() }
    private val policiesFile = vault.resolve("00-09 System/01 Chiro/policies.yaml")

    @AfterTest
    fun cleanUp() {
        root.toFile().deleteRecursively()
    }

    private fun lastEvent() = service.journal()!!.read().last()

    @Test
    fun `trash, clients and their limits change through the owner API, each journalled`() =
        testApplication {
            application { chiroModule(service, ocrTools = null, piiDetector = null, secrets = KnownSecretsSource.NONE) }
            val browser = signedIn(vault)

            // Trash a document, then delete it for good: only with the confirmation.
            val doc =
                service.snapshot!!.documents.first {
                    it.location.zone == Location.Zone.VAULT && it.meta.id != null
                }
            val id = doc.meta.id!!
            val trash = browser.postJson("/api/documents/$id/trash").obj
            browser.postJson("/api/plans/${trash.str("id")}/apply")
            val listed = browser.json("/api/trash").jsonArray
            assertTrue(listed.any { it.obj["doc"]!!.str("id") == id })
            assertEquals(HttpStatusCode.Conflict, browser.post("/api/trash/$id/purge", """{"confirm":false}""").status)
            browser.postJson("/api/trash/$id/purge", """{"confirm":true}""")
            service.sync()
            assertEquals(null, service.snapshot!!.document(id))
            assertEquals(JournalEvent.DOCUMENT_PURGED, lastEvent().type)
            assertEquals("user", lastEvent().by)

            // A new client: its token once, then only its hash in clients.yaml.
            val created = browser.postJson("/api/clients", """{"name":"Test Agent","trust":"local"}""").obj
            val token = created.str("token")!!
            val clientId = created["client"]!!.str("id")!!
            val yaml = vault.resolve("00-09 System/01 Chiro/clients.yaml").readText()
            assertFalse(token in yaml)
            assertEquals("open", created["client"]!!.str("limit"))

            // Raising its limit shows what it would see and needs the confirmation.
            val preview = browser.postJson("/api/clients/$clientId/limit/preview", """{"tier":"redacted"}""").obj
            assertEquals("true", preview["raises"]!!.jsonPrimitive.content)
            assertTrue(preview["documents"]!!.jsonObject.isNotEmpty())
            assertEquals(
                HttpStatusCode.Conflict,
                browser.post("/api/clients/$clientId/limit", """{"tier":"redacted"}""").status,
            )
            browser.postJson("/api/clients/$clientId/limit", """{"tier":"redacted","confirm":true}""")
            assertEquals("tier_limit open -> redacted", lastEvent().change)
            // Sealed is server-only.
            assertEquals(
                HttpStatusCode.BadRequest,
                browser.post("/api/clients/$clientId/limit", """{"tier":"sealed","confirm":true}""").status,
            )
            browser.postJson("/api/clients/$clientId/writes", """{"mode":"approve"}""")
            browser.postJson("/api/clients/$clientId/revoke")
            service.sync()
            val client = ClientRegistry.of(service.snapshot!!).find(clientId)!!
            assertEquals("redacted", client.tierLimit)
            assertTrue(client.revoked != null)
        }

    @Test
    fun `the cloud classifier is switched on and off in the app, journalled, and nothing else changes`() =
        testApplication {
            application { chiroModule(service, ocrTools = null, piiDetector = null, secrets = KnownSecretsSource.NONE) }
            val browser = signedIn(vault)
            val file = vault.resolve("00-09 System/01 Chiro/clients.yaml")
            val before = file.readText()
            val classifier =
                browser.json("/api/clients").obj["clients"]!!.jsonArray.first {
                    it.str("kind") ==
                        "classifier"
                }
            val id = classifier.str("id")!!
            assertEquals("false", classifier.obj["active"]!!.jsonPrimitive.content)
            // It never passes the gate: the API names no tier limit for it.
            assertEquals(null, classifier.str("limit"))
            browser.postJson("/api/clients/$id/active", """{"active":true}""")
            service.sync()
            assertEquals(
                true,
                chiro.core.classify.ClassifierClient
                    .of(service.snapshot!!)!!
                    .active,
            )
            assertEquals("active false -> true", lastEvent().change)
            // Only that line changed.
            val changed = before.lines().zip(file.readText().lines()).count { (a, b) -> a != b }
            assertEquals(1, changed)
            browser.postJson("/api/clients/$id/active", """{"active":false}""")
            assertEquals(before, file.readText())
            // A client that is not the classifier has no such switch.
            val other =
                browser
                    .json("/api/clients")
                    .obj["clients"]!!
                    .jsonArray
                    .first { it.str("kind") == null }
            assertEquals(
                HttpStatusCode.BadRequest,
                browser.post("/api/clients/${other.str("id")}/active", """{"active":true}""").status,
            )
        }

    @Test
    fun `policy settings keep the file's comments, and a loosening change needs the confirmation`() =
        testApplication {
            application { chiroModule(service, ocrTools = null, piiDetector = null, secrets = KnownSecretsSource.NONE) }
            val browser = signedIn(vault)
            val policies = browser.json("/api/policies").obj
            val sha = policies.str("sha256")!!
            val before = policiesFile.readText()
            assertContains(before, "# minimal: id, type, date")

            // Trash retention and ask_search_metadata: the lines change, the comment stays.
            browser
                .put(
                    "/api/policies/settings",
                    """{"sha256":"$sha","trashRetentionDays":45,"askSearchMetadata":"title"}""",
                ).let { assertEquals(HttpStatusCode.OK, it.status) }
            val after = policiesFile.readText()
            assertContains(after, "retention_days: 45")
            assertContains(after, "ask_search_metadata: title   # minimal: id, type, date")
            assertEquals(JournalEvent.POLICY_CHANGED, lastEvent().type)
            assertEquals("user", lastEvent().by)

            // The old hash no longer fits: no lost update.
            assertEquals(
                HttpStatusCode.Conflict,
                browser.put("/api/policies/settings", """{"sha256":"$sha","trashRetentionDays":10}""").status,
            )
            val sha2 = browser.json("/api/policies").str("sha256")!!
            // default_tier open loosens every unconfigured folder: refused without the confirmation.
            assertEquals(
                HttpStatusCode.Conflict,
                browser.put("/api/policies/settings", """{"sha256":"$sha2","defaultTier":"open"}""").status,
            )
            // Tier ids and Sealed's releases are not the editor's to change.
            val renamed = after.replace("- id: open", "- id: public")
            val check = browser.postJson("/api/policies/check", """{"sha256":"$sha2","text":${quote(renamed)}}""").obj
            assertTrue(check["errors"]!!.jsonArray.isNotEmpty())
            val opened = after.replace("    local: deny\n    cloud: deny", "    local: full\n    cloud: deny")
            assertEquals(
                HttpStatusCode.BadRequest,
                browser.put("/api/policies", """{"sha256":"$sha2","text":${quote(opened)},"confirm":true}""").status,
            )
            assertEquals(after, policiesFile.readText())

            // Values in clear: the check names the tier, and saving it needs the confirmation.
            val reveal = after.replaceFirst(Regex("""reveal: none[^\n]*"""), "reveal: approve")
            val revealCheck =
                browser
                    .postJson(
                        "/api/policies/check",
                        """{"sha256":"$sha2","text":${quote(reveal)}}""",
                    ).obj
            assertEquals(
                "redacted",
                revealCheck["revealOn"]!!
                    .jsonArray
                    .single()
                    .jsonPrimitive.content,
            )
            assertEquals(
                HttpStatusCode.Conflict,
                browser.put("/api/policies", """{"sha256":"$sha2","text":${quote(reveal)}}""").status,
            )
            browser
                .put("/api/policies", """{"sha256":"$sha2","text":${quote(reveal)},"confirm":true}""")
                .let { assertEquals(HttpStatusCode.OK, it.status) }
            val shown = browser.json("/api/policies").obj
            assertEquals(
                listOf("redacted"),
                shown["tiers"]!!
                    .jsonArray
                    .map { it.jsonObject }
                    .filter { it["reveal"]?.jsonPrimitive?.content == "true" }
                    .map { it["id"]!!.jsonPrimitive.content },
            )
            assertEquals(
                10,
                shown["settings"]!!
                    .jsonObject["bulkBrakeReveals"]!!
                    .jsonPrimitive.content
                    .toInt(),
            )
        }

    @Test
    fun `search_model is set in the policy settings, journalled, and read back`() =
        testApplication {
            application { chiroModule(service, ocrTools = null, piiDetector = null, secrets = KnownSecretsSource.NONE) }
            val browser = signedIn(vault)
            val policies = browser.json("/api/policies").obj
            assertEquals("idle", policies["settings"]!!.jsonObject.str("searchModel"))
            browser
                .put("/api/policies/settings", """{"sha256":"${policies.str("sha256")}","searchModel":"keep"}""")
                .let { assertEquals(HttpStatusCode.OK, it.status) }
            assertContains(policiesFile.readText(), "search_model: keep")
            assertEquals(JournalEvent.POLICY_CHANGED, lastEvent().type)
            assertTrue(Policies.load(policiesFile).searchModelKeep)
            assertEquals(
                "keep",
                browser
                    .json("/api/policies")
                    .obj["settings"]!!
                    .jsonObject
                    .str("searchModel"),
            )
        }

    @Test
    fun `a folder's settings go into its note, journalled, and a looser tier needs the confirmation`() =
        testApplication {
            application { chiroModule(service, ocrTools = null, piiDetector = null, secrets = KnownSecretsSource.NONE) }
            val browser = signedIn(vault)
            val snapshot = service.snapshot!!
            val resolver = TierResolver(Policies.of(snapshot)!!, snapshot.folderNotes)
            // An ID folder with documents that inherits redacted.
            val folder =
                snapshot.documents
                    .filter { it.location.zone == Location.Zone.VAULT && it.location.id != null }
                    .first {
                        resolver.resolve(it).folderTier == "redacted" &&
                            snapshot.folderNotes[it.location.folder]?.tier == null
                    }.location.folder
            val q = java.net.URLEncoder.encode(folder, Charsets.UTF_8)
            val settings = browser.json("/api/folders/settings?folder=$q").obj
            assertEquals("redacted", settings.str("inheritedTier"))

            val tighten = """{"folder":${quote(folder)},"tier":"ask","ocrOff":true}"""
            val impact = browser.postJson("/api/folders/settings/preview", tighten).obj
            assertEquals("0", impact["looser"]!!.jsonPrimitive.content)
            assertTrue(impact["tighter"]!!.jsonPrimitive.content.toInt() > 0)
            assertEquals(HttpStatusCode.OK, browser.put("/api/folders/settings", tighten).status)
            service.sync()
            val note = service.snapshot!!.folderNotes[folder]!!
            assertEquals("ask", note.tier)
            assertTrue(note.ocrOff)
            assertEquals(JournalEvent.FOLDER_NOTE, lastEvent().type)
            assertEquals("user", lastEvent().by)
            assertContains(lastEvent().change!!, "tier ask")
            // The sync afterwards journals nothing more: the change was chiro's own.
            val seq = service.journal()!!.lastSeq()
            service.sync()
            assertEquals(seq, service.journal()!!.lastSeq())

            // Back to inherit loosens: refused without the confirmation, then saved with it.
            val loosen = """{"folder":${quote(folder)},"tier":""}"""
            assertEquals(HttpStatusCode.Conflict, browser.put("/api/folders/settings", loosen).status)
            assertEquals(
                HttpStatusCode.OK,
                browser
                    .put(
                        "/api/folders/settings",
                        loosen.dropLast(1) + ""","confirm":true}""",
                    ).status,
            )
            service.sync()
            assertEquals(null, service.snapshot!!.folderNotes[folder]!!.tier)
            // Outside the vault or the filed area: refused.
            assertTrue(browser.get("/api/folders/settings?folder=..%2F..").status.value in setOf(400, 404))
        }

    @Test
    fun `a folder's settings name the folder above that sets what it inherits`() =
        testApplication {
            application { chiroModule(service, ocrTools = null, piiDetector = null, secrets = KnownSecretsSource.NONE) }
            val browser = signedIn(vault)
            // A course folder below the category that keeps its pages out of search and the classifier.
            val courses = vault.resolve("70-79 Bildung/72 Weiterbildung/72.01 Kurse")
            courses.toFile().mkdirs()
            courses.resolve("72.01 Kurse.md").toFile().writeText("---\nchiro: 0\n---\n# 72.01 Kurse\n")
            service.sync()

            suspend fun settings(folder: String) =
                browser.json("/api/folders/settings?folder=${java.net.URLEncoder.encode(folder, Charsets.UTF_8)}").obj

            // No folder above sets a tier: the default applies, and the folder may set any tier.
            val below = settings("70-79 Bildung/72 Weiterbildung/72.01 Kurse")
            assertEquals("redacted", below.str("inheritedTier"))
            assertEquals(null, below.str("tierSetBy"))
            assertEquals("redacted", below.str("defaultTier"))
            assertEquals("70-79 Bildung/72 Weiterbildung", below.str("searchMetadataBy"))
            assertEquals("70-79 Bildung/72 Weiterbildung", below.str("injectionPatternsBy"))
            assertEquals(null, below.str("ocrOffBy"))
            assertEquals("30", below.str("inheritedTrashRetentionDays"))
            assertEquals(null, below.str("trashRetentionBy"))
            assertEquals(null, below.str("heldBy"))

            // The area sets Ask: its categories inherit it from there.
            val work = settings("20-29 Arbeit/21 Arbeitgeber")
            assertEquals("ask", work.str("inheritedTier"))
            assertEquals("20-29 Arbeit", work.str("tierSetBy"))

            // `ocr: off` on a category reaches its ID folders; the category's own note is not "above" itself.
            assertEquals(
                "90-99 Persönlich/92 Urkunden",
                settings("90-99 Persönlich/92 Urkunden/92.01 Geburtsurkunde").str("ocrOffBy"),
            )
            assertEquals(null, settings("90-99 Persönlich/92 Urkunden").str("ocrOffBy"))
        }

    @Test
    fun `known secrets are listed masked, added by value and tried on a text`() {
        val store = KnownSecretsStore(root.resolve("data/known-secrets.age"), Age.generateIdentity())
        testApplication {
            application {
                chiroModule(
                    service,
                    ocrTools = null,
                    piiDetector = null,
                    secrets = KnownSecretsSource(store),
                )
            }
            val browser = signedIn(vault)
            browser.postJson("/api/secrets", """{"type":"person","value":"Erika Mustermann","note":"test"}""")
            browser.postJson("/api/secrets", """{"type":"iban","value":"DE02 1203 0000 0000 2020 51"}""")
            val listed = browser.json("/api/secrets").obj["entries"]!!.jsonArray
            assertEquals(2, listed.size)
            assertEquals("E•••• M•••••••••", listed[0].str("masked"))
            assertFalse(listed.toString().contains("Mustermann"))
            val tried = browser.postJson("/api/secrets/test", """{"text":"Frau Erika Mustermann zahlt."}""").obj
            assertFalse("Mustermann" in tried.str("text")!!)
            browser.delete("/api/secrets/${listed[1].str("id")}").let { assertEquals(HttpStatusCode.OK, it.status) }
            assertEquals(1, store.load().entries.size)
            assertEquals(
                HttpStatusCode.BadRequest,
                browser.post("/api/secrets", """{"type":"spaceship","value":"x"}""").status,
            )
        }
    }

    @Test
    fun `without a key the known-secrets list says how to set one up and takes nothing`() =
        testApplication {
            application { chiroModule(service, ocrTools = null, piiDetector = null, secrets = KnownSecretsSource.NONE) }
            val browser = signedIn(vault)
            assertEquals(
                "false",
                browser
                    .json("/api/secrets")
                    .obj["configured"]!!
                    .jsonPrimitive.content,
            )
            assertEquals(
                HttpStatusCode.Conflict,
                browser.post("/api/secrets", """{"type":"person","value":"X Y"}""").status,
            )
        }

    private fun quote(s: String) =
        kotlinx.serialization.json
            .JsonPrimitive(s)
            .toString()
}
