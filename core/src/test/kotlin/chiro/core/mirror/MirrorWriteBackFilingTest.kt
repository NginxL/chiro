package chiro.core.mirror

import chiro.core.plan.Move
import chiro.core.plan.Plan
import chiro.core.plan.Rename
import chiro.core.plan.Trash
import chiro.core.policy.Policies
import chiro.core.policy.TierResolver
import chiro.core.service.VaultService
import chiro.core.vault.Document
import chiro.core.vault.Location
import java.nio.file.Files
import java.nio.file.Path
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import kotlin.io.path.createDirectories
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

/** Write-back of moves, renames and deletes: plans, never writes, and nothing lost becomes a delete. */
class MirrorWriteBackFilingTest {
    private val sample = Path.of(System.getProperty("chiro.sampleVault") ?: "../sample-vault")
    private val temp: Path = createTempDirectory("chiro-write-back-filing")
    private val vault: Path = temp.resolve("vault").also { sample.toFile().copyRecursively(it.toFile()) }
    private val root: Path = temp.resolve("mirrors")

    init {
        val yaml = vault.resolve("00-09 System/01 Chiro/mirrors.yaml")
        yaml.writeText(
            yaml.readText().replace("sync_tool: syncthing\n", "sync_tool: syncthing\n    write_back: true\n"),
        )
    }

    /** A clock the test moves: a delete settles for 30 seconds before it is planned. */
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

    private fun mirrorFiles(): Set<String> =
        Files.walk(laptop).use { s ->
            s
                .filter { it.isRegularFile() }
                .map { laptop.relativize(it).joinToString("/") }
                .toList()
                .toSet()
        }

    /** A device moved [from] to [to] in the laptop's mirror. */
    private fun move(
        from: String,
        to: String,
    ) {
        laptop.resolve(to).parent.createDirectories()
        Files.move(laptop.resolve(from), laptop.resolve(to))
    }

    private fun later() {
        clock.now = clock.now.plus(Duration.ofSeconds(31))
    }

    private val docId get() =
        service.snapshot!!
            .documents
            .single { it.path == DOC }
            .meta.id!!

    @Test
    fun `a document moved to another ID folder becomes a move plan, and once applied the mirror is in step`() {
        mirrors.runAll()
        val id = docId
        val before = vaultFiles()
        move(DOC, "$ENERGY/$NAME")
        move(NOTES, "$ENERGY/$NAME.md")
        mirrors.runAll()

        assertEquals(before, vaultFiles())
        val plan = plans().single()
        assertEquals(listOf(Move(id, ENERGY)), plan.ops)
        // Neither copied back to where it was nor moved aside meanwhile.
        assertFalse(laptop.resolve(DOC).exists())
        assertTrue(laptop.resolve("$ENERGY/$NAME").exists())

        service.apply(plan.id)
        service.sync()
        mirrors.runAll()
        val moved = service.snapshot!!.documents.single { it.meta.id == id }
        assertEquals(ENERGY, moved.location.folder)
        assertEquals(vault.resolve(moved.notesPath!!).readText(), laptop.resolve("$ENERGY/$NAME.md").readText())
        // The vault's notes file says when it was filed there; the device's copy without it is not kept aside.
        assertTrue("\nfiled: " in laptop.resolve("$ENERGY/$NAME.md").readText())
        assertFalse(laptop.resolve(DOC).exists() || laptop.resolve(NOTES).exists())
        assertFalse(laptop.resolve(MirrorSync.CHANGED).exists())
        val state = mirrors.sync.state(LAPTOP)
        assertTrue(state.changes.isEmpty())
        assertEquals(0, state.foreign)
    }

    @Test
    fun `a rename that also rewrote the notes file's embed becomes a rename plan`() {
        mirrors.runAll()
        val renamed = "2026-05-20 Nebenkosten 2025.pdf"
        move(DOC, "$FOLDER/$renamed")
        // As Obsidian does: the embed follows the file.
        val notes = laptop.resolve(NOTES)
        notes.writeText(notes.readText().replace("![[$NAME]]", "![[$renamed]]"))
        mirrors.runAll()
        val plan = plans().single()
        assertEquals(listOf(Rename(docId, renamed)), plan.ops)
        // The embed alone is no edit: the vault's notes file came back, nothing waits in Changed/.
        assertEquals(vault.resolve(NOTES).readText(), notes.readText())
        assertFalse(laptop.resolve(MirrorSync.CHANGED).exists())
        assertTrue(
            mirrors.sync
                .state(LAPTOP)
                .refused
                .isEmpty(),
        )

        service.apply(plan.id)
        service.sync()
        mirrors.runAll()
        assertTrue(laptop.resolve("$FOLDER/$renamed").exists() && laptop.resolve("$FOLDER/$renamed.md").exists())
        assertFalse(laptop.resolve(DOC).exists() || notes.exists())
        assertTrue("![[$renamed]]" in laptop.resolve("$FOLDER/$renamed.md").readText())
    }

    @Test
    fun `a rename of a document and its notes file, applied, leaves nothing in Changed`() {
        mirrors.runAll()
        val renamed = "2026-05-20 Nebenkosten 2025.pdf"
        // A file manager renames both: the notes file keeps its old `file` and embed, which the vault rewrites on
        // the rename, so the device's copy differs from the vault's and is still the one carried along.
        move(DOC, "$FOLDER/$renamed")
        move(NOTES, "$FOLDER/$renamed.md")
        mirrors.runAll()
        val plan = plans().single()
        assertEquals(listOf(Rename(docId, renamed)), plan.ops)

        service.apply(plan.id)
        service.sync()
        mirrors.runAll()
        // The vault renamed the notes file and rewrote `file` and the embed; the mirror has its version.
        val notes = laptop.resolve("$FOLDER/$renamed.md")
        assertEquals(vault.resolve("$FOLDER/$renamed.md").readText(), notes.readText())
        assertTrue("![[$renamed]]" in notes.readText())
        assertFalse(laptop.resolve(MirrorSync.CHANGED).exists())
        assertFalse(laptop.resolve(DOC).exists() || laptop.resolve(NOTES).exists())
        val state = mirrors.sync.state(LAPTOP)
        assertTrue(state.changes.isEmpty())
        assertEquals(0, state.changed)
        assertEquals(0, state.foreign)
    }

    @Test
    fun `a move chiro does not take, or one you reject, goes back where it was`() {
        mirrors.runAll()
        val files = mirrorFiles()
        val before = vaultFiles()
        // A folder the vault does not have.
        move(DOC, "50-59 Zuhause/51 Wohnung/51.02 Gartenhaus/$NAME")
        mirrors.runAll()
        assertTrue(plans().isEmpty())
        assertEquals(files, mirrorFiles())
        assertTrue(
            mirrors.sync
                .state(LAPTOP)
                .refused
                .any { it.path == DOC && "no folder" in it.reason },
        )

        // An area the mirror does not take.
        val work =
            service.snapshot!!
                .documents
                .first { it.path.startsWith("20-29") && it.location.zone == Location.Zone.VAULT }
                .location.folder
        Files.createDirectories(laptop.resolve(work))
        move(DOC, "$work/$NAME")
        mirrors.runAll()
        assertTrue(plans().isEmpty())
        assertTrue(laptop.resolve(DOC).exists())
        assertTrue(
            mirrors.sync
                .state(LAPTOP)
                .refused
                .any { "area" in it.reason },
        )

        // Rejected.
        move(DOC, "$ENERGY/$NAME")
        mirrors.runAll()
        service.reject(plans().single().id)
        mirrors.runAll()
        assertTrue(laptop.resolve(DOC).exists())
        assertFalse(laptop.resolve("$ENERGY/$NAME").exists())
        assertEquals(before, vaultFiles())
    }

    @Test
    fun `a deleted document becomes a trash plan once it settled, and a rejected one comes back`() {
        mirrors.runAll()
        // A document no rule holds: a mirror may not trash a held one.
        val snapshot = service.snapshot!!
        val resolver = TierResolver(Policies.of(snapshot)!!, snapshot.folderNotes)
        val free =
            snapshot.documents.first {
                it.kind == Document.Kind.FILE && laptop.resolve(it.path).exists() && !resolver.resolve(it).held
            }
        val id = free.meta.id!!
        val before = vaultFiles()
        Files.delete(laptop.resolve(free.path))
        mirrors.runAll()
        // Settling: no plan yet, and not copied back meanwhile.
        assertTrue(plans().isEmpty())
        assertFalse(laptop.resolve(free.path).exists())
        later()
        mirrors.runAll()
        val plan = plans().single()
        assertEquals(listOf(Trash(id)), plan.ops)
        assertEquals(before, vaultFiles())

        service.reject(plan.id)
        mirrors.runAll()
        assertTrue(laptop.resolve(free.path).exists())

        // Again, applied: the document is in the vault's trash, and its notes file leaves the mirror.
        Files.delete(laptop.resolve(free.path))
        mirrors.runAll()
        later()
        mirrors.runAll()
        service.apply(plans().single().id)
        service.sync()
        mirrors.runAll()
        assertEquals(
            Location.Zone.TRASH,
            service.snapshot!!
                .documents
                .single { it.meta.id == id }
                .location.zone,
        )
        assertFalse(laptop.resolve(free.path).exists() || laptop.resolve(free.notesPath!!).exists())
        assertTrue(
            mirrors.sync
                .state(LAPTOP)
                .changes
                .isEmpty(),
        )
    }

    @Test
    fun `a held document deleted on a device comes back`() {
        mirrors.runAll()
        val snapshot = service.snapshot!!
        assertTrue(
            TierResolver(Policies.of(snapshot)!!, snapshot.folderNotes)
                .resolve(
                    snapshot.documents.single {
                        it.path ==
                            DOC
                    },
                ).held,
        )
        Files.delete(laptop.resolve(DOC))
        mirrors.runAll()
        later()
        mirrors.runAll()
        assertTrue(plans().isEmpty())
        assertTrue(laptop.resolve(DOC).exists())
        assertTrue(
            mirrors.sync
                .state(LAPTOP)
                .refused
                .any { it.path == DOC && "held" in it.reason },
        )
    }

    @Test
    fun `a folder that is gone, an emptied mirror and a lone notes file are never deletes`() {
        mirrors.runAll()
        val files = mirrorFiles()
        val before = vaultFiles()

        // A whole ID folder gone (a sync tool's selection, a lost share): it comes back.
        laptop.resolve(FOLDER).toFile().deleteRecursively()
        mirrors.runAll()
        later()
        mirrors.runAll()
        assertTrue(plans().isEmpty())
        assertEquals(files, mirrorFiles())

        // Every file gone, the folders left: filled again.
        Files.walk(laptop).use { s -> s.filter { it.isRegularFile() }.toList() }.forEach { Files.delete(it) }
        mirrors.runAll()
        later()
        mirrors.runAll()
        assertTrue(plans().isEmpty())
        assertEquals(files, mirrorFiles())

        // A notes file deleted alone comes back; one moved alone goes back.
        Files.delete(laptop.resolve(NOTES))
        mirrors.runAll()
        later()
        mirrors.runAll()
        assertTrue(plans().isEmpty())
        assertTrue(laptop.resolve(NOTES).exists())
        move(NOTES, "$ENERGY/$NAME.md")
        mirrors.runAll()
        assertTrue(plans().isEmpty())
        assertTrue(laptop.resolve(NOTES).exists())
        assertFalse(laptop.resolve("$ENERGY/$NAME.md").exists())

        assertEquals(before, vaultFiles())
    }

    @Test
    fun `many deletes at once wait for your word, and put back they all come back`() {
        mirrors.runAll()
        val files = mirrorFiles()
        val docs =
            service.snapshot!!
                .documents
                .filter { it.kind == Document.Kind.FILE && laptop.resolve(it.path).exists() }
                .map { it.path }
        val many = maxOf(MirrorSync.BRAKE_FILES + 1, files.size * MirrorSync.BRAKE_PERCENT / 100 + 1)
        docs.take(many).forEach { Files.delete(laptop.resolve(it)) }
        mirrors.runAll()
        later()
        mirrors.runAll()
        assertEquals(
            "device",
            mirrors.sync
                .state(LAPTOP)
                .devicePause
                ?.reason,
        )
        assertTrue(plans().isEmpty())
        assertTrue(mirrors.answerDevice(LAPTOP, plans = false))
        mirrors.runAll()
        assertEquals(files, mirrorFiles())
        assertTrue(plans().isEmpty())
    }

    companion object {
        private const val LAPTOP = "syncthing-laptop"
        private const val FOLDER = "50-59 Zuhause/51 Wohnung/51.01 Kastanienallee 23"
        private const val ENERGY = "50-59 Zuhause/52 Energie & Wasser/52.01 Stadtwerke Musterstadt Strom"
        private const val NAME = "2026-05-20 Wohnbau Musterstadt eG - Betriebskostenabrechnung 2025.pdf"
        private const val DOC = "$FOLDER/$NAME"
        private const val NOTES = "$DOC.md"
    }
}
