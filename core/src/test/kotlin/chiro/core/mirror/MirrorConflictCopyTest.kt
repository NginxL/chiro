package chiro.core.mirror

import chiro.core.plan.EditNote
import chiro.core.plan.Plan
import chiro.core.service.VaultService
import java.nio.file.Files
import java.nio.file.Path
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import kotlin.io.path.createTempDirectory
import kotlin.io.path.exists
import kotlin.io.path.isRegularFile
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The sync tools' conflict copies in mirrors: offered as conflicts, never new documents. */
class MirrorConflictCopyTest {
    private val sample = Path.of(System.getProperty("chiro.sampleVault") ?: "../sample-vault")
    private val temp: Path = createTempDirectory("chiro-conflict-copies")
    private val vault: Path = temp.resolve("vault").also { sample.toFile().copyRecursively(it.toFile()) }
    private val root: Path = temp.resolve("mirrors")

    init {
        val yaml = vault.resolve("00-09 System/01 Chiro/mirrors.yaml")
        yaml.writeText(
            yaml.readText().replace("sync_tool: syncthing\n", "sync_tool: syncthing\n    write_back: true\n"),
        )
    }

    /** A clock the test moves: the inbox takes a file only once it held still. */
    private class Ticking(
        var now: Instant = Instant.parse("2026-12-01T10:00:00Z"),
    ) : Clock() {
        override fun getZone(): ZoneId = ZoneOffset.UTC

        override fun withZone(zone: ZoneId?): Clock = this

        override fun instant(): Instant = now
    }

    private val clock = Ticking()
    private val service = VaultService(vault, embedder = null).also { it.sync() }
    private val mirrors = Mirrors(service, root, clock = clock)
    private val laptop = root.resolve(LAPTOP)

    @AfterTest
    fun cleanUp() {
        mirrors.close()
        temp.toFile().deleteRecursively()
    }

    private fun plans(): List<Plan> = service.pendingPlans().filter { it.by == "mirror:$LAPTOP" }

    private fun vaultFiles(): Map<String, String> =
        Files.walk(vault).use { s ->
            s
                .filter { it.isRegularFile() }
                .map { vault.relativize(it).joinToString("/") }
                .filter { !it.startsWith(".chiro/") && "/audit/" !in it && "/journal/" !in it }
                .toList()
                .associateWith { MirrorSync.sha256(vault.resolve(it)) }
        }

    /** Syncthing kept a second device's version of the notes file beside it. */
    private fun syncthingCopy(): Path {
        val copy = laptop.resolve("$FOLDER/$STEM.pdf.sync-conflict-20261201-101112-ABCD123.md")
        copy.writeText(laptop.resolve(NOTES).readText().replace("überwiesen.", "überwiesen, Beleg im Ordner."))
        return copy
    }

    @Test
    fun `a conflict copy of a notes file becomes a conflict plan, and applied it is gone`() {
        mirrors.runAll()
        val before = vaultFiles()
        val copy = syncthingCopy()
        mirrors.runAll()
        assertEquals(before, vaultFiles())
        val plan = plans().single()
        assertTrue(
            plan.risks.first().startsWith("conflict copy: Syncthing kept a second version"),
            plan.risks.toString(),
        )
        assertTrue((plan.ops.single() as EditNote).body.contains("Beleg im Ordner"))
        // Waiting: the copy stays where the tool put it, not counted as a stranger's file.
        assertTrue(copy.exists())
        val waiting = mirrors.sync.state(LAPTOP)
        assertEquals(NOTES, waiting.changes.getValue(copy.toString().substringAfter("$LAPTOP/")).of)
        assertEquals(0, waiting.foreign)
        assertEquals(1, waiting.conflicts)

        service.apply(plan.id)
        service.sync()
        mirrors.runAll()
        assertFalse(copy.exists())
        assertTrue("Beleg im Ordner" in vault.resolve(NOTES).readText())
        assertEquals(vault.resolve(NOTES).readText(), laptop.resolve(NOTES).readText())
        assertTrue(
            mirrors.sync
                .state(LAPTOP)
                .changes
                .isEmpty(),
        )
    }

    @Test
    fun `a rejected conflict copy waits in Changed, and the vault stays`() {
        mirrors.runAll()
        val before = vaultFiles()
        val copy = syncthingCopy()
        mirrors.runAll()
        service.reject(plans().single().id)
        mirrors.runAll()
        assertFalse(copy.exists())
        assertTrue(laptop.resolve(MirrorSync.CHANGED).resolve(copy.fileName.toString()).exists())
        assertEquals(before, vaultFiles())
        assertTrue(
            mirrors.sync
                .state(LAPTOP)
                .changes
                .isEmpty(),
        )
    }

    @Test
    fun `a conflict copy of a document's file waits in Changed and is never imported`() {
        mirrors.runAll()
        val before = vaultFiles()
        val copy = laptop.resolve("$FOLDER/$STEM (Erika's conflicted copy 2026-12-01).pdf")
        Files.copy(laptop.resolve("$FOLDER/$STEM.pdf"), copy)
        Files.write(copy, Files.readAllBytes(copy) + "\n% annotated".toByteArray())
        mirrors.runAll()
        assertTrue(plans().isEmpty())
        assertFalse(copy.exists())
        assertTrue(laptop.resolve(MirrorSync.CHANGED).resolve(copy.fileName.toString()).exists())
        assertFalse(laptop.resolve(MirrorSync.INBOX).resolve(copy.fileName.toString()).exists())
        assertTrue(
            mirrors.sync
                .state(LAPTOP)
                .refused
                .any { "conflict copy" in it.reason },
        )
        assertEquals(before, vaultFiles())
    }

    @Test
    fun `a conflict copy in a mirror's inbox stays there`() {
        mirrors.runAll()
        val inbox = laptop.resolve(MirrorSync.INBOX)
        inbox.resolve("Scan.pdf").writeText("%PDF-1.4 a scan")
        inbox.resolve("Scan.sync-conflict-20261201-101112-ABCD123.pdf").writeText("%PDF-1.4 another scan")
        val inboxBefore =
            service.snapshot!!.documents.count {
                it.location.zone == chiro.core.vault.Location.Zone.INBOX
            }
        repeat(3) {
            mirrors.lookInboxes()
            clock.now = clock.now.plus(Duration.ofSeconds(31))
        }
        service.sync()
        val status = mirrors.inboxStatus(LAPTOP)
        assertTrue(
            status.left.any {
                it.path.startsWith("Scan.sync-conflict") && "conflict copy" in it.reason
            },
            status.toString(),
        )
        assertTrue(inbox.resolve("Scan.sync-conflict-20261201-101112-ABCD123.pdf").exists())
        val inboxAfter = service.snapshot!!.documents.count { it.location.zone == chiro.core.vault.Location.Zone.INBOX }
        assertTrue(inboxAfter <= inboxBefore + 1, "only the scan itself may come in")
    }

    @Test
    fun `a mirror without write-back leaves a conflict copy where it is`() {
        mirrors.runAll()
        val cloud = root.resolve("pcloud")
        val notes =
            Files.walk(cloud).use { s ->
                s
                    .filter { it.isRegularFile() && it.toString().endsWith(".pdf.md") }
                    .findFirst()
                    .get()
            }
        val copy = notes.resolveSibling(notes.fileName.toString().removeSuffix(".md") + " [conflicted].md")
        copy.writeText(notes.readText() + "\nNoch etwas.")
        mirrors.runAll()
        assertTrue(copy.exists())
        assertTrue(service.pendingPlans().none { it.by.startsWith("mirror:") })
        val state = mirrors.sync.state("pcloud")
        assertEquals(1, state.conflicts)
        assertEquals(0, state.foreign)
    }

    companion object {
        private const val LAPTOP = "syncthing-laptop"
        private const val FOLDER = "50-59 Zuhause/51 Wohnung/51.01 Kastanienallee 23"
        private const val STEM = "2026-05-20 Wohnbau Musterstadt eG - Betriebskostenabrechnung 2025"
        private const val NOTES = "$FOLDER/$STEM.pdf.md"
    }
}
