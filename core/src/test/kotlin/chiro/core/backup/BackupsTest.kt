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
import java.time.LocalTime
import java.time.ZoneId
import java.util.UUID
import kotlin.io.path.createDirectories
import kotlin.io.path.createTempDirectory
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Backups with the real restic, into a repository in a temp folder; skipped where restic is missing. */
class BackupsTest {
    private val sample = Path.of(System.getProperty("chiro.sampleVault") ?: "../sample-vault")
    private val temp: Path = createTempDirectory("chiro-backups")
    private val vault: Path = temp.resolve("vault").also { sample.toFile().copyRecursively(it.toFile()) }
    private val repo: Path = temp.resolve("repo")
    private val password: Path = temp.resolve("password").also { it.writeText(UUID.randomUUID().toString()) }
    private val service = VaultService(vault, embedder = null).also { it.sync() }
    private val config =
        BackupConfig(
            repository = repo.toString(),
            password = Secret(password.readText().trim()),
            zone = ZoneId.of("Europe/Berlin"),
            cacheDir = temp.resolve("cache"),
        )
    private val pushes = mutableListOf<Triple<String, String, Boolean>>()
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
                pushes += Triple(title, message, urgent)
            }
        }

    @AfterTest
    fun cleanUp() {
        temp.toFile().deleteRecursively()
    }

    private fun resticHere() = assumeTrue(Restic(config).version() != null, "restic is not installed")

    private fun backups(
        restic: Restic = Restic(config),
        clock: Clock = Clock.systemUTC(),
        with: BackupConfig = config,
    ) = Backups(service, with, notifier, clock, restic)

    private fun paths(): List<String> {
        val result = Restic(config).run(listOf("ls", "latest", "--json"), Duration.ofMinutes(2))
        return result.out
            .lineSequence()
            .filter { "\"path\"" in it }
            .map { it.substringAfter("\"path\":\"").substringBefore('"') }
            .toList()
    }

    @Test
    fun `a backup takes the vault, without the cache and what is excluded, and records it`() {
        resticHere()
        val area = vault.resolve("80-89 Freizeit/80-89 Freizeit.md")
        area.writeText(area.readText().replace("chiro: 0\n", "chiro: 0\nbackup: exclude\n"))
        vault.resolve("50-59 Zuhause/scratch.tmp").writeText("left out by backup.ignore")
        service.sync()
        val backups = backups()
        backups.init()
        backups.backup()

        val record = backups.record()
        assertNull(record.failure)
        val snapshot = assertNotNull(record.lastSnapshot)
        assertTrue(snapshot.files > 100, "files: ${snapshot.files}")
        assertEquals(1, record.snapshots)
        assertEquals("ok", backups.status())
        val root = vault.toRealPath().toString()
        val saved = paths()
        assertTrue(saved.any { it.startsWith("$root/10-19 Finanzen/") })
        assertTrue(saved.any { it == "$root/00-09 System/01 Chiro/policies.yaml" })
        assertFalse(saved.any { it.startsWith("$root/80-89 Freizeit") }, "the excluded area")
        assertFalse(saved.any { it.endsWith(".tmp") }, "backup.ignore")
        assertFalse(saved.any { it == "$root/.chiro" || it.startsWith("$root/.chiro/") }, "the cache")
        assertTrue(pushes.isEmpty())

        val audit = service.audit()!!.read().filter { it.tool == "backup" }
        assertEquals(listOf("backed_up"), audit.map { it.decision })
        assertEquals(snapshot.id, audit.single().snapshot)
        assertEquals(repo.toString(), audit.single().target)
    }

    @Test
    fun `the first run makes the repository, and one gone later fails, pushes once and is not made again`() {
        resticHere()
        val clock = TestClock(Instant.parse("2026-12-02T02:00:00Z"))
        val backups = backups(clock = clock)
        backups.look()
        val first = backups.record()
        assertNull(first.failure)
        assertNotNull(first.lastSnapshot)
        assertEquals(first.made, first.ready, "chiro made it")
        assertTrue(repo.resolve("config").exists())
        assertEquals(
            listOf("made"),
            service
                .audit()!!
                .read()
                .filter { it.tool == "init" }
                .map { it.decision },
        )

        // Gone, as on a disk that is not mounted: the runs fail, and none makes it again.
        repo.toFile().deleteRecursively()
        clock.now = clock.now.plus(Duration.ofDays(1))
        backups.look()
        clock.now = clock.now.plus(Duration.ofMinutes(5))
        backups.look() // not due: an hour after a failure
        clock.now = clock.now.plus(Duration.ofHours(1))
        backups.look()

        val record = backups.record()
        assertEquals(BackupFailure.NO_REPOSITORY.name, record.failure?.kind)
        assertNotNull(record.failure?.hint)
        assertEquals("failed: ${BackupFailure.NO_REPOSITORY.words}", backups.status())
        assertEquals(listOf("chiro: backup to $repo failed"), pushes.map { it.first })
        assertFalse(repo.exists(), "chiro never makes a repository again on its own")
        assertEquals(2, service.audit()!!.read().count { it.tool == "backup" && it.decision == "failed" })

        // The owner makes it again; a second press finds it there; the next run works and says so.
        assertTrue(backups.init())
        assertFalse(backups.init())
        clock.now = clock.now.plus(Duration.ofHours(1))
        backups.look()
        assertNull(backups.record().failure)
        assertEquals(
            listOf("chiro: backup to $repo failed", "chiro: backups to $repo work again"),
            pushes.map { it.first },
        )
    }

    @Test
    fun `a wrong password fails in words, and the password shows nowhere`() {
        resticHere()
        backups().init()
        val other = temp.resolve("other").also { it.writeText(UUID.randomUUID().toString()) }
        val wrong = config.copy(password = Secret(other.readText().trim()))
        val backups = backups(Restic(wrong), with = wrong)
        backups.backup()
        val failure = assertNotNull(backups.record().failure)
        assertEquals(BackupFailure.WRONG_PASSWORD.name, failure.kind)
        val pass = password.readText().trim()
        val otherPass = other.readText().trim()
        val everything = Files.readString(vault.resolve(".chiro/backup.json")) + pushes.joinToString()
        assertFalse(pass in everything || otherPass in everything)
    }

    @Test
    fun `a change during the backup brings a second pass under the vault lock`() {
        resticHere()
        var passes = 0
        val restic =
            object : Restic(config) {
                override fun backup(
                    path: Path,
                    excludeFile: Path,
                    tag: String,
                    partial: (BackupSummary, List<String>) -> Unit,
                ): BackupSummary {
                    passes++
                    if (passes == 1) {
                        vault.resolve("00-09 System/02 Eingang/new-letter.txt").writeText("Dear customer, …")
                        service.sync()
                    }
                    return super.backup(path, excludeFile, tag, partial)
                }
            }
        val backups = backups(restic)
        backups.init()
        backups.backup()
        assertEquals(2, passes)
        assertEquals(2, backups.record().snapshots)
        assertTrue(paths().any { it.endsWith("/new-letter.txt") })
    }

    @Test
    fun `three clicks on make the repository - one makes it, the others find it there`() {
        resticHere()
        val backups = backups()
        val pool =
            java.util.concurrent.Executors
                .newFixedThreadPool(3)
        val made = List(3) { pool.submit<Boolean> { backups.init() } }.map { it.get() }
        pool.shutdown()
        assertEquals(listOf(true), made.filter { it }, "one made it")
        assertEquals(2, made.count { !it })
        assertFalse(backups.init(), "and later again: it is there")
        assertTrue(Restic(config).exists())
    }

    @Test
    fun `the schedule's first look runs the first backup`() {
        resticHere()
        val backups = backups()
        backups.init()
        backups.look()
        assertNotNull(backups.record().lastSnapshot)
    }

    @Test
    fun `without a password - restic's insecure-no-password, the whole way`() {
        resticHere()
        val open = config.copy(password = null, repository = temp.resolve("open-repo").toString())
        val backups = backups(Restic(open), with = open)
        backups.init()
        backups.backup()
        assertNull(backups.record().failure)
        assertNotNull(backups.record().lastSnapshot)
        assertEquals(1, Restic(open).snapshots().size)
    }

    @Test
    fun `forget keeps what the policy says`() {
        resticHere()
        val keepOne = config.copy(keep = BackupConfig.Keep(daily = 1, weekly = 0, monthly = 0, yearly = 0))
        val backups = backups(Restic(keepOne), with = keepOne)
        backups.init()
        backups.backup()
        vault.resolve("00-09 System/02 Eingang/another.txt").writeText("more")
        service.sync()
        backups.backup()
        assertEquals(1, backups.record().snapshots)
        assertNotNull(backups.record().lastPrune)
    }

    @Test
    fun `the schedule - the next time, an hour after a failure, at once after a missed run`() {
        val clock = TestClock(Instant.parse("2026-12-02T10:00:00Z"))
        val twice = config.copy(times = listOf(LocalTime.of(3, 0), LocalTime.of(15, 0)))
        val backups = backups(clock = clock, with = twice)
        // Never tried: due at once.
        assertEquals(Instant.EPOCH, backups.due(BackupRecord()))
        // 03:00 in Berlin is 02:00 UTC in winter.
        val ran = BackupRecord(lastAttempt = "2026-12-02T02:00:00Z")
        assertEquals(Instant.parse("2026-12-02T14:00:00Z"), backups.due(ran))
        val failed = ran.copy(failure = FailureRecord("2026-12-02T02:00:00Z", "LOCKED", "held"))
        assertEquals(Instant.parse("2026-12-02T03:00:00Z"), backups.due(failed))
        // A server that was off at 15:00 runs at its first look after.
        val missed = BackupRecord(lastAttempt = "2026-12-01T14:00:00Z")
        assertTrue(backups.due(missed).isBefore(clock.now))
    }

    @Test
    fun `overdue - no snapshot for the longest gap plus twelve hours, reminded daily`() {
        val clock = TestClock(Instant.parse("2026-12-03T12:00:00Z"))
        val backups = backups(clock = clock)
        val fresh = BackupRecord(since = "2026-12-03T00:00:00Z")
        assertFalse(backups.overdue(fresh, clock.now))
        val old = BackupRecord(lastSnapshot = SnapshotRecord("abc", "2026-12-01T23:00:00Z"))
        assertTrue(backups.overdue(old, clock.now))
        assertFalse(backups.overdue(old, Instant.parse("2026-12-03T10:00:00Z")))
    }

    @Test
    fun `restic's output never carries the password`() {
        val pass = password.readText().trim()
        val restic = Restic(config.copy(repository = "rest:https://chiro:$pass@nas.example/chiro"))
        val said = restic.scrub("Fatal: unable to open rest:https://chiro:$pass@nas.example/chiro with $pass")
        assertFalse(pass in said)
        assertEquals("Fatal: unable to open rest:https://chiro:***@nas.example/chiro with ***", said)
    }

    private class TestClock(
        var now: Instant,
    ) : Clock() {
        override fun getZone(): ZoneId = ZoneId.of("UTC")

        override fun withZone(zone: ZoneId?): Clock = this

        override fun instant(): Instant = now
    }

    init {
        temp.resolve("cache").createDirectories()
    }
}
