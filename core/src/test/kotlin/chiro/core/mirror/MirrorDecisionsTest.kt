package chiro.core.mirror

import chiro.core.plan.Plan
import chiro.core.policy.Policies
import chiro.core.policy.TierResolver
import chiro.core.service.VaultService
import chiro.core.vault.Document
import chiro.core.vault.Location
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import kotlin.io.path.createDirectories
import kotlin.io.path.createTempDirectory
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * A mirror's plan applied or rejected runs the mirror at once: a rejected delete brings
 * the file back, a rejected move puts it back, a rejected edit goes to `Changed/`, within seconds
 * and without waiting for the quarter hour. Nothing here calls a run by hand once the mirrors run:
 * after a decision only the decision can wake them, so each check waits for the mirrors to be idle
 * and then holds, or the run never came.
 */
class MirrorDecisionsTest {
    private val sample = Path.of(System.getProperty("chiro.sampleVault") ?: "../sample-vault")
    private val temp: Path = createTempDirectory("chiro-mirror-decisions")
    private val vault: Path = temp.resolve("vault").also { sample.toFile().copyRecursively(it.toFile()) }
    private val root: Path = temp.resolve("mirrors")

    init {
        val yaml = vault.resolve("00-09 System/01 Chiro/mirrors.yaml")
        yaml.writeText(
            yaml.readText().replace("sync_tool: syncthing\n", "sync_tool: syncthing\n    write_back: true\n"),
        )
    }

    private val service = VaultService(vault, embedder = null).also { it.sync() }

    /** On their own thread, as on the server: no schedule worth waiting for, a short debounce, deletes at once. */
    private val mirrors =
        Mirrors(
            service,
            root,
            every = Duration.ofHours(1),
            debounce = Duration.ofMillis(20),
            inboxEvery = Duration.ofHours(1),
            deleteSettle = Duration.ZERO,
        )
    private val laptop = root.resolve(LAPTOP)

    @AfterTest
    fun cleanUp() {
        mirrors.close()
        temp.toFile().deleteRecursively()
    }

    private fun plans(): List<Plan> = service.pendingPlans().filter { it.by == "mirror:$LAPTOP" }

    /**
     * Waits until the mirrors are idle, no run waiting or running, and [check] holds then. Nothing
     * here races a run: a device's change and every check come between runs. The timeout only
     * bounds a run that never comes, and says what the mirror held then.
     */
    private fun await(
        what: String,
        check: () -> Boolean = { true },
    ) {
        val end = System.nanoTime() + Duration.ofSeconds(60).toNanos()
        while (!(mirrors.idle() && runCatching(check).getOrDefault(false))) {
            if (System.nanoTime() > end) {
                val state = mirrors.sync.state(LAPTOP)
                fail(
                    "waited in vain for $what; idle ${mirrors.idle()}, last run ${state.lastSync}, " +
                        "error ${state.error}, waiting ${state.changes}, refused ${state.refused}, " +
                        "plans ${plans().map { it.ops }}",
                )
            }
            Thread.sleep(20)
        }
    }

    /** The mirrors on their own, filled once. */
    private fun started() {
        mirrors.start()
        await("the first fill") { laptop.resolve(NOTES).exists() && mirrors.sync.state(LAPTOP).lastSync != null }
    }

    /** A device's change, made between runs, and the plan it becomes. */
    private fun planned(change: () -> Unit): Plan {
        await("the mirrors idle before the device's change")
        change()
        mirrors.wake()
        await("a plan") {
            plans().size == 1 &&
                mirrors.sync
                    .state(LAPTOP)
                    .changes.values
                    .any { it.plan != null }
        }
        return plans().single()
    }

    private fun waiting() =
        mirrors
            .views()
            .first
            .single { it.mirror.name == LAPTOP }
            .waiting

    private val free: Document
        get() {
            val snapshot = service.snapshot!!
            val resolver = TierResolver(Policies.of(snapshot)!!, snapshot.folderNotes)
            return snapshot.documents.first {
                it.kind == Document.Kind.FILE &&
                    it.path.startsWith("50-59") &&
                    !resolver.resolve(it).held &&
                    laptop.resolve(it.path).exists()
            }
        }

    @Test
    fun `a rejected edit goes to Changed and an applied one is the mirror's, at once`() {
        started()
        val notes = laptop.resolve(NOTES)
        service.reject(planned { notes.writeText(notes.readText().replace("überwiesen.", "überwiesen, bar.")) }.id)
        await("the vault's version back") { notes.readText() == vault.resolve(NOTES).readText() }
        await(
            "the device's in Changed/",
        ) { laptop.resolve(MirrorSync.CHANGED).resolve(NOTES.substringAfterLast('/')).exists() }
        await("nothing waiting") {
            mirrors.sync
                .state(LAPTOP)
                .changes
                .isEmpty()
        }

        service.apply(
            planned { notes.writeText(notes.readText().replace("überwiesen.", "überwiesen, Beleg im Ordner.")) }.id,
        )
        await("the mirror in step") {
            "Beleg im Ordner" in vault.resolve(NOTES).readText() &&
                notes.readText() == vault.resolve(NOTES).readText() &&
                mirrors.sync
                    .state(LAPTOP)
                    .changes
                    .isEmpty()
        }
    }

    @Test
    fun `a rejected delete brings the file back and an applied one trashes the document, at once`() {
        started()
        val doc = free
        val file = laptop.resolve(doc.path)
        service.reject(planned { Files.delete(file) }.id)
        await("the file back") {
            file.exists() &&
                mirrors.sync
                    .state(LAPTOP)
                    .changes
                    .isEmpty()
        }

        service.apply(planned { Files.delete(file) }.id)
        await("its notes file gone too") {
            !laptop.resolve(doc.notesPath!!).exists() &&
                mirrors.sync
                    .state(LAPTOP)
                    .changes
                    .isEmpty()
        }
        assertEquals(
            Location.Zone.TRASH,
            service.snapshot!!
                .documents
                .single { it.meta.id == doc.meta.id }
                .location.zone,
        )
        assertTrue(!file.exists())
    }

    @Test
    fun `a rejected move puts the file back and an applied one is in step, at once`() {
        started()
        val moved = "$ENERGY/$NAME"

        fun move() {
            laptop.resolve(moved).parent.createDirectories()
            Files.move(laptop.resolve(DOC), laptop.resolve(moved))
        }
        service.reject(planned(::move).id)
        await("the file back where it was") { laptop.resolve(DOC).exists() && !laptop.resolve(moved).exists() }

        service.apply(planned(::move).id)
        await("the mirror in step") {
            laptop.resolve(moved).exists() &&
                laptop.resolve("$moved.md").exists() &&
                !laptop.resolve(NOTES).exists() &&
                mirrors.sync
                    .state(LAPTOP)
                    .changes
                    .isEmpty()
        }
    }

    @Test
    fun `a decided plan leaves the waiting list before any run`() {
        // Not started: only the runs this test makes.
        mirrors.runAll()
        val notes = laptop.resolve(NOTES)
        notes.writeText(notes.readText().replace("überwiesen.", "überwiesen, bar."))
        mirrors.runAll()
        val plan = plans().single()
        assertEquals(setOf(NOTES), waiting().keys)
        service.reject(plan.id)
        assertTrue(waiting().isEmpty())
        // The run that acts on it is still to come.
        assertEquals(
            setOf(NOTES),
            mirrors.sync
                .state(LAPTOP)
                .changes.keys,
        )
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
