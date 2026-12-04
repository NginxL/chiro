package chiro.core.backup

import chiro.core.approval.ApprovalRequest
import chiro.core.approval.Notifier
import chiro.core.config.Environment
import chiro.core.service.VaultService
import org.junit.jupiter.api.Assumptions.assumeTrue
import java.nio.file.Path
import java.util.UUID
import kotlin.io.path.createDirectories
import kotlin.io.path.createTempDirectory
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Targets on rclone's remotes: defined in the environment, each run with its own remote's variables only. */
class RcloneTest {
    private val temp: Path = createTempDirectory("chiro-rclone")
    private val vault: Path = temp.resolve("vault").createDirectories()

    @AfterTest
    fun cleanUp() {
        temp.toFile().deleteRecursively()
    }

    /** An OAuth token as rclone authorize prints it; invented. */
    private val access = "atok-" + UUID.randomUUID().toString()
    private val token = """{"access_token":"$access","token_type":"bearer","expiry":"0001-01-01T00:00:00Z"}"""

    /** A container's environment: two rclone remotes, rclone's own flags, and every other backup secret. */
    private val env =
        mapOf(
            "PATH" to "/usr/local/bin:/usr/bin:/bin",
            "RCLONE_CONFIG_PCLOUD_TYPE" to "pcloud",
            "RCLONE_CONFIG_PCLOUD_TOKEN" to token,
            "RCLONE_CONFIG_PCLOUD_HOSTNAME" to "eapi.pcloud.com",
            "RCLONE_CONFIG_DRIVE_TYPE" to "drive",
            "RCLONE_CONFIG_DRIVE_TOKEN" to """{"access_token":"other-${UUID.randomUUID()}"}""",
            "RCLONE_CONFIG_DRIVE_HASH_TYPE" to "md5",
            "RCLONE_CONFIG_EMPTY_TYPE" to " ",
            "RCLONE_CONFIG" to "/home/someone/.config/rclone/rclone.conf",
            "RCLONE_CONFIG_PASS" to "config-pass",
            "RCLONE_BWLIMIT" to "1M",
            "RCLONE_PCLOUD_HOSTNAME" to "api.pcloud.com",
            "AWS_ACCESS_KEY_ID" to "aws-id",
            "AWS_SECRET_ACCESS_KEY" to "aws-key-" + UUID.randomUUID(),
            "B2_ACCOUNT_ID" to "b2-id",
            "B2_ACCOUNT_KEY" to "b2-key-" + UUID.randomUUID(),
            "RESTIC_REST_USERNAME" to "chiro",
            "RESTIC_REST_PASSWORD" to "rest-pass-" + UUID.randomUUID(),
            "CHIRO_SECRETS_KEY" to "AGE-SECRET-KEY-INVENTED",
            "CHIRO_AI_ROUTER_KEY" to "sk-invented-" + UUID.randomUUID(),
            "CHIRO_AI_LM_STUDIO_KEY_FILE" to "/run/secrets/lm-studio",
        )

    private fun rclone(
        remote: String = "pcloud",
        path: String = "Backups/chiro",
    ) = BackupTarget("rclone", TargetKind.RCLONE, remote = remote, path = path)

    private fun config(
        target: BackupTarget,
        with: Map<String, String> = env,
    ) = BackupConfig.of(target, BackupSchedule(), vault, with)

    @Test
    fun `the repository is rclone's remote and folder, and the fields say what does not fit`() {
        assertEquals("rclone:pcloud:Backups/chiro", rclone().normalized().repository)
        assertEquals("rclone:pcloud:Backups/chiro", rclone(" PCloud: ", " Backups/chiro/ ").normalized().repository)
        // An sftp remote reads a path without / from the home folder: the / stays.
        assertEquals("rclone:nas:/srv/backups/chiro", rclone("nas", "/srv/backups/chiro/").normalized().repository)
        assertEquals("pcloud (rclone)", rclone().normalized().label)
        assertTrue(rclone().problems().isEmpty())
        assertContains(rclone("").problems().single(), "pick the rclone remote")
        assertContains(rclone("my-cloud").problems().single(), "letters, digits and _")
        assertContains(rclone(path = " / ").problems().single(), "give the folder")
        assertContains(rclone(path = "Backups/../elsewhere").problems().single(), "without . or ..")
        // An old rclone: address was never offered, and still is not taken over.
        assertNull(BackupTarget.fromAddress("rclone:pcloud:chiro", enabled = true))
    }

    @Test
    fun `the remotes are what the environment defines, their values never shown`() {
        val remotes = Rclone.remotes(env)
        assertEquals(
            listOf("drive", "pcloud"),
            remotes.map {
                it.name
            },
            "HASH_TYPE is drive's option; a blank type defines none",
        )
        val pcloud = remotes.single { it.name == "pcloud" }
        assertEquals("pcloud", pcloud.type)
        assertEquals(setOf("RCLONE_CONFIG_PCLOUD_TOKEN", "RCLONE_CONFIG_PCLOUD_HOSTNAME"), pcloud.options.keys)
        assertTrue(pcloud.problems.isEmpty())
        assertFalse(access in pcloud.toString() || "eapi" in pcloud.toString())
        assertEquals(
            setOf("RCLONE_CONFIG_DRIVE_TOKEN", "RCLONE_CONFIG_DRIVE_HASH_TYPE"),
            remotes.single { it.name == "drive" }.options.keys,
        )
        // What no run gets, for the warning at start.
        assertEquals(
            listOf(
                "RCLONE_BWLIMIT",
                "RCLONE_CONFIG",
                "RCLONE_CONFIG_PASS",
                "RCLONE_PCLOUD_HOSTNAME",
            ),
            Rclone.ignored(env),
            "a blank one is as good as unset",
        )
    }

    @Test
    fun `a token rclone cannot read is a problem that never holds it`() {
        assertNull(Rclone.tokenProblem("RCLONE_CONFIG_PCLOUD_TOKEN", token))
        val plain = "just-the-access-token-" + UUID.randomUUID()
        for (bad in listOf(plain, "'$token'", """{"token_type":"bearer"}""")) {
            val problem = assertNotNull(Rclone.tokenProblem("RCLONE_CONFIG_PCLOUD_TOKEN", bad))
            assertContains(problem, "rclone authorize")
            assertFalse(plain in problem || access in problem)
        }
        val broken = config(rclone(), env + ("RCLONE_CONFIG_PCLOUD_TOKEN" to plain))
        assertContains(broken.problem!!, "RCLONE_CONFIG_PCLOUD_TOKEN is not the token")
        assertFalse(plain in broken.problem!!)
        assertEquals(listOf(access), Rclone.tokenParts(token))
    }

    @Test
    fun `a target gets its remote's variables, rclone's config in memory, and a missing remote stops it`() {
        val config = config(rclone())
        assertNull(config.problem)
        assertEquals("rclone:pcloud:Backups/chiro", config.repository)
        assertTrue(config.remote && config.unencryptedRemote, "no password: the warning")
        assertEquals(setOf("RCLONE_CONFIG_PCLOUD_TOKEN"), config.credentials.keys)
        // pCloud's host is no secret: a setting, so what rclone says about it stays readable.
        assertEquals(
            mapOf(
                "RCLONE_CONFIG" to "/dev/null",
                "RCLONE_CONFIG_PCLOUD_TYPE" to "pcloud",
                "RCLONE_CONFIG_PCLOUD_HOSTNAME" to "eapi.pcloud.com",
            ),
            config.settings,
        )
        assertFalse(access in config.toString())
        // A pCloud remote without its token: the sentence names it; the host is for the EU only.
        val noToken = config(rclone(), env - "RCLONE_CONFIG_PCLOUD_TOKEN")
        assertContains(noToken.problem!!, "set RCLONE_CONFIG_PCLOUD_TOKEN on the Backups page")
        assertNull(config(rclone(), env - "RCLONE_CONFIG_PCLOUD_HOSTNAME").problem)
        val missing = config(rclone("gdrive"))
        assertContains(missing.problem!!, "define the rclone remote gdrive")
        assertContains(missing.problem!!, "RCLONE_CONFIG_GDRIVE_TYPE")
        assertTrue(missing.credentials.isEmpty())
    }

    @Test
    fun `each run gets only its own target's variables, and rclone only its remote's`() {
        val pcloud = Restic(config(rclone())).environment(env)
        assertEquals("rclone:pcloud:Backups/chiro", pcloud["RESTIC_REPOSITORY"])
        assertEquals(token, pcloud["RCLONE_CONFIG_PCLOUD_TOKEN"])
        assertEquals("eapi.pcloud.com", pcloud["RCLONE_CONFIG_PCLOUD_HOSTNAME"])
        assertEquals("pcloud", pcloud["RCLONE_CONFIG_PCLOUD_TYPE"])
        assertEquals("/dev/null", pcloud["RCLONE_CONFIG"], "rclone's config in memory: nothing read or written")
        assertEquals(
            setOf(
                "RCLONE_CONFIG",
                "RCLONE_CONFIG_PCLOUD_TYPE",
                "RCLONE_CONFIG_PCLOUD_TOKEN",
                "RCLONE_CONFIG_PCLOUD_HOSTNAME",
            ),
            pcloud.keys.filter { it.startsWith("RCLONE_") }.toSet(),
            "not the other remote's, not rclone's flags, not the config's password",
        )
        assertEquals("/usr/local/bin:/usr/bin:/bin", pcloud["PATH"])
        for (name in listOf(
            "AWS_ACCESS_KEY_ID",
            "AWS_SECRET_ACCESS_KEY",
            "RESTIC_REST_PASSWORD",
            "CHIRO_SECRETS_KEY",
            "B2_ACCOUNT_KEY",
            // An AI provider's key is no business of a backup tool.
            "CHIRO_AI_ROUTER_KEY",
            "CHIRO_AI_LM_STUDIO_KEY_FILE",
        )) {
            assertFalse(name in pcloud, name)
        }

        val drive = Restic(config(rclone("drive"))).environment(env)
        assertEquals(env["RCLONE_CONFIG_DRIVE_TOKEN"], drive["RCLONE_CONFIG_DRIVE_TOKEN"])
        assertFalse(drive.keys.any { it.startsWith("RCLONE_CONFIG_PCLOUD_") })

        val s3 = Restic(config(BackupTarget("s3", TargetKind.S3, bucket = "chiro-backups"))).environment(env)
        assertEquals(env["AWS_SECRET_ACCESS_KEY"], s3["AWS_SECRET_ACCESS_KEY"])
        assertTrue(s3.keys.none { it.startsWith("RCLONE_") }, "no rclone variable reaches another target's run")
        assertTrue(s3.keys.none { it.startsWith("B2_") }, "B2's own keys are no longer read")

        val folder =
            Restic(config(BackupTarget("folder", TargetKind.FOLDER, folder = temp.resolve("repo").toString())))
                .environment(env)
        assertTrue(
            folder.keys.none { it.startsWith("RCLONE_") || it.startsWith("AWS_") || it.startsWith("RESTIC_REST_") },
        )
        // restic's version needs no repository, and gets no target's variables.
        assertTrue(Restic(config(rclone())).environment(env, repository = false).keys.none { it.startsWith("RCLONE_") })
    }

    @Test
    fun `what restic says never carries the token, nor its access token alone`() {
        val restic = Restic(config(rclone()))
        val said = restic.scrub("rclone: GET https://eapi.example/listfolder?access_token=$access failed; token $token")
        assertFalse(access in said)
        assertContains(said, "access_token=***")
    }

    @Test
    fun `rclone targets differ by remote, each confirmed, pushed and audited`() {
        val sample = temp.resolve("sample")
        Path.of(System.getProperty("chiro.sampleVault") ?: "../sample-vault").toFile().copyRecursively(sample.toFile())
        val service = VaultService(sample, embedder = null).also { it.sync() }
        val pushes = mutableListOf<String>()
        val notifier =
            object : Notifier {
                override fun approvalWaiting(
                    request: ApprovalRequest,
                    link: String,
                ) = Unit

                override fun notice(
                    title: String,
                    message: String,
                    urgent: Boolean,
                ) {
                    pushes += message
                }
            }
        val warnings = mutableListOf<String>()
        val store = BackupSettingsStore(temp.resolve("data/settings.json"))
        // At start, the RCLONE_ variables no run gets are named; started with no target, nothing runs.
        BackupControl(
            service,
            store,
            notifier,
            env = { Environment.of(env) },
            warn = { warnings += it },
        ).start().close()
        assertTrue(warnings.any { it.startsWith("RCLONE_BWLIMIT is not passed to rclone") })
        assertTrue(warnings.none { "PCLOUD_TOKEN" in it })
        assertTrue(warnings.any { it.startsWith("B2_ACCOUNT_KEY is no longer read: add Backblaze B2 as an S3 target") })
        // Not started from here on: no schedule runs restic against the invented account.
        val control = BackupControl(service, store, notifier, env = { Environment.of(env) })
        assertEquals(listOf("drive", "pcloud"), control.remotes().map { it.name })

        // A remote the environment does not define: refused, the sentence says what to set.
        assertFailsWith<IllegalArgumentException> {
            control.add(rclone("gdrive"), confirm = true)
        }.also { assertContains(it.message!!, "RCLONE_CONFIG_GDRIVE_TYPE") }
        assertFailsWith<ConfirmNeeded> { control.add(rclone()) }
        assertEquals("rclone", control.add(rclone(), confirm = true).id)
        assertContains(pushes.single(), "now also go to rclone:pcloud:Backups/chiro")
        // The same remote again: refused; another remote: a second rclone target.
        assertFailsWith<IllegalArgumentException> {
            control.add(rclone(path = "Elsewhere"), confirm = true)
        }.also { assertContains(it.message!!, "rclone remote pcloud already") }
        assertEquals("rclone-2", control.add(rclone("drive"), confirm = true).id)
        assertFailsWith<IllegalArgumentException> { control.change("rclone-2", rclone()) }
        // Another folder in the remote is another address: confirmed and pushed.
        assertFailsWith<ConfirmNeeded> { control.change("rclone", rclone(path = "Backups/vault")) }
        control.change("rclone", rclone(path = "Backups/vault"), confirm = true)
        assertContains(pushes.last(), "instead of rclone:pcloud:Backups/chiro")

        assertFalse(access in store.file.readText(), "no token in the settings file")
        assertEquals(
            listOf("added", "added", "changed"),
            service
                .audit()!!
                .read()
                .filter { it.tool == "backup_target" }
                .map { it.decision },
        )
        control.close()
    }

    @Test
    fun `restic backs up through rclone, its remote defined in the environment alone`() {
        val restic = BackupConfig(repository = "").let(::Restic)
        assumeTrue(restic.version() != null, "restic is not installed")
        assumeTrue(
            runCatching { ProcessBuilder("rclone", "version").start().waitFor() == 0 }.getOrDefault(false),
            "rclone is not installed",
        )
        vault.resolve("letter.txt").writeText("Dear customer, …")
        val remote = temp.resolve("remote")
        // rclone's local backend stands in for a cloud: the same environment, without an account.
        val local = System.getenv() + ("RCLONE_CONFIG_VAULTCOPY_TYPE" to "local")
        val config =
            BackupConfig
                .of(rclone("vaultcopy", remote.toString()), BackupSchedule(), vault, local)
                .copy(cacheDir = temp.resolve("cache"))
        assertNull(config.problem)
        val through = Restic(config)
        assertFalse(through.exists())
        through.init()
        assertTrue(remote.resolve("config").exists(), "the repository lies in the remote")
        val excludes = temp.resolve("excludes").also { it.writeText("") }
        assertNotNull(through.backup(vault, excludes).snapshotId)
        assertEquals(1, through.snapshots().size)
    }
}
