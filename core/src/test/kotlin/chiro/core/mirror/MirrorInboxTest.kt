package chiro.core.mirror

import chiro.core.service.VaultService
import chiro.core.vault.Location
import org.junit.jupiter.api.Assumptions.assumeFalse
import java.nio.file.Files
import java.nio.file.Path
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import kotlin.io.path.createDirectories
import kotlin.io.path.createTempDirectory
import kotlin.io.path.exists
import kotlin.io.path.isRegularFile
import kotlin.io.path.writeText
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** A mirror's inbox: what a device drops there comes into chiro's inbox, and nothing else changes. */
class MirrorInboxTest {
    private val sample = Path.of(System.getProperty("chiro.sampleVault") ?: "../sample-vault")
    private val temp: Path = createTempDirectory("chiro-mirror-inbox")
    private val vault: Path = temp.resolve("vault").also { sample.toFile().copyRecursively(it.toFile()) }
    private val root: Path = temp.resolve("mirrors")
    private val service = VaultService(vault, embedder = null).also { it.sync() }
    private val clock = MutableClock(Instant.parse("2026-12-02T09:00:00Z"))
    private val warnings = mutableListOf<String>()
    private val mirrors = Mirrors(service, root, clock = clock, warn = { warnings += it })
    private val inbox: Path get() = root.resolve("syncthing-laptop").resolve(MirrorSync.INBOX)

    @AfterTest
    fun cleanUp() {
        mirrors.close()
        temp.toFile().deleteRecursively()
    }

    private fun inboxDocs() = service.snapshot!!.documents.filter { it.location.zone == Location.Zone.INBOX }

    private fun vaultFiles(): Set<String> =
        Files.walk(vault).use { s ->
            s
                .filter { it.isRegularFile() }
                .map { vault.relativize(it).joinToString("/") }
                .filter { !it.startsWith(".chiro/") }
                .toList()
                .toSet()
        }

    /** Two looks, [settle] apart: the first sees the file, the second takes it once it held still. */
    private fun twoLooks() {
        mirrors.lookInboxes()
        clock.now = clock.now.plus(Duration.ofSeconds(31))
        mirrors.lookInboxes()
        service.sync()
    }

    @Test
    fun `a file a device drops comes into chiro's inbox once it holds still, and leaves the mirror's`() {
        mirrors.runAll()
        assertTrue(inbox.exists(), "every mirror has its inbox")
        val before = inboxDocs().size
        val files = vaultFiles()
        inbox
            .resolve(
                "Mietvertrag Garage.txt",
            ).writeText("Mietvertrag über einen Stellplatz, Musterstraße 1, Musterstadt.")
        mirrors.lookInboxes()
        assertTrue(inbox.resolve("Mietvertrag Garage.txt").exists(), "not on the first look")
        assertEquals(1, mirrors.inboxStatus("syncthing-laptop").waiting)
        clock.now = clock.now.plus(Duration.ofSeconds(31))
        mirrors.lookInboxes()
        service.sync()

        assertFalse(inbox.resolve("Mietvertrag Garage.txt").exists(), warnings.toString())
        assertTrue(inbox.exists(), "the inbox stays")
        val docs = inboxDocs()
        assertEquals(before + 1, docs.size)
        val taken =
            docs.single {
                it.fileName.startsWith("Mietvertrag") ||
                    it.meta.raw["imported_from"] == "Mietvertrag Garage.txt"
            }
        assertEquals("mirror:syncthing-laptop", taken.meta.raw["source"])
        assertEquals("inbox", taken.meta.raw["status"])
        assertEquals(1, mirrors.inboxStatus("syncthing-laptop").taken)
        // Only added: every file the vault had is still there.
        assertTrue(vaultFiles().containsAll(files))
        val journal = service.journal()!!.read(0)
        assertTrue(journal.any { it.type == "document.added" && it.by == "chiro" }, journal.toString())
    }

    @Test
    fun `a file still being written waits, half-written names are never taken`() {
        mirrors.runAll()
        val growing = inbox.resolve("scan.pdf")
        growing.writeText("%PDF-1.4 part one")
        inbox.resolve("scan.pdf.part").writeText("half")
        inbox.resolve(".syncthing.scan.pdf.tmp").writeText("half")
        mirrors.lookInboxes()
        clock.now = clock.now.plus(Duration.ofSeconds(31))
        growing.writeText("%PDF-1.4 part one and two")
        mirrors.lookInboxes()
        assertTrue(growing.exists())
        assertEquals(0, mirrors.inboxStatus("syncthing-laptop").taken)
        assertTrue(inbox.resolve("scan.pdf.part").exists() && inbox.resolve(".syncthing.scan.pdf.tmp").exists())
    }

    @Test
    fun `bytes chiro has already are removed without a second copy, and a subfolder files nothing`() {
        mirrors.runAll()
        val existing =
            service.snapshot!!.documents.first {
                it.location.zone == Location.Zone.VAULT &&
                    it.notesPath != it.path
            }
        Files.copy(vault.resolve(existing.path), inbox.resolve("copy of it.pdf"))
        // A device's folder named like a vault folder still lands in the inbox, for review.
        val area = existing.path.substringBefore('/')
        inbox
            .resolve(
                area,
            ).createDirectories()
            .resolve("Notiz vom Handy.txt")
            .writeText("Rückruf bei der Versicherung, Montag.")
        val before = inboxDocs().size
        twoLooks()

        val status = mirrors.inboxStatus("syncthing-laptop")
        assertEquals(1, status.known)
        assertEquals(1, status.taken)
        assertFalse(inbox.resolve("copy of it.pdf").exists())
        assertFalse(inbox.resolve(area).exists(), "the emptied subfolder goes")
        assertEquals(before + 1, inboxDocs().size)
        assertEquals(
            1,
            service.snapshot!!.documents.count {
                service.snapshot!!.hashes[it.path] ==
                    service.snapshot!!.hashes[existing.path]
            },
        )
    }

    @Test
    fun `what chiro does not take stays in the mirror's inbox, with the reason`() {
        mirrors.runAll()
        inbox.resolve("tool.exe").writeText("MZ")
        twoLooks()
        assertTrue(inbox.resolve("tool.exe").exists())
        val left = mirrors.inboxStatus("syncthing-laptop").left
        assertEquals(listOf("tool.exe"), left.map { it.path })
        // Not tried again on every look.
        mirrors.lookInboxes()
        assertEquals(listOf("tool.exe"), mirrors.inboxStatus("syncthing-laptop").left.map { it.path })
    }

    @Test
    fun `a symlink in the inbox is never followed, so nothing outside it comes in`() {
        assumeFalse(System.getProperty("os.name").startsWith("Windows"), "symlinks")
        mirrors.runAll()
        val outside = temp.resolve("outside.txt").also { it.writeText("Nicht für chiro bestimmt.") }
        Files.createSymbolicLink(inbox.resolve("link.txt"), outside)
        val before = inboxDocs().size
        twoLooks()
        assertEquals(before, inboxDocs().size)
        assertTrue(Files.isSymbolicLink(inbox.resolve("link.txt")), "left where it is")
        assertTrue(outside.exists())
        assertEquals(0, mirrors.inboxStatus("syncthing-laptop").taken)
    }

    @Test
    fun `an inactive mirror's inbox is not looked at`() {
        mirrors.runAll()
        val pcloudInbox = root.resolve("pcloud").resolve(MirrorSync.INBOX)
        val yaml = vault.resolve("00-09 System/01 Chiro/mirrors.yaml")
        yaml.writeText(
            Files
                .readString(
                    yaml,
                ).replace("active: true\n    sync_tool: pcloud", "active: false\n    sync_tool: pcloud"),
        )
        service.sync()
        pcloudInbox.resolve("brief.txt").writeText("Sehr geehrte Damen und Herren")
        twoLooks()
        assertTrue(pcloudInbox.resolve("brief.txt").exists())
    }

    private class MutableClock(
        var now: Instant,
    ) : Clock() {
        override fun getZone(): ZoneId = ZoneId.of("UTC")

        override fun withZone(zone: ZoneId?): Clock = this

        override fun instant(): Instant = now
    }
}
