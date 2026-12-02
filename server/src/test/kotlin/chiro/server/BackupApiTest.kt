package chiro.server

import chiro.core.backup.BackupConfig
import chiro.core.backup.BackupSchedule
import chiro.core.backup.BackupSettings
import chiro.core.backup.BackupSettingsStore
import chiro.core.backup.BackupTarget
import chiro.core.backup.Restic
import chiro.core.backup.TargetKind
import chiro.core.knownsecrets.KnownSecretsSource
import chiro.core.service.VaultService
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assumptions.assumeTrue
import java.nio.file.Path
import java.util.UUID
import kotlin.io.path.createTempDirectory
import kotlin.io.path.readText
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** The Backups page's API, with the real restic into a temp repository. */
class BackupApiTest {
    private val root = createTempDirectory("chiro-backup-api")
    private val sample = Path.of(System.getProperty("chiro.sampleVault") ?: "../sample-vault")
    private val vault: Path = root.resolve("vault").also { sample.toFile().copyRecursively(it.toFile()) }
    private val settingsFile: Path = root.resolve("data/settings.json")
    private val repo = root.resolve("repo").toString()

    /** What the backups read from the environment in these tests: paths, and secrets where a test gives them. */
    private val paths =
        mapOf(
            "RESTIC_CACHE_DIR" to root.resolve("cache").toString(),
            "CHIRO_RESTORE_CHECK_DIR" to root.resolve("restore-check").toString(),
        )

    @AfterTest
    fun cleanUp() {
        root.toFile().deleteRecursively()
    }

    private fun resticHere() =
        assumeTrue(Restic(BackupConfig(repository = repo)).version() != null, "restic is not installed")

    private suspend fun ApplicationTestBuilder.start(
        settings: BackupSettings? = null,
        env: Map<String, String> = emptyMap(),
    ) {
        settings?.let { BackupSettingsStore(settingsFile).save(it) }
        val service = VaultService(vault).also { it.sync() }
        application {
            chiroModule(
                service,
                backupSettings = settingsFile,
                backupEnv = paths + env,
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

    private fun JsonElement.target(id: String) = obj["targets"]!!.jsonArray.single { it.str("id") == id }.obj

    private suspend fun OwnerBrowser.waitWhile(
        id: String,
        what: String,
    ): JsonObject {
        val deadline = System.currentTimeMillis() + 60_000
        var view: JsonObject
        do {
            Thread.sleep(200)
            view = json("/api/backup").target(id)
        } while (view.str(what) == "true" && System.currentTimeMillis() < deadline)
        return view
    }

    @Test
    fun `off - the page offers the kinds, each with the variables it needs, and nothing runs`() =
        testApplication {
            start()
            val owner = signedIn(vault)
            val view = owner.json("/api/backup").obj
            assertTrue(view["targets"]!!.jsonArray.isEmpty())
            val kinds = view["kinds"]!!.jsonArray.associate { it.str("kind")!! to it.obj }
            // Backblaze B2 is an S3 target.
            assertEquals(listOf("folder", "rest", "s3", "sftp", "rclone"), kinds.keys.toList())
            assertEquals(
                listOf("AWS_ACCESS_KEY_ID", "AWS_SECRET_ACCESS_KEY"),
                kinds["s3"]!!["variables"]!!.jsonArray.map { it.str("name") },
            )
            assertTrue(kinds["folder"]!!["variables"]!!.jsonArray.isEmpty())
            assertContains(kinds["sftp"]!!.str("unavailable")!!, "ssh")
            // rclone: offered, but no remote is defined in the environment yet.
            assertEquals(null, kinds["rclone"]!!.str("unavailable"))
            assertTrue(kinds["rclone"]!!["remotes"]!!.jsonArray.isEmpty())
            // The types the wizard names before a remote is defined.
            assertEquals(
                listOf("pcloud", "drive", "dropbox"),
                kinds["rclone"]!!["types"]!!.jsonArray.map { it.str("type") },
            )
            assertEquals("unset", view["password"]!!.str("state"))
            assertEquals(HttpStatusCode.Conflict, owner.post("/api/backup/targets/folder/run").status)
            assertEquals(null, owner.json("/api/overview").str("backup"))
        }

    @Test
    fun `the owner adds a folder, its first run makes the repository, then off, and the schedule`() =
        testApplication {
            resticHere()
            start()
            val owner = signedIn(vault)
            val repo = root.resolve("page-repo").toString()
            val bad = owner.post("/api/backup/targets", """{"kind":"folder","folder":""}""")
            assertEquals(HttpStatusCode.BadRequest, bad.status)
            assertContains(bad.bodyAsText(), "Pick a folder")
            var view = owner.postJson("/api/backup/targets", """{"kind":"folder","folder":"$repo"}""")
            var target = view.target("folder")
            assertEquals("true", target.str("enabled"), view.toString())
            assertEquals("false", target.str("unencrypted"))
            // Adding it starts its first run, which makes the repository.
            assertEquals("true", target.str("running"), target.toString())
            target = owner.waitWhile("folder", "running")
            assertEquals("ok", target.str("status"), target.toString())
            assertEquals("true", target.str("ready"))
            assertNotNull(target.str("made"))
            assertTrue(
                Path
                    .of(repo)
                    .resolve("config")
                    .toFile()
                    .exists(),
            )
            // The schedule, once for every target.
            assertEquals(
                HttpStatusCode.BadRequest,
                owner.post("/api/backup/schedule", """{"times":["3 Uhr"]}""").status,
            )
            view = owner.postJson("/api/backup/schedule", """{"times":["02:30"],"restoreDays":0}""")
            assertEquals(
                listOf("02:30"),
                view.obj["schedule"]!!
                    .obj["times"]!!
                    .jsonArray
                    .map { it.jsonPrimitive.content },
            )
            // Off: the schedule stops, the target and its last snapshot stay.
            view =
                owner.postJson("/api/backup/targets/folder", """{"kind":"folder","folder":"$repo","enabled":false}""")
            target = view.target("folder")
            assertEquals("off", target.str("status"))
            assertNotNull(target["last"])
            assertEquals(null, owner.json("/api/overview").str("backup"))
            // Removed: gone from the page, the repository stays.
            view = OwnerBrowser.parsed(owner.delete("/api/backup/targets/folder"))
            assertTrue(view.obj["targets"]!!.jsonArray.isEmpty())
            assertTrue(
                Path
                    .of(repo)
                    .resolve("config")
                    .toFile()
                    .exists(),
            )
        }

    @Test
    fun `a repository gone after its first run is not made again until the owner says so`() =
        testApplication {
            resticHere()
            start()
            val owner = signedIn(vault)
            owner.postJson("/api/backup/targets", """{"kind":"folder","folder":"$repo"}""")
            assertEquals("ok", owner.waitWhile("folder", "running").str("status"))
            // Gone, as on a disk that is not mounted.
            Path.of(repo).toFile().deleteRecursively()
            owner.post("/api/backup/targets/folder/run").also { assertEquals(HttpStatusCode.Accepted, it.status) }
            val failed = owner.waitWhile("folder", "running")
            val failure = failed["failure"]!!.obj
            assertEquals("NO_REPOSITORY", failure.str("kind"), failed.toString())
            assertNotNull(failure.str("hint"))
            assertEquals("true", failed.str("ready"))
            assertFalse(Path.of(repo).toFile().exists(), "not made again on its own")
            // The owner's word: made again, and backed up into.
            owner.post("/api/backup/targets/folder/init").also {
                assertEquals(HttpStatusCode.OK, it.status, it.bodyAsText())
            }
            assertEquals("ok", owner.waitWhile("folder", "running").str("status"))
            assertTrue(
                Path
                    .of(repo)
                    .resolve("config")
                    .toFile()
                    .exists(),
            )
        }

    @Test
    fun `a remote target needs its variables and the owner's word, no account in its address, every page warns`() =
        testApplication {
            val key = UUID.randomUUID().toString()
            start(env = mapOf("RESTIC_REST_USERNAME" to "chiro", "RESTIC_REST_PASSWORD" to key))
            val owner = signedIn(vault)
            // An account in the address is refused.
            val withAccount =
                owner.post(
                    "/api/backup/targets?confirm=true",
                    """{"kind":"rest","url":"https://chiro:$key@nas.example:8000/chiro"}""",
                )
            assertEquals(HttpStatusCode.BadRequest, withAccount.status)
            assertContains(withAccount.bodyAsText(), "account")
            assertFalse(key in withAccount.bodyAsText())
            assertFalse(settingsFile.toFile().exists() && key in settingsFile.readText())
            // S3 without its variables: refused, with their names.
            val s3 = owner.post("/api/backup/targets?confirm=true", """{"kind":"s3","bucket":"vault-s3"}""")
            assertEquals(HttpStatusCode.BadRequest, s3.status)
            assertContains(s3.bodyAsText(), "AWS_ACCESS_KEY_ID and AWS_SECRET_ACCESS_KEY")
            val remote = "rest:https://nas.example:8000/chiro"
            val body = """{"kind":"rest","url":"https://nas.example:8000/chiro"}"""
            val unconfirmed = owner.post("/api/backup/targets", body)
            assertEquals(HttpStatusCode.Conflict, unconfirmed.status)
            assertContains(unconfirmed.bodyAsText(), "confirm")
            val confirmed = owner.post("/api/backup/targets?confirm=true", body)
            assertEquals(HttpStatusCode.OK, confirmed.status)
            val view = Json.parseToJsonElement(confirmed.bodyAsText())
            assertEquals(remote, view.target("rest").str("target"))
            assertEquals("true", view.target("rest").str("unencrypted"))
            assertEquals(
                listOf(remote),
                owner
                    .json("/api/counts")
                    .obj["unencryptedBackups"]!!
                    .jsonArray
                    .map { it.jsonPrimitive.content },
            )
            // The kind is taken now: one account each.
            val kinds = view.obj["kinds"]!!.jsonArray.associate { it.str("kind")!! to it.obj }
            assertEquals("true", kinds["rest"]!!.str("taken"))
            assertEquals(
                listOf("set", "set"),
                kinds["rest"]!!["variables"]!!.jsonArray.map { it.str("state") },
            )
            assertEquals(
                HttpStatusCode.BadRequest,
                owner
                    .post(
                        "/api/backup/targets?confirm=true",
                        """{"kind":"rest","url":"https://other.example/"}""",
                    ).status,
            )
            for (path in listOf("/api/backup", "/api/counts", "/api/overview", "/api/setup", "/api/setup/services")) {
                assertFalse(key in owner.get(path).bodyAsText(), path)
            }
            assertFalse(key in settingsFile.readText(), "no secret in /data/settings.json")
        }

    @Test
    fun `an rclone remote - named with its variables, never their values, added on the owner's word`() =
        testApplication {
            val access = "atok-" + UUID.randomUUID()
            val token = """{"access_token":"$access","token_type":"bearer","expiry":"0001-01-01T00:00:00Z"}"""
            start(
                env =
                    mapOf(
                        "RCLONE_CONFIG_PCLOUD_TYPE" to "pcloud",
                        "RCLONE_CONFIG_PCLOUD_TOKEN" to token,
                        "RCLONE_CONFIG_PCLOUD_HOSTNAME" to "eapi.pcloud.com",
                        "RCLONE_CONFIG_BROKEN_TYPE" to "drive",
                        "RCLONE_CONFIG_BROKEN_TOKEN" to access,
                    ),
            )
            val owner = signedIn(vault)
            val kinds =
                owner
                    .json("/api/backup")
                    .obj["kinds"]!!
                    .jsonArray
                    .associate { it.str("kind")!! to it.obj }
            val remotes = kinds["rclone"]!!["remotes"]!!.jsonArray.associate { it.str("name")!! to it.obj }
            assertEquals(listOf("broken", "pcloud"), remotes.keys.toList())
            assertEquals("pcloud", remotes["pcloud"]!!.str("type"))
            assertEquals(
                listOf("RCLONE_CONFIG_PCLOUD_TYPE", "RCLONE_CONFIG_PCLOUD_TOKEN", "RCLONE_CONFIG_PCLOUD_HOSTNAME"),
                remotes["pcloud"]!!["variables"]!!.jsonArray.map { it.str("name") },
                "a pCloud remote's options are named in their order",
            )
            assertEquals("false", remotes["pcloud"]!!["variables"]!!.jsonArray[1].str("optional"))
            assertEquals("true", remotes["pcloud"]!!["variables"]!!.jsonArray[2].str("optional"))
            assertEquals(
                listOf("set", "problem"),
                remotes["broken"]!!["variables"]!!.jsonArray.map { it.str("state") },
                "a token rclone cannot read",
            )
            // A remote with a token rclone cannot read is refused.
            val broken =
                owner.post(
                    "/api/backup/targets?confirm=true",
                    """{"kind":"rclone","remote":"broken","path":"chiro"}""",
                )
            assertEquals(HttpStatusCode.BadRequest, broken.status)
            assertContains(broken.bodyAsText(), "rclone authorize")
            val body = """{"kind":"rclone","remote":"pcloud","path":"Backups/chiro"}"""
            assertEquals(HttpStatusCode.Conflict, owner.post("/api/backup/targets", body).status)
            val added = owner.post("/api/backup/targets?confirm=true", body)
            assertEquals(HttpStatusCode.OK, added.status)
            val view = Json.parseToJsonElement(added.bodyAsText())
            assertEquals("rclone:pcloud:Backups/chiro", view.target("rclone").str("target"))
            assertEquals("pcloud (rclone)", view.target("rclone").str("label"))
            assertEquals("true", view.target("rclone").str("unencrypted"))
            val after =
                view.obj["kinds"]!!
                    .jsonArray
                    .single { it.str("kind") == "rclone" }
                    .obj
            assertEquals("true", after["remotes"]!!.jsonArray.single { it.str("name") == "pcloud" }.str("taken"))
            assertEquals("false", after.str("taken"), "the other remote is free")
            for (path in listOf("/api/backup", "/api/counts", "/api/overview", "/api/setup", "/api/setup/services")) {
                val text = owner.get(path).bodyAsText()
                assertFalse(access in text, path)
            }
            assertFalse(access in settingsFile.readText(), "no token in /data/settings.json")
        }

    @Test
    fun `a secret set twice is a problem the page names, and neither is used`() =
        testApplication {
            start(
                env =
                    mapOf(
                        "RESTIC_REST_PASSWORD" to "one",
                        "RESTIC_REST_PASSWORD_FILE" to root.resolve("pw").toString(),
                    ),
            )
            val owner = signedIn(vault)
            val secret =
                owner
                    .json("/api/backup")
                    .obj["kinds"]!!
                    .jsonArray
                    .single { it.str("kind") == "rest" }
                    .obj["variables"]!!
                    .jsonArray
                    .single { it.str("name") == "RESTIC_REST_PASSWORD" }
                    .obj
            assertEquals("problem", secret.str("state"))
            assertContains(secret.str("problem")!!, "neither")
        }

    @Test
    fun `a first run makes the repository, the owner's init finds it there, and the password shows nowhere`() =
        testApplication {
            resticHere()
            val password = UUID.randomUUID().toString()
            start(
                BackupSettings(listOf(BackupTarget("folder", TargetKind.FOLDER, folder = repo)), BackupSchedule()),
                mapOf("CHIRO_BACKUP_PASSWORD" to password),
            )
            // Only the owner.
            assertEquals(HttpStatusCode.Unauthorized, client.get("/api/backup").status)
            val owner = signedIn(vault)
            var view = owner.json("/api/backup").target("folder")
            assertEquals("no backup yet", view.str("status"))
            assertEquals("false", view.str("ready"))
            assertEquals("set", owner.json("/api/backup").obj["password"]!!.str("state"))

            owner.post("/api/backup/targets/folder/run").also {
                assertEquals(HttpStatusCode.Accepted, it.status, it.bodyAsText())
            }
            view = owner.waitWhile("folder", "running")
            assertEquals("ok", view.str("status"), view.toString())
            val last = assertNotNull(view["last"]).obj
            assertTrue(last.str("files")!!.toLong() > 100)
            assertEquals("1", view.str("snapshots"))
            assertEquals("true", view.str("ready"))
            // A test restore on the owner's word: every document as its notes file says.
            owner.post("/api/backup/targets/folder/check").also {
                assertEquals(HttpStatusCode.Accepted, it.status, it.bodyAsText())
            }
            view = owner.waitWhile("folder", "checking")
            val restore = view["restore"]!!.obj
            assertEquals("true", restore.str("passed"), restore.toString())
            assertTrue(restore.str("documents")!!.toInt() > 50)
            assertEquals("true", view["check"]!!.obj.str("passed"))

            // Once made, never again: a second click finds it there and says so, without a second repository or run.
            owner
                .post(
                    "/api/backup/targets/folder/init",
                ).also { assertEquals(HttpStatusCode.OK, it.status, it.bodyAsText()) }
            assertEquals("1", owner.json("/api/backup").target("folder").str("snapshots"))

            val overview = owner.json("/api/overview").obj
            assertEquals("ok", overview.str("backup"))
            assertEquals(last.str("time"), overview.str("backupAt"))
            val steps =
                owner
                    .json("/api/setup")
                    .obj["steps"]!!
                    .jsonArray
                    .associate { it.str("id")!! to it.obj }
            assertEquals("true", steps["backup"]!!.str("done"))

            for (path in listOf("/api/backup", "/api/overview", "/api/setup", "/api/setup/services", "/api/counts")) {
                assertFalse(password in owner.get(path).bodyAsText(), path)
            }
            assertTrue(
                owner
                    .json("/api/counts")
                    .obj["unencryptedBackups"]!!
                    .jsonArray
                    .isEmpty(),
                "a folder, and a password: no warning",
            )
        }
}
