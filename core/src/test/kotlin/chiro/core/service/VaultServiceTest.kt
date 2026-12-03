package chiro.core.service

import chiro.core.journal.JournalEvent
import chiro.core.plan.CreateFolder
import chiro.core.plan.CreateNote
import chiro.core.plan.EditNote
import chiro.core.plan.ExpiredPlan
import chiro.core.plan.Move
import chiro.core.plan.RemoveFolder
import chiro.core.plan.Restore
import chiro.core.plan.SetMetadata
import chiro.core.plan.StalePlan
import chiro.core.plan.Trash
import chiro.core.search.SearchIndex
import chiro.core.text.PdfInspector
import chiro.core.vault.Location
import chiro.core.vault.VaultScanner
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import java.nio.file.Path
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.io.path.createTempDirectory
import kotlin.io.path.exists
import kotlin.io.path.moveTo
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.fail

class VaultServiceTest {
    private val sample = Path.of(System.getProperty("chiro.sampleVault") ?: "../sample-vault")
    private val vault: Path =
        createTempDirectory("chiro-service").resolve("vault").also {
            sample.toFile().copyRecursively(it.toFile())
            it.resolve(".chiro").toFile().deleteRecursively() // what a local run of chiro left there
        }
    private val id = "50-59 Zuhause/52 Energie & Wasser/52.01 Stadtwerke Musterstadt Strom"
    private val bill = "2026-02-14 Stadtwerke Musterstadt - Jahresabrechnung Strom 2025.pdf"

    @AfterTest
    fun cleanUp() {
        vault.parent.toFile().deleteRecursively()
    }

    @Test
    fun `the first sync is the baseline, later syncs journal what changed, also across restarts`() {
        val service = VaultService(vault)
        assertEquals(emptyList(), service.sync())
        assertEquals(59, service.filedDocuments)
        assertTrue(service.index.exists)

        vault
            .resolve(
                "$id/$bill.md",
            ).writeText(
                vault
                    .resolve(
                        "$id/$bill.md",
                    ).toFile()
                    .readText()
                    .replace("title: Jahresabrechnung Strom 2025", "title: Stromrechnung 2025"),
            )
        assertEquals(listOf(JournalEvent.DOCUMENT_METADATA), service.sync().map { it.type })
        assertEquals(
            "Stromrechnung 2025",
            service.index
                .search("Stromrechnung", 1)
                .single()
                .title,
        ) // index refreshed

        // chiro is down while the bill moves to the trash...
        val trash = vault.resolve(".trash/2026-11-28_x").also { it.toFile().mkdirs() }
        vault.resolve("$id/$bill").moveTo(trash.resolve(bill))
        vault.resolve("$id/$bill.md").moveTo(trash.resolve("$bill.md"))
        // ...and the next process still journals it, numbered after the earlier event.
        val restarted = VaultService(vault)
        val events = restarted.sync()
        assertEquals(listOf(JournalEvent.DOCUMENT_TRASHED to 2L), events.map { it.type to it.seq })
        assertEquals(2, restarted.journal()!!.read().size)
    }

    @Test
    fun `a full scan finds an edit that kept size and modification time`() {
        val service = VaultService(vault).also { it.sync() }
        val file = vault.resolve("$id/$bill").toFile()
        val modified = file.lastModified()
        val bytes = file.readBytes()
        bytes[bytes.size / 2] = (bytes[bytes.size / 2] + 1).toByte() // one flipped byte: bit rot
        file.writeBytes(bytes)
        file.setLastModified(modified)
        assertEquals(emptyList(), service.sync(full = false).map { it.type }) // the cache trusts size and time
        assertEquals(listOf(JournalEvent.DOCUMENT_CHANGED), service.sync(full = true).map { it.type })
    }

    @Test
    fun `the watcher journals a change made outside chiro`() {
        val service = VaultService(vault)
        VaultWatcher(service, debounce = Duration.ofMillis(200), quickEvery = Duration.ofHours(1)).start().use {
            vault.resolve("$id/Notiz.md").writeText("# Zählerwechsel am 3.12.\n")
            val deadline = System.currentTimeMillis() + 15_000
            while (System.currentTimeMillis() < deadline) {
                val events = service.journal()?.read().orEmpty()
                if (events.any { e -> e.type == JournalEvent.DOCUMENT_ADDED && e.path == "$id/Notiz.md" }) return
                Thread.sleep(100)
            }
            fail("no document.added for Notiz.md within 15 s: ${service.journal()?.read()}")
        }
    }

    @Test
    fun `two services on one vault take turns instead of numbering events twice`() {
        // Like the server and a chiro command: separate objects, one vault, at the same time.
        val a = VaultService(vault).also { it.sync() }
        val b = VaultService(vault)
        val pool = Executors.newFixedThreadPool(2)
        repeat(10) { i ->
            vault.resolve("$id/race-$i.md").writeText("# Notiz $i")
            pool.submit { a.sync() }
            pool.submit { b.sync() }
        }
        pool.shutdown()
        assertTrue(pool.awaitTermination(60, TimeUnit.SECONDS))
        val seqs = a.journal()!!.read().map { it.seq }
        assertEquals((1L..seqs.size).toList(), seqs) // no gaps, no duplicates
        assertEquals(10, a.journal()!!.read().count { it.type == JournalEvent.DOCUMENT_ADDED })
    }

    @Test
    fun `the trash is purged after its retention, never a held document`() {
        // The sample vault's trashed plan was trashed on 2026-11-21 in Berlin (a day later further east),
        // with 30 days' retention.
        val service = VaultService(vault, zone = ZoneId.of("Europe/Berlin")).also { it.sync() }
        assertEquals(emptyList(), service.purgeTrash(today = java.time.LocalDate.of(2026, 12, 20)))
        val purged = service.purgeTrash(today = java.time.LocalDate.of(2026, 12, 21))
        assertEquals(listOf(JournalEvent.DOCUMENT_PURGED), purged.map { it.type })
        assertEquals("chiro", purged.single().by)
        assertTrue(
            vault
                .resolve(".trash")
                .toFile()
                .listFiles()!!
                .isEmpty(),
        )

        // A held document trashed by its owner stays, however old.
        val lease =
            service.snapshot!!
                .documents
                .first { it.meta.raw["sample"] == "lease-contract" }
                .meta.id!!
        service.apply(service.propose(listOf(chiro.core.plan.Trash(lease)), "user").id)
        assertEquals(emptyList(), service.purgeTrash(today = java.time.LocalDate.of(2030, 1, 1)))
    }

    /** A clock the test moves on. */
    private class TestClock(
        var now: Instant,
    ) : Clock() {
        override fun instant(): Instant = now

        override fun getZone(): ZoneId = ZoneOffset.UTC

        override fun withZone(zone: ZoneId): Clock = fixed(now, zone)
    }

    @Test
    fun `plans nobody approved expire after 24 hours on their own`() {
        val clock = TestClock(Instant.parse("2026-11-29T10:00:00Z"))
        val service = VaultService(vault, clock).also { it.sync() }
        val bill =
            service.snapshot!!
                .documents
                .single { it.path == "$id/$bill" }
                .meta.id!!
        val plan = service.propose(listOf(SetMetadata(bill, set = mapOf("type" to JsonPrimitive("invoice")))), "user")
        val other = service.propose(listOf(SetMetadata(bill, set = mapOf("type" to JsonPrimitive("bill")))), "user")
        clock.now = clock.now.plus(Duration.ofHours(23))
        assertEquals(2, service.pendingPlans().size)

        clock.now = clock.now.plus(Duration.ofHours(2))
        assertEquals(null, service.plan(plan.id))
        assertEquals(null, service.planStatus(plan.id))
        assertFailsWith<ExpiredPlan> { service.apply(plan.id) }
        assertEquals(emptyList(), service.pendingPlans())
        // The watcher's next sync would have expired them too: nothing is left in .chiro/plans.
        service.sync()
        assertFalse(vault.resolve(".chiro/plans/${other.id}.json").exists())
    }

    private fun billOf(service: VaultService) =
        service.snapshot!!
            .documents
            .single { it.path == "$id/$bill" }
            .meta.id!!

    @Test
    fun `the same change proposed again while it waits gives that plan back, not a second one`() {
        val service = VaultService(vault).also { it.sync() }
        val doc = billOf(service)
        val first = service.propose(listOf(Trash(doc)), "user")
        val again = service.proposal(listOf(Trash(doc)), "user")
        assertTrue(again.reused)
        assertEquals(first.id, again.plan.id)
        assertEquals(listOf(first.id), service.pendingPlans().map { it.id })

        // Another proposer's plan is a plan of its own.
        val client = service.proposal(listOf(Trash(doc)), "client:test")
        assertFalse(client.reused)
        assertEquals(2, service.pendingPlans().size)

        // A new note too, though chiro gives each proposal of it a new id.
        val note = CreateNote(id, "Zählerstand Januar", "Stand 4711 kWh")
        assertEquals(service.propose(listOf(note), "user").id, service.propose(listOf(note), "user").id)

        // Once the document changed, the waiting plan is stale: the same change is a new plan.
        vault.resolve("$id/$bill.md").let { it.writeText(it.readText() + "\nNachgetragen.\n") }
        service.sync()
        val after = service.proposal(listOf(Trash(doc)), "user")
        assertFalse(after.reused)

        // Undo asked twice is one plan as well.
        service.reject(first.id)
        service.reject(client.plan.id)
        service.apply(after.plan.id)
        assertEquals(service.undo(after.plan.id).id, service.undo(after.plan.id).id)
    }

    @Test
    fun `a waiting plan that an apply made moot is dropped, one with work left stays`() {
        val service = VaultService(vault).also { it.sync() }
        val doc = billOf(service)
        val other =
            service.snapshot!!.documents.first {
                it.location.zone == Location.Zone.VAULT && it.meta.id != null && it.meta.id != doc
            }
        val theirs = service.propose(listOf(Trash(doc)), "client:test")
        val type = service.propose(listOf(SetMetadata(doc, set = mapOf("type" to JsonPrimitive("invoice")))), "user")
        // Done already, but not stale: nothing it was made against changed, so it stays.
        val stays = service.propose(listOf(Move(other.meta.id!!, other.location.folder)), "user")
        val trash = service.propose(listOf(Trash(doc)), "user")

        val applied = service.applyPlan(trash.id)
        assertEquals(listOf(theirs.id), applied.dropped.map { it.id })
        assertEquals(null, service.plan(theirs.id))
        assertEquals(null, service.planStatus(theirs.id))
        // Stale as well, but nothing did what it would do: it stays for you to reject or plan again.
        assertFailsWith<StalePlan> { service.apply(type.id) }
        assertEquals(setOf(type.id, stays.id), service.pendingPlans().map { it.id }.toSet())
        service.reject(type.id)
        service.reject(stays.id)

        // Restore.
        val chiros = service.propose(listOf(Restore(doc)), "chiro")
        val restore = service.propose(listOf(Restore(doc)), "user")
        assertEquals(listOf(chiros.id), service.applyPlan(restore.id).dropped.map { it.id })

        // Metadata and a note: the values and the text are there, whatever else the other plan set.
        val tags = "tags" to JsonArray(listOf(JsonPrimitive("strom")))
        val note = EditNote(doc, "Abschlag geprüft.\n")
        val client = service.propose(listOf(SetMetadata(doc, set = mapOf(tags)), note), "client:test")
        val mine =
            service.propose(
                listOf(SetMetadata(doc, set = mapOf(tags, "type" to JsonPrimitive("invoice"))), note),
                "user",
            )
        assertEquals(listOf(client.id), service.applyPlan(mine.id).dropped.map { it.id })
        assertEquals(emptyList(), service.pendingPlans())
    }

    @Test
    fun `the time of the last full scan survives a restart, so the watcher does not wait another day`() {
        val clock = TestClock(Instant.parse("2026-11-29T10:00:00Z"))
        val service = VaultService(vault, clock).also { it.sync() }
        val watcher = { s: VaultService -> VaultWatcher(s, firstFullAfter = Duration.ofMinutes(5), clock = clock) }
        assertEquals(null, service.lastFullScan)
        assertEquals(Duration.ofMinutes(5), watcher(service).use { it.firstFullScanDelay() })

        service.sync(full = true)
        clock.now = clock.now.plus(Duration.ofHours(20))
        val restarted = VaultService(vault, clock)
        assertEquals(Instant.parse("2026-11-29T10:00:00Z"), restarted.lastFullScan)
        assertEquals(Duration.ofHours(4), watcher(restarted).use { it.firstFullScanDelay() })
        clock.now = clock.now.plus(Duration.ofHours(30)) // overdue: soon after start
        assertEquals(Duration.ofMinutes(5), watcher(restarted).use { it.firstFullScanDelay() })
    }

    @Test
    fun `the watcher's log line says its schedule in minutes, then hours`() {
        assertEquals("1 minute", VaultWatcher.say(Duration.ofSeconds(90)))
        assertEquals("5 minutes", VaultWatcher.say(Duration.ofMinutes(5)))
        assertEquals("4 hours", VaultWatcher.say(Duration.ofHours(4)))
        assertEquals("24 hours", VaultWatcher.say(Duration.ofHours(24)))
    }

    @Test
    fun `the full scan removes cached texts no document needs`() {
        val service = VaultService(vault).also { it.sync() }
        val texts = vault.resolve(".chiro/text")
        val pdf = VaultScanner.sha256(vault.resolve("$id/$bill"))
        SearchIndex(vault).rebuild(service.snapshot!!) // reads every PDF once into the cache
        val kept = texts.resolve("$pdf-v${PdfInspector.VERSION}.txt")
        assertTrue(kept.exists())
        val older = texts.resolve("$pdf-v1.txt").also { it.writeText("old") }
        val gone = texts.resolve("${"0".repeat(64)}-v${PdfInspector.VERSION}.txt").also { it.writeText("gone") }
        service.sync(full = true)
        assertTrue(kept.exists())
        assertFalse(older.exists())
        assertFalse(gone.exists())
    }

    @Test
    fun `emptying the trash deletes all but what is held`() {
        // The purge day counts from the day the sample's plan was trashed in Berlin.
        val service = VaultService(vault, zone = ZoneId.of("Europe/Berlin")).also { it.sync() }
        val lease =
            service.snapshot!!
                .documents
                .first { it.meta.raw["sample"] == "lease-contract" }
                .meta.id!!
        service.apply(service.propose(listOf(chiro.core.plan.Trash(lease)), "user").id)
        val today = java.time.LocalDate.of(2026, 12, 1)
        val entries = service.trash(today)
        assertEquals(2, entries.size)
        assertEquals(listOf(false, true), entries.sortedBy { it.held }.map { it.held })
        assertEquals(java.time.LocalDate.of(2026, 12, 21), entries.single { !it.held }.purgeOn)
        assertEquals(emptyList(), service.purgeTrash(today)) // nothing due yet

        val purged = service.purgeTrash(today, by = "user", everything = true)
        assertEquals(listOf(JournalEvent.DOCUMENT_PURGED to "user"), purged.map { it.type to it.by })
        assertEquals(listOf(lease), service.trash(today).map { it.document.meta.id })
    }

    @Test
    fun `folders created, removed and renamed, and system files edited, are journalled by their kind`() {
        val service = VaultService(vault).also { it.sync() }
        val created = "50-59 Zuhause/52 Energie & Wasser/52.09 Fernwärme"
        val applied = service.apply(service.propose(listOf(CreateFolder(created)), "user").id)
        assertEquals(listOf(JournalEvent.FOLDER_CREATED to created), applied.map { it.type to it.path })
        val removed = service.apply(service.propose(listOf(RemoveFolder(created)), "user").id)
        assertEquals(listOf(JournalEvent.FOLDER_REMOVED to created), removed.map { it.type to it.path })

        // Renamed in a file manager, with its folder note: one folder.moved, and its documents move.
        val renamed = "50-59 Zuhause/52 Energie & Wasser/52.01 Stadtwerke Strom"
        vault.resolve(id).moveTo(vault.resolve(renamed))
        vault
            .resolve(
                "$renamed/52.01 Stadtwerke Musterstadt Strom.md",
            ).moveTo(vault.resolve("$renamed/52.01 Stadtwerke Strom.md"))
        val events = service.sync()
        assertEquals(
            listOf(id to renamed),
            events.filter { it.type == JournalEvent.FOLDER_MOVED }.map {
                it.from to
                    it.to
            },
        )
        assertEquals(2, events.count { it.type == JournalEvent.DOCUMENT_MOVED })
        assertTrue(events.none { it.type == JournalEvent.FOLDER_NOTE }, events.toString())

        // policies.yaml edited by hand: policy.changed, by external.
        val policies = vault.resolve("00-09 System/01 Chiro/policies.yaml")
        policies.writeText(policies.readText().replace("retention_days: 30", "retention_days: 60"))
        val edited = service.sync()
        assertEquals(listOf(JournalEvent.POLICY_CHANGED to "edited"), edited.map { it.type to it.change })
        assertEquals("00-09 System/01 Chiro/policies.yaml" to "external", edited.single().path to edited.single().by)

        // A change chiro makes itself is journalled once, by whoever made it, not again as an outside one.
        service.changeSystemFile("clients.yaml") { text, _ ->
            text!! + "# a comment\n" to
                listOf(JournalEvent(type = JournalEvent.CLIENT_CHANGED, by = "user", change = "test"))
        }
        assertEquals(emptyList(), service.sync())
    }
}
