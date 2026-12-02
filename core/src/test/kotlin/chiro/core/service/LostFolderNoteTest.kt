package chiro.core.service

import chiro.core.clients.ClientRegistry
import chiro.core.gateway.Gateway
import chiro.core.journal.JournalEvent
import chiro.core.plan.NameFolderNote
import chiro.core.policy.Policies
import chiro.core.policy.TierResolver
import chiro.core.vault.Location
import chiro.core.vault.Problem
import chiro.core.vault.VaultScanner
import chiro.core.vault.VaultSnapshot
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.nio.file.Path
import kotlin.io.path.copyTo
import kotlin.io.path.createTempDirectory
import kotlin.io.path.deleteExisting
import kotlin.io.path.exists
import kotlin.io.path.moveTo
import kotlin.io.path.readText
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A folder renamed outside chiro keeps its folder note under the old name. */
class LostFolderNoteTest {
    private val sample = Path.of(System.getProperty("chiro.sampleVault") ?: "../sample-vault")
    private val vault: Path =
        createTempDirectory("chiro-lost-note").resolve("vault").also {
            sample.toFile().copyRecursively(it.toFile())
            it.resolve(".chiro").toFile().deleteRecursively()
        }

    // Sealed, below an area that sets no tier: without its note, the default tier, redacted.
    private val ids = "90-99 Persönlich/91 Ausweise"

    // Open, below an area that sets no tier.
    private val devices = "50-59 Zuhause/55 Geräte & Garantien"

    @AfterTest
    fun cleanUp() {
        vault.parent.toFile().deleteRecursively()
    }

    private fun rename(
        from: String,
        to: String,
    ) {
        vault.resolve(from).moveTo(vault.resolve(to))
    }

    private fun scan() = VaultScanner(vault).scan()

    /** The effective tier of every filed document in [folder], as the snapshot says. */
    private fun tiers(
        snapshot: VaultSnapshot,
        folder: String,
    ): Set<String> {
        val resolver = TierResolver(Policies.of(snapshot)!!, snapshot.folderNotes)
        return snapshot.documents
            .filter { it.location.folder == folder || it.location.folder.startsWith("$folder/") }
            .map { resolver.resolve(it).effective }
            .toSet()
    }

    private fun repairs(snapshot: VaultSnapshot) =
        IdentityRepair(vault, snapshot) { null }.ops().filterIsInstance<NameFolderNote>()

    @Test
    fun `a renamed folder keeps its lost note's tier, and the note is no document`() {
        assertEquals(setOf("sealed"), tiers(scan(), ids))
        val renamed = "90-99 Persönlich/91 Ausweise & Pässe"
        rename(ids, renamed)

        val snapshot = scan()
        val note = snapshot.folderNotes.getValue(renamed)
        assertEquals("91 Ausweise.md", note.lostName)
        assertEquals("$renamed/91 Ausweise.md", note.path)
        assertEquals(setOf("sealed"), tiers(snapshot, renamed))
        assertTrue(snapshot.documents.none { it.path == note.path })
        assertEquals(
            listOf("$renamed/91 Ausweise.md"),
            snapshot.problems.filter { it.code == Problem.Code.LOST_FOLDER_NOTE }.map { it.path },
        )
    }

    @Test
    fun `the next sync names the note after its folder again, by chiro, for good`() {
        val service = VaultService(vault).also { it.sync() }
        val renamed = "90-99 Persönlich/91 Ausweise & Pässe"
        val before = vault.resolve("$ids/91 Ausweise.md").readText()
        rename(ids, renamed)

        val all = service.sync()
        // The folder's documents moved with it; the folder's own events:
        val events = all.filter { it.type.startsWith("folder.") }
        assertTrue(all.minus(events.toSet()).all { it.type == JournalEvent.DOCUMENT_MOVED }, all.toString())
        assertEquals(
            listOf(JournalEvent.FOLDER_MOVED to "external", JournalEvent.FOLDER_NOTE to "chiro"),
            events.map { it.type to it.by },
        )
        assertEquals(ids to renamed, events.first().from to events.first().to)
        assertEquals(
            "$renamed/91 Ausweise.md" to "$renamed/91 Ausweise & Pässe.md",
            events.last().from to events.last().to,
        )
        assertFalse(vault.resolve("$renamed/91 Ausweise.md").exists())
        // Frontmatter and body as they were: the body is the owner's.
        assertEquals(before, vault.resolve("$renamed/91 Ausweise & Pässe.md").readText())

        val snapshot = service.snapshot!!
        assertNull(snapshot.folderNotes.getValue(renamed).lostName)
        assertEquals(setOf("sealed"), tiers(snapshot, renamed))
        assertTrue(snapshot.problems.none { it.code == Problem.Code.LOST_FOLDER_NOTE })
        assertEquals(emptyList(), service.sync())
        // One of chiro's repairs: nothing to undo.
        assertFailsWith<IllegalArgumentException> { service.undo(events.last().plan!!) }
    }

    @Test
    fun `an open note counts only once it is named, which it is when the folder kept its number`() {
        assertEquals(setOf("open"), tiers(scan(), devices))
        val renamed = "50-59 Zuhause/55 Geräte"
        rename(devices, renamed)
        // Lost, the note cannot open anything up: the default tier until chiro names it.
        assertEquals(setOf("redacted"), tiers(scan(), renamed))

        val service = VaultService(vault).also { it.sync() }
        assertTrue(vault.resolve("$renamed/55 Geräte.md").exists())
        assertEquals(setOf("open"), tiers(service.snapshot!!, renamed))
    }

    @Test
    fun `a note under another number is named only when that opens nothing up`() {
        // Renumbered: an open note would open the folder up, so it is the owner's call.
        val renumbered = "50-59 Zuhause/56 Geräte & Garantien"
        rename(devices, renumbered)
        // A sealed note only tightens: named.
        val moved = "90-99 Persönlich/95 Ausweise"
        rename(ids, moved)
        assertEquals(listOf(moved), repairs(scan()).map { it.folder })

        val service = VaultService(vault).also { it.sync() }
        assertTrue(vault.resolve("$moved/95 Ausweise.md").exists())
        assertTrue(vault.resolve("$renumbered/55 Geräte & Garantien.md").exists())
        assertEquals(setOf("redacted"), tiers(service.snapshot!!, renumbered))
        assertEquals(setOf("sealed"), tiers(service.snapshot!!, moved))
        assertEquals(
            listOf("$renumbered/55 Geräte & Garantien.md"),
            service.snapshot!!
                .problems
                .filter { it.code == Problem.Code.LOST_FOLDER_NOTE }
                .map { it.path },
        )
    }

    @Test
    fun `with two candidate notes chiro cannot tell which is the folder's and names neither`() {
        val renamed = "90-99 Persönlich/91 Dokumente"
        rename(ids, renamed)
        vault
            .resolve("90-99 Persönlich/92 Urkunden/92 Urkunden.md")
            .copyTo(vault.resolve("$renamed/92 Urkunden.md"))
        val snapshot = scan()
        assertNull(snapshot.folderNotes[renamed])
        assertEquals(2, snapshot.problems.count { it.code == Problem.Code.LOST_FOLDER_NOTE })
        assertEquals(emptyList(), repairs(snapshot))
    }

    @Test
    fun `until the note is named, a client sees nothing more than before the rename`() {
        val service = VaultService(vault, repair = false).also { it.sync() }
        val agent = ClientRegistry.of(service.snapshot!!).clients.single { it.name.startsWith("Lokaler Agent") }
        val area = "40-49 Gesundheit"
        val health =
            service.snapshot!!
                .documents
                .filter { it.location.zone == Location.Zone.VAULT && it.location.folder.startsWith("$area/") }
                .map { it.meta.id!! }
        assertTrue(health.isNotEmpty())
        val renamed = "40-49 Gesundheit & Pflege"
        rename(area, renamed)
        service.sync()
        assertTrue(vault.resolve("$renamed/$area.md").exists())

        val gateway = Gateway(service)

        fun seen(): Set<String> {
            val found =
                listOf("Arztbrief Blutbild", "Krankenkasse", "Impfung", "Physiotherapie").joinToString(" ") {
                    gateway
                        .call(
                            agent,
                            Gateway.SEARCH,
                            JsonObject(
                                mapOf(
                                    "query" to JsonPrimitive(it),
                                    "limit" to JsonPrimitive(25),
                                ),
                            ),
                        ).text
                }
            return health
                .filter { id ->
                    id in found ||
                        !gateway.call(agent, Gateway.GET_DOCUMENT, JsonObject(mapOf("id" to JsonPrimitive(id)))).isError
                }.toSet()
        }
        assertEquals(emptySet(), seen())

        // Without the lost note, the area would fall back to the default tier, which this client sees.
        vault.resolve("$renamed/$area.md").deleteExisting()
        service.sync()
        assertTrue(seen().isNotEmpty())
    }
}
