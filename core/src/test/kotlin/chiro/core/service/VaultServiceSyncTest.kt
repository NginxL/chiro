package chiro.core.service

import chiro.core.journal.JournalEvent
import chiro.core.plan.SetMetadata
import kotlinx.serialization.json.JsonPrimitive
import java.nio.file.Path
import kotlin.io.path.createTempDirectory
import kotlin.io.path.writeText
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

/** A change reads the vault once when a watcher vouches nothing changed outside since the last scan. */
class VaultServiceSyncTest {
    private val sample = Path.of(System.getProperty("chiro.sampleVault") ?: "../sample-vault")
    private val vault: Path =
        createTempDirectory("chiro-sync").resolve("vault").also {
            sample.toFile().copyRecursively(it.toFile())
            it.resolve(".chiro").toFile().deleteRecursively()
        }
    private val id = "50-59 Zuhause/52 Energie & Wasser/52.01 Stadtwerke Musterstadt Strom"
    private val bill = "2026-02-14 Stadtwerke Musterstadt - Jahresabrechnung Strom 2025.pdf"

    @AfterTest
    fun cleanUp() {
        vault.parent.toFile().deleteRecursively()
    }

    private fun retitle(
        service: VaultService,
        title: String,
    ): String {
        val doc =
            service.snapshot!!
                .documents
                .single { it.path == "$id/$bill" }
                .meta.id!!
        return service.propose(listOf(SetMetadata(doc, set = mapOf("title" to JsonPrimitive(title)))), "user").id
    }

    @Test
    fun `without a watcher a change syncs before it and reads the vault again after it`() {
        val service = VaultService(vault, embedder = null).also { it.sync() }
        val plan = retitle(service, "Strom 2025")
        val before = service.scans
        service.apply(plan)
        assertEquals(before + 2, service.scans)
    }

    @Test
    fun `when the watcher vouches for the snapshot a change reads the vault only after it`() {
        val service = VaultService(vault, embedder = null).also { it.sync() }
        service.watching(true)
        val plan = retitle(service, "Strom 2025")
        val before = service.scans
        val events = service.apply(plan)
        assertEquals(before + 1, service.scans)
        assertEquals(listOf(JournalEvent.DOCUMENT_METADATA), events.map { it.type })
        // The new state is the baseline: the next sync finds nothing.
        assertEquals(emptyList(), service.sync())
    }

    @Test
    fun `a change the watcher noticed is journalled before the plan, as an outside change`() {
        val service = VaultService(vault, embedder = null).also { it.sync() }
        service.watching(true)
        val plan = retitle(service, "Strom 2025")
        vault.resolve("$id/Zählerstand.md").writeText("# Zählerstand 3.12.\n")
        service.noticed()
        val before = service.scans
        service.apply(plan)
        assertEquals(before + 2, service.scans)
        val journal = service.journal()!!.read()
        val added = journal.indexOfFirst { it.type == JournalEvent.DOCUMENT_ADDED && it.path == "$id/Zählerstand.md" }
        val retitled = journal.indexOfLast { it.type == JournalEvent.DOCUMENT_METADATA }
        assert(added in 0 until retitled) { "outside change first: $journal" }
        assertEquals("external", journal[added].by)
    }

    @Test
    fun `a watcher that stopped no longer vouches`() {
        val service = VaultService(vault, embedder = null).also { it.sync() }
        service.watching(true)
        service.watching(false)
        val plan = retitle(service, "Strom 2025")
        val before = service.scans
        service.apply(plan)
        assertEquals(before + 2, service.scans)
    }

    @Test
    fun `after chiro changed a system file the next change reads the vault first`() {
        val service = VaultService(vault, embedder = null).also { it.sync() }
        service.watching(true)
        service.changeSystemFile("backup.ignore") { text, _ -> "${text ?: ""}*.tmp\n" to emptyList() }
        val plan = retitle(service, "Strom 2025")
        val before = service.scans
        service.apply(plan)
        assertEquals(before + 2, service.scans)
    }

    @Test
    fun `folder settings and the trash skip their sync when the watcher vouches`() {
        val service = VaultService(vault, embedder = null).also { it.sync() }
        service.watching(true)
        val before = service.scans
        service.changeFolderNote(id) { text, _ -> (text ?: "---\n---\n") to emptyList() }
        assertEquals(before + 1, service.scans, "the rescan after it only")
        service.purgeTrash(only = emptySet())
        assertEquals(before + 1, service.scans, "nothing purged, nothing read")
    }
}
