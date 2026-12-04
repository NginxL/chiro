package chiro.core.backup

import chiro.core.approval.ApprovalRequest
import chiro.core.approval.Notifier
import chiro.core.config.Environment
import chiro.core.service.VaultService
import java.nio.file.Path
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

/** Backups set on the Backups page: targets, the schedule, the disks chiro sees, switching at run time. */
class BackupSettingsTest {
    private val temp: Path = createTempDirectory("chiro-backup-settings")
    private val vault: Path = temp.resolve("vault").createDirectories()
    private val store = BackupSettingsStore(temp.resolve("data/settings.json"))

    @AfterTest
    fun cleanUp() {
        temp.toFile().deleteRecursively()
    }

    private fun folder(path: String) = BackupTarget(kind = TargetKind.FOLDER, folder = path)

    private val pushes = mutableListOf<Pair<String, String>>()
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
                pushes += title to message
            }
        }

    /** The sample vault: the audit log lives beside its policies.yaml. */
    private fun sample(): VaultService {
        val sample = temp.resolve("sample")
        Path.of(System.getProperty("chiro.sampleVault") ?: "../sample-vault").toFile().copyRecursively(sample.toFile())
        return VaultService(sample, embedder = null).also { it.sync() }
    }

    @Test
    fun `the schedule and a target say what does not fit`() {
        assertTrue(BackupSchedule().problems().isEmpty())
        val bad =
            BackupSchedule(times = listOf("3 Uhr"), keepDaily = 0, keepWeekly = 0, keepMonthly = 0, keepYearly = 0)
        assertEquals(2, bad.problems().size)
        assertNull(BackupSchedule(keepDaily = null, keepWeekly = null, keepMonthly = null, keepYearly = null).keep)
        assertContains(folder("").problems().single(), "pick a folder")
        assertContains(folder("rest:https://nas.example/chiro").problems().single(), "another kind")
        assertContains(BackupTarget(kind = TargetKind.S3, bucket = "No_Such").problems().single(), "bucket")
        assertContains(BackupTarget(kind = TargetKind.SFTP).problems().single(), "needs ssh")
        assertEquals(2, BackupTarget(kind = TargetKind.RCLONE).problems().size, "a remote and a folder")
        assertTrue(BackupTarget(kind = TargetKind.S3, bucket = "chiro-backups").problems().isEmpty())
    }

    @Test
    fun `each kind builds restic's repository from its fields, and an old address becomes a target`() {
        val s3 =
            BackupTarget(
                kind = TargetKind.S3,
                endpoint = " https://s3.example:9000/ ",
                bucket = "vault",
                path = "/chiro/",
            )
        assertEquals("s3:https://s3.example:9000/vault/chiro", s3.normalized().repository)
        assertEquals("s3:s3.amazonaws.com/vault", BackupTarget(kind = TargetKind.S3, bucket = "vault").repository)
        assertEquals(
            "rest:https://nas.example:8000/chiro",
            BackupTarget(kind = TargetKind.REST, url = "https://nas.example:8000/chiro").repository,
        )
        assertEquals("/backup/chiro", folder(" local:/backup/chiro ").normalized().repository)
        // Only the kind's fields stay.
        assertEquals(
            "",
            BackupTarget(kind = TargetKind.S3, bucket = "vault-s3", url = "x", region = "y").normalized().url,
        )

        for (address in listOf(
            "/backup/chiro",
            "rest:https://nas.example:8000/chiro",
            "s3:s3.amazonaws.com/vault/chiro",
            "s3:https://s3.example:9000/vault/chiro",
            "s3:minio.example/vault",
        )) {
            val target = assertNotNull(BackupTarget.fromAddress(address, enabled = true), address)
            assertEquals(address, target.repository, address)
        }
        assertEquals("", BackupTarget.fromAddress("s3:s3.amazonaws.com/vault", true)!!.endpoint)
        assertEquals("/backup/chiro", BackupTarget.fromAddress("local:/backup/chiro", false)!!.folder)
        for (gone in listOf(
            "sftp:backup@nas:/chiro",
            "rclone:pcloud:chiro",
            // Backblaze B2 goes through its S3 API now.
            "b2:vault-b2:chiro",
            "azure:c:/chiro",
            "gs:b:/chiro",
            "swift:c:/chiro",
        )) {
            assertNull(BackupTarget.fromAddress(gone, true), gone)
        }
        assertEquals("folder-3", BackupTarget.newId(TargetKind.FOLDER, listOf("folder", "folder-2", "s3")))
        assertEquals("s3", BackupTarget.newId(TargetKind.S3, listOf("folder")))
    }

    @Test
    fun `several targets, one of each remote kind, every change audited, new remotes confirmed and pushed`() {
        val service = sample()
        val key =
            java.util.UUID
                .randomUUID()
                .toString()
        val env =
            mapOf(
                "RESTIC_REST_USERNAME" to "chiro",
                "RESTIC_REST_PASSWORD" to key,
                "AWS_ACCESS_KEY_ID" to "id",
                "AWS_SECRET_ACCESS_KEY" to
                    java.util.UUID
                        .randomUUID()
                        .toString(),
            )
        val control = BackupControl(service, store, notifier, env = { Environment.of(env) })
        val disk = temp.resolve("disk").toString()
        val usb = temp.resolve("usb").toString()
        assertEquals("folder", control.add(folder(disk)).id)
        assertEquals("folder-2", control.add(folder(usb)).id)
        assertFailsWith<IllegalArgumentException> {
            control.add(folder("$usb/"))
        }.also { assertContains(it.message!!, "already") }
        assertTrue(pushes.isEmpty(), "a folder on this server: no push")

        // A remote: an account in its address is refused, then it needs the owner's word.
        assertFailsWith<IllegalArgumentException> {
            control.add(
                BackupTarget(kind = TargetKind.REST, url = "https://chiro:$key@nas.example:8000/chiro"),
                confirm = true,
            )
        }
        val rest = BackupTarget(kind = TargetKind.REST, url = "https://nas.example:8000/chiro")
        assertFailsWith<ConfirmNeeded> { control.add(rest) }
        assertEquals(2, control.running().size)
        control.add(rest, confirm = true)
        assertEquals(3, control.running().size)
        assertEquals(listOf("rest:https://nas.example:8000/chiro"), control.unencryptedRemotes())
        assertContains(pushes.single().second, "now also go to rest:https://nas.example:8000/chiro")
        assertFalse(key in store.file.readText(), "no secret in the settings file")
        assertEquals(
            setOf("RESTIC_REST_USERNAME", "RESTIC_REST_PASSWORD"),
            control
                .schedule("rest")!!
                .config.credentials.keys,
        )
        // One REST server: restic's variables hold one account.
        assertFailsWith<IllegalArgumentException> {
            control.add(BackupTarget(kind = TargetKind.REST, url = "https://other.example/chiro"), confirm = true)
        }.also { assertContains(it.message!!, "one account of each kind") }
        // An rclone remote the environment does not define: refused, the sentence names its variable.
        assertFailsWith<IllegalArgumentException> {
            control.add(BackupTarget(kind = TargetKind.RCLONE, remote = "pcloud", path = "chiro"), confirm = true)
        }.also { assertContains(it.message!!, "RCLONE_CONFIG_PCLOUD_TYPE") }
        assertFailsWith<IllegalArgumentException> { control.add(BackupTarget(kind = TargetKind.SFTP), confirm = true) }

        // Another address for the REST target: confirmed and pushed again; other fields of a folder: not.
        assertFailsWith<ConfirmNeeded> { control.change("rest", rest.copy(url = "https://elsewhere.example/chiro")) }
        control.change("rest", rest.copy(url = "https://elsewhere.example/chiro"), confirm = true)
        assertEquals(2, pushes.size)
        assertContains(pushes.last().second, "instead of rest:https://nas.example:8000/chiro")
        // Off: a push; on again: the owner's word and a push.
        control.change("rest", rest.copy(url = "https://elsewhere.example/chiro", enabled = false))
        assertEquals(2, control.running().size)
        assertEquals("chiro: backups no longer go to rest:https://elsewhere.example/chiro", pushes.last().first)
        assertFailsWith<ConfirmNeeded> { control.change("rest", rest.copy(url = "https://elsewhere.example/chiro")) }
        control.change("rest", rest.copy(url = "https://elsewhere.example/chiro"), confirm = true)
        assertContains(pushes.last().second, "again")
        // Removed: a push, the repository stays.
        control.remove("folder-2")
        assertContains(pushes.last().second, "its snapshots stay there")
        assertEquals(listOf("folder", "rest"), store.get()!!.targets.map { it.id })
        assertFailsWith<NoSuchElementException> { control.remove("folder-2") }

        val audit = service.audit()!!.read().filter { it.tool == "backup_target" }
        assertEquals(
            listOf("added", "added", "added", "changed", "turned_off", "turned_on", "removed"),
            audit.map { it.decision },
        )
        assertEquals(usb, audit.last().target)
        assertTrue(audit.none { key in it.toString() })

        // The shared schedule: every target that is on takes it.
        control.schedule(BackupSchedule(times = listOf("04:00", " ")))
        assertEquals(listOf("04:00"), store.get()!!.schedule.times)
        assertTrue(
            control.running().all {
                it.config.times
                    .single()
                    .toString() == "04:00"
            },
        )
        assertFailsWith<IllegalArgumentException> { control.schedule(BackupSchedule(times = listOf("4 Uhr"))) }
        control.close()
    }

    @Test
    fun `turning a target off or removing it cuts its run short, any other change waits for it`() {
        val service = VaultService(vault, embedder = null)
        val started = java.util.concurrent.CountDownLatch(1)
        val control =
            BackupControl(
                service,
                store,
                notifier,
                env = { Environment.of(emptyMap()) },
                make = { config ->
                    // A target that hangs, as a remote restic cannot reach does.
                    val hangs =
                        object : Restic(config) {
                            override fun exists(limit: java.time.Duration): Boolean {
                                started.countDown()
                                Thread.sleep(60_000)
                                return true
                            }
                        }
                    Backups(service, config, notifier, restic = hangs)
                },
            )
        val repo = temp.resolve("repo").toString()
        control.add(folder(repo))
        control.schedule("folder")!!.runNow()
        assertTrue(started.await(10, java.util.concurrent.TimeUnit.SECONDS))
        assertTrue(control.schedule("folder")!!.state().running)
        assertFailsWith<IllegalStateException> { control.change("folder", folder(temp.resolve("other").toString())) }
        val began = System.nanoTime()
        control.change("folder", folder(repo).copy(enabled = false))
        assertTrue(System.nanoTime() - began < 20_000_000_000L, "cut short, not waited for")
        assertNull(control.schedule("folder"))
        control.change("folder", folder(repo))
        control.schedule("folder")!!.runNow()
        control.remove("folder")
        assertTrue(store.get()!!.targets.isEmpty())
        control.close()
    }

    @Test
    fun `a target's configuration has no password and the page's schedule`() {
        val repo = temp.resolve("repo").toString()
        val config =
            BackupConfig.of(
                folder(repo).copy(id = "folder"),
                BackupSchedule(times = listOf("02:30"), restoreDays = 0),
                vault,
                emptyMap(),
            )
        assertNull(config.problem)
        assertNull(config.password)
        assertEquals("02:30", config.times.single().toString())
        assertNull(config.restoreEvery)
        assertEquals("folder", config.restoreDir.fileName.toString(), "each target restores into its own folder")
        assertContains(BackupConfig.of(folder("backup"), BackupSchedule(), vault, emptyMap()).problem!!, "full path")
    }

    @Test
    fun `the disks chiro sees, from mountinfo, and what lies in the container itself`() {
        val mountinfo =
            """
            22 1 0:21 / / rw,relatime - overlay overlay rw,lowerdir=/x
            23 22 0:22 / /proc rw - proc proc rw
            30 22 8:1 /mnt/user/chiro/vault /vault rw - fuse.shfs shfs rw
            31 22 8:1 /mnt/user/appdata/chiro /data rw - fuse.shfs shfs rw
            32 22 8:2 /mnt/user/backups /backup rw - fuse.shfs shfs rw
            33 22 8:3 /mnt/disks /disks rw,slave - ext4 /dev/sdx1 rw
            34 22 0:23 / /etc/hosts rw - ext4 /dev/sda1 rw
            35 22 8:4 /mnt/user/my\040share /my\040share rw - fuse.shfs shfs rw
            """.trimIndent()
        val mounts = Mounts.read(mountinfo)
        assertEquals("/my share", mounts.last().first)
        assertTrue(Mounts.inContainer(mounts))
        assertTrue(Mounts.inContainerLayer(Path.of("/backups/chiro"), mounts), "a mistyped path")
        assertFalse(Mounts.inContainerLayer(Path.of("/backup/chiro"), mounts))
        assertFalse(Mounts.inContainerLayer(Path.of("/disks/usb/chiro"), mounts))
        // Outside a container, the root is a real disk.
        val host = Mounts.read("22 1 8:1 / / rw - ext4 /dev/sda1 rw")
        assertFalse(Mounts.inContainerLayer(Path.of("/srv/backup"), host))
        assertFalse(Mounts.inContainer(host))
        assertFalse(Mounts.inContainer(emptyList()), "no /proc, as on macOS")
        // Places: no system or chiro mounts, and only folders that exist here. Not below the system's
        // temporary folder: on Linux that is /tmp, which is never offered (a tmpfs on many hosts).
        val disk = createTempDirectory(Path.of("build").toAbsolutePath().also { it.createDirectories() }, "places")
        try {
            val places =
                Mounts.places(
                    listOf(
                        disk.toString() to "ext4",
                        "/proc" to "proc",
                        "/vault" to "ext4",
                        "/tmp" to "tmpfs",
                        "/" to "overlay",
                    ),
                )
            assertEquals(listOf(disk.toString()), places.map { it.path })
            assertTrue(places.single().free > 0)
        } finally {
            disk.toFile().deleteRecursively()
        }
    }

    @Test
    fun `a folder in memory is on no disk, as where a disk is not mounted`() {
        val mounts =
            Mounts.read(
                """
                22 1 0:21 / / rw,relatime - overlay overlay rw
                32 22 8:2 /mnt/user/backups /backup rw - fuse.shfs shfs rw
                33 22 0:40 /usb /usb rw - tmpfs tmpfs rw
                34 22 0:41 / /ram rw - rootfs rootfs rw
                35 22 8:5 / /usb/disk rw - xfs /dev/sdy1 rw
                """.trimIndent(),
            )
        assertNull(Mounts.notOnDisk(Path.of("/backup/chiro"), mounts))
        assertContains(Mounts.notOnDisk(Path.of("/usb/chiro"), mounts)!!, "/usb lies in the server's memory (tmpfs)")
        assertNull(Mounts.notOnDisk(Path.of("/usb/disk/chiro"), mounts), "a disk mounted below the tmpfs")
        assertContains(Mounts.notOnDisk(Path.of("/ram/chiro"), mounts)!!, "rootfs")
        assertContains(Mounts.notOnDisk(Path.of("/elsewhere/chiro"), mounts)!!, "inside the container")
        val host = Mounts.read("22 1 8:1 / / rw - ext4 /dev/sda1 rw")
        assertNull(Mounts.notOnDisk(Path.of("/srv/backup"), host), "outside a container the root is a disk")
        assertNull(Mounts.notOnDisk(Path.of("/anywhere"), emptyList()), "no /proc: chiro cannot tell")
    }

    @Test
    fun `targets start, change and stop their schedules, kept in settings json, old variables only warned`() {
        val service = VaultService(vault, embedder = null)
        val started = mutableListOf<BackupConfig>()
        val warnings = mutableListOf<String>()
        val control =
            BackupControl(
                service,
                store,
                env = { Environment.of(mapOf("CHIRO_BACKUP_REPOSITORY" to "/elsewhere")) },
                warn = { warnings += it },
                make = { config ->
                    started += config
                    Backups(service, config)
                },
            )
        control.start()
        assertEquals(listOf("CHIRO_BACKUP_REPOSITORY is no longer read; set it on the Backups page"), warnings)
        assertNull(control.status(), "the variable sets nothing")
        val repo = temp.resolve("repo").toString()
        control.add(folder(repo))
        assertEquals("no backup yet", control.status())
        assertEquals(repo, started.last().repository)
        assertTrue(store.file.exists())
        assertEquals("settings.json", store.file.fileName.toString())
        // Read again on the next start.
        val again = BackupControl(service, store, env = { Environment.of(emptyMap()) }).start()
        assertEquals(repo, again.schedule("folder")?.config?.repository)
        again.close()
        control.change("folder", folder(repo).copy(enabled = false))
        assertNull(control.status())
        assertEquals("off", control.targets().single().let { if (it.backups == null) "off" else "on" })
        control.close()
    }

    @Test
    fun `the old backup-settings json moves into settings json, its repository a target with its status`() {
        val dir = temp.resolve("data").createDirectories()
        val settings = dir.resolve("settings.json")
        settings.writeText("""{"theme":"dark"}""")
        val repo = temp.resolve("repo").toString()
        dir
            .resolve(
                "backup-settings.json",
            ).writeText("""{"enabled":true,"repository":"$repo","times":["02:00"],"keepDaily":3}""")
        val moved = BackupSettingsStore(settings)
        val logs = mutableListOf<String>()
        assertEquals("folder", moved.migrate(log = { logs += it }))
        assertFalse(dir.resolve("backup-settings.json").exists())
        val read = moved.get()!!
        assertEquals(listOf(folder(repo).copy(id = "folder")), read.targets)
        assertEquals(listOf("02:00"), read.schedule.times)
        assertEquals(3, read.schedule.keepDaily)
        assertContains(settings.readText(), "\"theme\": \"dark\"")
        assertFalse(settings.readText().contains("\"repository\""), "the old shape is gone")
        assertEquals(2, logs.size)
        assertNull(moved.migrate(), "once")

        // The status of the one repository becomes the target's.
        val records = BackupRecords(temp.resolve("backup.json"))
        records.file.writeText(
            """{"since":"2026-11-30T03:00:00Z","lastSnapshot":{"id":"abc","time":"2026-11-30T03:01:00Z"}}""",
        )
        assertNull(records.get("folder").lastSnapshot, "not read as the new shape")
        assertTrue(records.adopt("folder"))
        assertEquals("abc", records.get("folder").lastSnapshot?.id)
        assertFalse(records.adopt("folder"), "once")
        records.update("s3") { it.copy(since = "2026-12-01T00:00:00Z") }
        assertEquals("abc", records.get("folder").lastSnapshot?.id)
        records.remove("folder")
        assertNull(records.get("folder").since)

        // A kind no longer offered is dropped with a warning; turned off stays off.
        val other = BackupSettingsStore(temp.resolve("other/settings.json"))
        other.file.parent.createDirectories()
        other.file.writeText("""{"backup":{"enabled":true,"repository":"sftp:backup@nas:/chiro"}}""")
        val warnings = mutableListOf<String>()
        assertNull(other.migrate(warn = { warnings += it }))
        assertContains(warnings.single(), "no longer offers")
        assertTrue(other.get()!!.targets.isEmpty())
        other.file.writeText("""{"backup":{"enabled":true,"repository":"b2:vault-b2:chiro"}}""")
        assertNull(other.migrate(warn = { warnings += it }))
        assertContains(warnings.last(), "Backblaze B2: an S3 target with its S3 endpoint")
        other.file.writeText("""{"backup":{"enabled":false,"repository":"s3:s3.amazonaws.com/vault"}}""")
        assertEquals("s3", other.migrate())
        assertFalse(
            other
                .get()!!
                .targets
                .single()
                .enabled,
        )
    }
}
