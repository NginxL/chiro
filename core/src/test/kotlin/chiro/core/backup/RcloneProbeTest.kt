package chiro.core.backup

import chiro.core.service.VaultService
import org.junit.jupiter.api.Assumptions.assumeTrue
import java.nio.file.Path
import java.time.Duration
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.io.path.createDirectories
import kotlin.io.path.createTempDirectory
import kotlin.io.path.exists
import kotlin.io.path.readLines
import kotlin.io.path.readText
import kotlin.io.path.setPosixFilePermissions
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

/**
 * rclone's quick look at an rclone target's remote before restic: rclone's own words,
 * scrubbed, with a hint for a cause chiro knows, instead of restic retrying until its time is up.
 * A stand-in rclone, a shell script, plays the remote; the real one where it is installed.
 */
class RcloneProbeTest {
    private val temp: Path = createTempDirectory("chiro-rclone-probe")
    private val vault: Path = temp.resolve("vault").createDirectories()

    @AfterTest
    fun cleanUp() {
        temp.toFile().deleteRecursively()
    }

    /** An OAuth token as rclone authorize prints it; invented. */
    private val access = "atok-" + UUID.randomUUID().toString()
    private val token = """{"access_token":"$access","token_type":"bearer","expiry":"0001-01-01T00:00:00Z"}"""

    private val env =
        mapOf(
            "RCLONE_CONFIG_PCLOUD_TYPE" to "pcloud",
            "RCLONE_CONFIG_PCLOUD_TOKEN" to token,
            "RCLONE_CONFIG_PCLOUD_HOSTNAME" to "eapi.pcloud.com",
        )

    private val target = BackupTarget("rclone", TargetKind.RCLONE, remote = "pcloud", path = "Backups/chiro")

    private fun shell() = assumeTrue(Path.of("/bin/sh").exists(), "no /bin/sh")

    /**
     * A stand-in for rclone: it notes its arguments and its environment, prints [stderr] and ends
     * with [exit], after [sleep] seconds.
     */
    private fun fake(
        stderr: String,
        exit: Int,
        sleep: Int = 0,
    ): Path {
        val script = temp.resolve("rclone-${UUID.randomUUID()}")
        val notes = temp.resolve("notes").createDirectories()
        val says = temp.resolve("says-${UUID.randomUUID()}").also { it.writeText(stderr + "\n") }
        script.writeText(
            """
            |#!/bin/sh
            |echo "${'$'}@" >> "$notes/args"
            |env > "$notes/env"
            |sleep $sleep
            |cat "$says" >&2
            |exit $exit
            |
            """.trimMargin(),
        )
        script.setPosixFilePermissions(
            java.nio.file.attribute.PosixFilePermissions
                .fromString("rwx------"),
        )
        return script
    }

    private fun config(rclone: Path) =
        BackupConfig.of(target, BackupSchedule(), vault, env).copy(rclone = rclone.toString())

    @Test
    fun `a remote that refuses rclone fails at once, in rclone's words, scrubbed, with a hint`() {
        shell()
        val said =
            "2026/12/01 17:40:00 ERROR : : error listing: couldn't list files: pcloud error: Invalid 'access_token' " +
                "provided. (2094) at https://eapi.pcloud.com/listfolder?access_token=$access"
        val rclone = fake(said, exit = 1)
        val e = assertFailsWith<ResticException> { Restic(config(rclone)).probe() }
        assertEquals(BackupFailure.REMOTE, e.failure)
        assertContains(e.detail, "pcloud error: Invalid 'access_token' provided")
        assertFalse(e.detail.startsWith("2026/"), "rclone's time stamp goes")
        assertFalse(access in e.detail || access in e.message!!, "the access token is blanked")
        assertContains(e.detail, "eapi.pcloud.com", message = "the host is no secret, so it stays to be seen")
        val hint = assertNotNull(e.hint)
        assertContains(hint, "RCLONE_CONFIG_PCLOUD_HOSTNAME=eapi.pcloud.com")
        assertContains(hint, "e.pcloud.com is the EU, my.pcloud.com the US")
        assertFalse(access in hint)

        // rclone got one try, short timeouts, the target's folder, and the environment a run gets.
        val args = temp.resolve("notes/args").readText()
        assertContains(args, "lsjson --max-depth 1 --retries 1 --low-level-retries 1")
        assertContains(args, "pcloud:Backups/chiro")
        assertFalse(access in args, "never on the command line")
        val seen = temp.resolve("notes/env").readLines().associate { it.substringBefore('=') to it.substringAfter('=') }
        assertEquals("/dev/null", seen["RCLONE_CONFIG"])
        assertEquals("pcloud", seen["RCLONE_CONFIG_PCLOUD_TYPE"])
        assertEquals("eapi.pcloud.com", seen["RCLONE_CONFIG_PCLOUD_HOSTNAME"])
        assertEquals(token, seen["RCLONE_CONFIG_PCLOUD_TOKEN"])
    }

    @Test
    fun `a folder that is not there yet is fine, and so is any other target`() {
        shell()
        Restic(config(fake("ERROR : : error listing: directory not found", exit = 3))).probe()
        Restic(config(fake("", exit = 0))).probe()
        // A folder target: nothing to look at, and no rclone is started.
        val folder = BackupTarget("folder", TargetKind.FOLDER, folder = temp.resolve("repo").toString())
        Restic(BackupConfig.of(folder, BackupSchedule(), vault, env).copy(rclone = "/no/such/rclone")).probe()
    }

    @Test
    fun `no rclone, or no answer in time, says so`() {
        shell()
        val none = assertFailsWith<ResticException> { Restic(config(temp.resolve("no-rclone"))).probe() }
        assertEquals(BackupFailure.NO_RCLONE, none.failure)
        val slow =
            assertFailsWith<ResticException> {
                Restic(
                    config(fake("", exit = 0, sleep = 5)),
                ).probe(Duration.ofSeconds(1))
            }
        assertEquals(BackupFailure.REMOTE, slow.failure)
        assertContains(slow.detail, "no answer from the remote in 1 s")
    }

    @Test
    fun `hints for the causes chiro knows`() {
        val pcloud =
            assertNotNull(Rclone.hint("pcloud", "pcloud", "pcloud error: Invalid 'access_token' provided. (2094)"))
        assertContains(pcloud, "one in the US region needs it unset")
        assertNull(Rclone.hint("drive", "drive", "Invalid 'access_token' provided"), "pCloud's words, only for pCloud")
        assertContains(
            Rclone.hint("nas", "nosuch", "didn't find backend called \"nosuch\"")!!,
            "RCLONE_CONFIG_NAS_TYPE",
        )
        assertContains(
            Rclone.hint("drive", "drive", "couldn't fetch token: invalid_grant")!!,
            "rclone authorize \"drive\"",
        )
        assertNull(Rclone.hint("pcloud", "pcloud", "connection reset by peer"))
        assertEquals("pcloud" to "Backups/chiro", Rclone.place("rclone:pcloud:Backups/chiro"))
        assertEquals("nas" to "/srv/chiro", Rclone.place("rclone:nas:/srv/chiro"))
        assertNull(Rclone.place("/backup/chiro"))
        // The page's help for the host says how to tell the region.
        val host = Rclone.KNOWN.getValue("pcloud").single { it.option == "HOSTNAME" }
        assertContains(host.help, "unset for the US region")
        assertContains(host.help, "my.pcloud.com")
    }

    @Test
    fun `two looks at once share one rclone run, and a run records rclone's words and the hint`() {
        shell()
        val sample = temp.resolve("sample")
        Path.of(System.getProperty("chiro.sampleVault") ?: "../sample-vault").toFile().copyRecursively(sample.toFile())
        val service = VaultService(sample, embedder = null).also { it.sync() }
        val rclone = fake("pcloud error: Invalid 'access_token' provided. (2094)", exit = 1, sleep = 1)
        val config = BackupConfig.of(target, BackupSchedule(), sample, env).copy(rclone = rclone.toString())
        val records = BackupRecords(temp.resolve("data/backup.json"))
        val backups = Backups(service, config, records = records)
        val pool = Executors.newFixedThreadPool(2)
        val answers =
            List(2) {
                pool.submit<ResticException?> { assertFailsWith<ResticException> { backups.reachable() } }
            }.map { it.get() }
        pool.shutdown()
        pool.awaitTermination(10, TimeUnit.SECONDS)
        for (e in answers) {
            assertEquals(BackupFailure.REMOTE, e!!.failure)
            assertNotNull(e.hint)
        }
        assertEquals(1, temp.resolve("notes/args").readLines().size, "two askers at once share one look")

        backups.backup()
        val failure = assertNotNull(backups.record().failure)
        assertEquals("REMOTE", failure.kind)
        assertContains(failure.detail, "Invalid 'access_token'")
        assertContains(failure.hint!!, "RCLONE_CONFIG_PCLOUD_HOSTNAME")
        assertFalse(access in temp.resolve("data/backup.json").readText(), "no token in backup.json")
        backups.close()
    }

    @Test
    fun `the real rclone - a type it does not know fails at once with a hint, a folder not yet made is fine`() {
        assumeTrue(
            runCatching { ProcessBuilder("rclone", "version").start().waitFor() == 0 }.getOrDefault(false),
            "rclone is not installed",
        )
        val broken = BackupTarget("rclone", TargetKind.RCLONE, remote = "broken", path = "chiro")
        val config =
            BackupConfig.of(
                broken,
                BackupSchedule(),
                vault,
                mapOf(
                    "RCLONE_CONFIG_BROKEN_TYPE" to "nosuchbackend",
                ),
            )
        val started = System.nanoTime()
        val e = assertFailsWith<ResticException> { Restic(config).probe() }
        assertTrue(
            System.nanoTime() - started < Duration.ofSeconds(30).toNanos(),
            "at once, not after restic's retries",
        )
        assertEquals(BackupFailure.REMOTE, e.failure)
        assertContains(e.hint!!, "RCLONE_CONFIG_BROKEN_TYPE")

        val local =
            BackupTarget("rclone", TargetKind.RCLONE, remote = "copy", path = temp.resolve("not-yet").toString())
        Restic(BackupConfig.of(local, BackupSchedule(), vault, mapOf("RCLONE_CONFIG_COPY_TYPE" to "local"))).probe()
    }
}
