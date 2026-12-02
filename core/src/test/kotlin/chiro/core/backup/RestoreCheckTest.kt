package chiro.core.backup

import chiro.core.approval.ApprovalRequest
import chiro.core.approval.Notifier
import chiro.core.service.VaultService
import org.junit.jupiter.api.Assumptions.assumeTrue
import java.nio.file.Files
import java.nio.file.Path
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.util.UUID
import kotlin.io.path.createDirectories
import kotlin.io.path.createTempDirectory
import kotlin.io.path.exists
import kotlin.io.path.isRegularFile
import kotlin.io.path.listDirectoryEntries
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Test restores and repository checks, with the real restic; skipped where it is missing. */
class RestoreCheckTest {
    private val sample = Path.of(System.getProperty("chiro.sampleVault") ?: "../sample-vault")
    private val temp: Path = createTempDirectory("chiro-restore-check")
    private val vault: Path = temp.resolve("vault").also { sample.toFile().copyRecursively(it.toFile()) }
    private val repo: Path = temp.resolve("repo")
    private val service = VaultService(vault, embedder = null).also { it.sync() }
    private val config =
        BackupConfig(
            repository = repo.toString(),
            password = Secret(UUID.randomUUID().toString()),
            zone = ZoneId.of("Europe/Berlin"),
            cacheDir = temp.resolve("cache").createDirectories(),
            restoreDir = temp.resolve("restore-check"),
        )
    private val pushes = mutableListOf<String>()
    private val notifier =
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
                pushes += title
            }
        }

    @AfterTest
    fun cleanUp() {
        temp.toFile().deleteRecursively()
    }

    private val warnings = mutableListOf<String>()

    private fun backedUp(before: () -> Unit = {}): Backups {
        assumeTrue(Restic(config).version() != null, "restic is not installed")
        return Backups(service, config, notifier, warn = { warnings += it }).also {
            it.init()
            before()
            it.backup()
            assertNotNull(it.record().lastSnapshot)
        }
    }

    @Test
    fun `a test restore compares every document with its notes file, and leaves nothing behind`() {
        val backups = backedUp()
        backups.restoreCheck()
        val restore = assertNotNull(backups.record().restore)
        assertTrue(restore.passed, restore.toString())
        assertNull(restore.error)
        assertTrue(restore.documents > 50, "documents: ${restore.documents}")
        assertEquals(0, restore.damagedCount)
        assertEquals(0, restore.unsettled)
        assertTrue(restore.files > restore.documents)
        assertEquals(listOf<Path>(), config.restoreDir.listDirectoryEntries(), "the restore is removed")
        val audit = service.audit()!!.read().single { it.tool == "restore_check" }
        assertEquals("passed", audit.decision)
        assertEquals(restore.snapshot, audit.snapshot)
        assertTrue(pushes.isEmpty())
        assertEquals("ok", backups.status())
    }

    @Test
    fun `a vault file that disagrees with its notes file is the vault's business, not damage`() {
        val doc = service.snapshot!!.documents.first { it.notesPath != it.path && it.path.startsWith("10-19") }
        // Edited outside chiro before the backup, and not yet seen by a sync (which would accept the
        // edit): the backup holds it faithfully.
        val backups = backedUp { Files.write(vault.resolve(doc.path), byteArrayOf(1, 2, 3)) }
        backups.restoreCheck()
        val restore = backups.record().restore!!
        assertTrue(restore.passed, restore.toString())
        assertEquals(1, restore.unsettled)
        // Changed again after it: the restore no longer matches anything it should.
        Files.write(vault.resolve(doc.path), byteArrayOf(4, 5, 6))
        backups.restoreCheck()
        val damaged = backups.record().restore!!
        assertFalse(damaged.passed)
        assertEquals(listOf(doc.path), damaged.damaged)
        assertEquals("failed: the test restore found problems", backups.status())
        assertEquals(listOf("chiro: test restore from $repo failed"), pushes)
    }

    @Test
    fun `a damaged repository fails the restore and restic's check, and says so once`() {
        val backups = backedUp()
        val packs =
            Files.walk(repo.resolve("data")).use { s -> s.filter { it.isRegularFile() }.toList() }
        assertTrue(packs.isNotEmpty())
        for (pack in packs) {
            val bytes = Files.readAllBytes(pack)
            bytes[bytes.size / 2] = (bytes[bytes.size / 2].toInt() xor 0xFF).toByte()
            pack.toFile().setWritable(true)
            Files.write(pack, bytes)
        }
        backups.restoreCheck()
        val restore = backups.record().restore!!
        assertFalse(restore.passed)
        assertNotNull(restore.error, restore.toString())
        assertEquals(listOf<Path>(), config.restoreDir.listDirectoryEntries())
        assertNotNull(Restic(config).check("1/1"))
        backups.restoreCheck()
        assertEquals(listOf("chiro: test restore from $repo failed"), pushes, "pushed once")
    }

    @Test
    fun `the checks come after the first snapshot, then every 30 and 7 days, a day after one that could not be made`() {
        val clock = MutableClock(Instant.parse("2026-12-02T02:30:00Z"))
        val backups = Backups(service, config, notifier, clock)
        assertNull(backups.restoreDue(BackupRecord()))
        val snapshot = BackupRecord(lastSnapshot = SnapshotRecord("abc", "2026-12-02T02:00:00Z"))
        assertEquals(Instant.EPOCH, backups.restoreDue(snapshot))
        assertEquals(Instant.EPOCH, backups.checkDue(snapshot))
        val passed = snapshot.copy(restore = RestoreRecord("2026-12-02T02:10:00Z", "abc", passed = true, documents = 5))
        assertEquals(Instant.parse("2027-01-01T02:10:00Z"), backups.restoreDue(passed))
        val couldNot =
            snapshot.copy(
                restore = RestoreRecord("2026-12-02T02:10:00Z", "abc", passed = false, error = "away"),
            )
        assertEquals(Instant.parse("2026-12-03T02:10:00Z"), backups.restoreDue(couldNot))
        val checked = snapshot.copy(check = CheckRecord("2026-12-02T02:20:00Z", true, "1/12"))
        assertEquals(Instant.parse("2026-12-09T02:20:00Z"), backups.checkDue(checked))
        val off = Backups(service, config.copy(restoreEvery = null, checkEvery = null), notifier, clock)
        assertNull(off.restoreDue(snapshot))
        assertNull(off.checkDue(snapshot))
    }

    @Test
    fun `the schedule runs the first test restore right after the first snapshot`() {
        assumeTrue(Restic(config).version() != null, "restic is not installed")
        val backups = Backups(service, config, notifier, warn = { warnings += it })
        backups.init()
        backups.look()
        val record = backups.record()
        assertNotNull(record.lastSnapshot)
        assertTrue(record.restore?.passed == true, "${record.restore} $warnings")
        assertTrue(record.check?.passed == true, record.check.toString())
        assertFalse(config.restoreDir.resolve("run").exists())
    }

    private class MutableClock(
        var now: Instant,
    ) : Clock() {
        override fun getZone(): ZoneId = ZoneId.of("UTC")

        override fun withZone(zone: ZoneId?): Clock = this

        override fun instant(): Instant = now

        @Suppress("unused")
        fun advance(d: Duration) {
            now = now.plus(d)
        }
    }
}
