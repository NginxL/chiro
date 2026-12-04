package chiro.core.backup

import java.nio.file.Path
import java.time.Duration
import java.time.LocalTime
import java.util.UUID
import kotlin.io.path.createDirectories
import kotlin.io.path.createTempDirectory
import kotlin.io.path.writeText
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Backups to a target as the page sets it, and the environment's secrets. */
class BackupConfigTest {
    private val temp: Path = createTempDirectory("chiro-backup-config")
    private val vault: Path = temp.resolve("vault").createDirectories()
    private val repo = temp.resolve("repo").toString()

    @AfterTest
    fun cleanUp() {
        temp.toFile().deleteRecursively()
    }

    private fun folder(path: String = repo) = BackupTarget("folder", TargetKind.FOLDER, folder = path)

    private fun rest(url: String = "https://nas.example:8000/chiro") = BackupTarget("rest", TargetKind.REST, url = url)

    private fun config(
        target: BackupTarget = folder(),
        env: Map<String, String> = emptyMap(),
        schedule: BackupSchedule = BackupSchedule(),
    ) = BackupConfig.of(target, schedule, vault, env)

    @Test
    fun `defaults - daily at three, keeping a week, five weeks, a year and five years, no password`() {
        val config = config()
        assertNull(config.problem)
        assertEquals(listOf(LocalTime.of(3, 0)), config.times)
        assertEquals(BackupConfig.Keep(7, 5, 12, 5), config.keep)
        assertEquals("chiro", config.host)
        assertNull(config.password)
        assertTrue(config.credentials.isEmpty())
        assertEquals(Duration.ofHours(36), config.overdueAfter)
        val twice = config(schedule = BackupSchedule(times = listOf("15:30", "3:00")))
        // The longer gap, 12:30 from 03:00 to 15:30, plus 12 hours.
        assertEquals(Duration.ofMinutes(24 * 60 + 30), twice.overdueAfter)
    }

    @Test
    fun `the backup variables are no longer read, and are named at start`() {
        val env =
            mapOf(
                "CHIRO_BACKUP_REPOSITORY" to "/elsewhere",
                "CHIRO_BACKUP_AT" to "05:00",
                "CHIRO_RESTIC" to "restic",
                "AWS_DEFAULT_REGION" to "eu-central-1",
            )
        // The region is a field of an S3 target now.
        assertEquals(
            listOf("CHIRO_BACKUP_REPOSITORY", "CHIRO_BACKUP_AT", "AWS_DEFAULT_REGION"),
            BackupConfig.stale(env),
        )
        val config = config(env = env)
        assertEquals(repo, config.repository)
        assertEquals(listOf(LocalTime.of(3, 0)), config.times)
    }

    @Test
    fun `a secret is read as NAME or NAME_FILE, never both, never from the vault, never blank`() {
        val value = UUID.randomUUID().toString()
        val file = temp.resolve("pw").also { it.writeText("$value\n") }

        fun read(env: Map<String, String>) = BackupConfig.secrets(vault, env).associateBy { it.name }

        val plain = read(mapOf("CHIRO_BACKUP_PASSWORD" to value)).getValue("CHIRO_BACKUP_PASSWORD")
        assertEquals(value, plain.secret?.value)
        assertEquals("CHIRO_BACKUP_PASSWORD", plain.via)
        val fromFile = read(mapOf("CHIRO_BACKUP_PASSWORD_FILE" to file.toString())).getValue("CHIRO_BACKUP_PASSWORD")
        assertEquals(value, fromFile.secret?.value, "the line break dropped")
        assertEquals("CHIRO_BACKUP_PASSWORD_FILE", fromFile.via)
        val both =
            read(
                mapOf("AWS_SECRET_ACCESS_KEY" to value, "AWS_SECRET_ACCESS_KEY_FILE" to file.toString()),
            ).getValue("AWS_SECRET_ACCESS_KEY")
        assertNull(both.secret)
        assertContains(both.problem!!, "neither is used")
        val blank = read(mapOf("AWS_SECRET_ACCESS_KEY" to "  ")).getValue("AWS_SECRET_ACCESS_KEY")
        assertNull(blank.secret, "blank is unset")
        assertNull(blank.problem)
        assertNull(blank.via)
        assertContains(
            read(
                mapOf("AWS_SECRET_ACCESS_KEY_FILE" to temp.resolve("missing").toString()),
            ).getValue("AWS_SECRET_ACCESS_KEY").problem!!,
            "cannot be read",
        )
        val empty = temp.resolve("e").also { it.writeText("\n") }
        assertContains(
            read(mapOf("AWS_SECRET_ACCESS_KEY_FILE" to empty.toString())).getValue("AWS_SECRET_ACCESS_KEY").problem!!,
            "empty",
        )
        val inside = vault.resolve("pw").also { it.writeText(value) }
        val inVault = read(mapOf("AWS_SECRET_ACCESS_KEY_FILE" to inside.toString())).getValue("AWS_SECRET_ACCESS_KEY")
        assertNull(inVault.secret)
        assertContains(inVault.problem!!, "inside the vault")
        // The region is no secret and no variable any more: a field of the S3 target.
        assertFalse("AWS_DEFAULT_REGION" in read(emptyMap()))
        // A secret never prints, nor does a problem show what is in the file.
        assertEquals("***", Secret(value).toString())
        assertFalse(
            read(mapOf("AWS_SECRET_ACCESS_KEY" to value, "AWS_SECRET_ACCESS_KEY_FILE" to file.toString())).values.any {
                value in
                    "$it"
            },
        )
    }

    @Test
    fun `a target gets the password and its own kind's credentials only, never in text, a missing one stops it`() {
        val password = UUID.randomUUID().toString()
        val key = UUID.randomUUID().toString()
        val env =
            mapOf(
                "CHIRO_BACKUP_PASSWORD" to password,
                "RESTIC_REST_PASSWORD" to key,
                "RESTIC_REST_USERNAME" to "chiro",
                "AWS_ACCESS_KEY_ID" to "",
                "B2_ACCOUNT_ID" to "b2-id",
                "B2_ACCOUNT_KEY" to UUID.randomUUID().toString(),
            )
        val config = config(rest(), env)
        assertNull(config.problem)
        assertEquals(password, config.password?.value)
        assertEquals(setOf("RESTIC_REST_PASSWORD", "RESTIC_REST_USERNAME"), config.credentials.keys, "not B2's")
        assertFalse(password in config.toString() || key in config.toString())
        assertTrue(config(env = env).credentials.isEmpty(), "a folder needs none")
        assertEquals(password, config(env = env).password?.value, "one password for every target")
        val clash =
            config(rest(), mapOf("RESTIC_REST_PASSWORD" to key, "RESTIC_REST_PASSWORD_FILE" to "/run/secrets/x"))
        assertContains(clash.problem!!, "RESTIC_REST_PASSWORD")
        assertFalse("RESTIC_REST_PASSWORD" in clash.credentials)
        // S3 without its keys: the sentence names both, and the blank one counts as missing.
        val s3 = BackupTarget("s3", TargetKind.S3, bucket = "chiro-backups", region = "eu-central-1")
        val missing = config(s3, env).problem!!
        assertContains(missing, "AWS_ACCESS_KEY_ID and AWS_SECRET_ACCESS_KEY")
        assertContains(missing, "on the Backups page")
        // The region goes to restic as a setting, not as a secret.
        val keys = env + mapOf("AWS_ACCESS_KEY_ID" to "id", "AWS_SECRET_ACCESS_KEY" to key)
        assertEquals(mapOf("AWS_DEFAULT_REGION" to "eu-central-1"), config(s3, keys).settings)
        assertEquals("s3:s3.amazonaws.com/chiro-backups", config(s3, keys).repository)
        assertEquals("S3", config(s3, keys).label)
    }

    @Test
    fun `a repository inside the vault, relative, or with an account in its address is refused`() {
        assertContains(config(folder(vault.resolve("restic").toString())).problem!!, "inside the vault")
        assertContains(config(folder("backup")).problem!!, "full path")
        for (url in listOf(
            "https://chiro:${UUID.randomUUID()}@nas.example:8000/chiro",
            "https://chiro@nas.example/chiro",
        )) {
            assertContains(config(rest(url)).problem!!, "holds an account")
        }
        val account = mapOf("RESTIC_REST_USERNAME" to "chiro", "RESTIC_REST_PASSWORD" to "secret-ish")
        assertNull(config(rest(), account).problem)
        assertContains(config(rest("nas.example:8000")).problem!!, "https://")
        assertContains(
            config(BackupTarget("sftp", TargetKind.SFTP)).problem!!,
            "needs ssh",
        )
    }

    @Test
    fun `a URL's password never shows`() {
        assertEquals(
            "rest:https://chiro:***@nas.example:8000/chiro",
            BackupConfig.display("rest:https://chiro:${java.util.UUID.randomUUID()}@nas.example:8000/chiro"),
        )
        // A raw @ in the password: restic (Go's url.Parse) takes the userinfo up to the last @.
        assertEquals(
            "rest:https://chiro:***@nas.example/chiro",
            BackupConfig.display("rest:https://chiro:p@ss@nas.example/chiro"),
        )
        assertEquals("rest:https://chiro:***@nas.example", BackupConfig.display("rest:https://chiro:p@s:s@nas.example"))
        assertEquals(
            "rest:https://me@home:***@nas.example/",
            BackupConfig.display("rest:https://me@home:pw@nas.example/"),
        )
        // No password: the port and the path stay, an @ in the path too.
        assertEquals(
            "rest:https://chiro@nas.example:8000/a@b",
            BackupConfig.display("rest:https://chiro@nas.example:8000/a@b"),
        )
        assertEquals("rest:https://nas.example:8000/chiro", BackupConfig.display("rest:https://nas.example:8000/chiro"))
        assertEquals("sftp:backup@nas:/chiro", BackupConfig.display("sftp:backup@nas:/chiro"))
        assertEquals("/mnt/backup/chiro", BackupConfig.display("/mnt/backup/chiro"))
    }
}
