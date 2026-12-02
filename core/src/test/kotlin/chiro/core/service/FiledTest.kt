package chiro.core.service

import chiro.core.intake.Filing
import chiro.core.intake.Inbox
import chiro.core.journal.Journal
import chiro.core.journal.JournalEvent
import chiro.core.plan.ImportFile
import chiro.core.plan.Move
import chiro.core.plan.Op
import chiro.core.plan.Rename
import chiro.core.plan.RenameFolder
import chiro.core.text.TestPdfs
import chiro.core.vault.Document
import chiro.core.vault.Filed
import chiro.core.vault.Frontmatter
import chiro.core.vault.Location
import kotlinx.serialization.json.Json
import java.nio.file.Path
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import kotlin.io.path.createDirectories
import kotlin.io.path.createTempDirectory
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** chiro writes `filed` when it files, and from the journal for what it filed before. */
class FiledTest {
    private val sample = Path.of(System.getProperty("chiro.sampleVault") ?: "../sample-vault")
    private val root = createTempDirectory("chiro-filed")
    private val vault: Path = root.resolve("vault").also { sample.toFile().copyRecursively(it.toFile()) }
    private val clock = TestClock(Instant.parse("2026-12-01T09:30:00Z"))

    // The offsets below are Berlin's in winter: the test says where "today" is, whatever the host's zone.
    private val service =
        VaultService(
            vault,
            clock,
            embedder = null,
            zone = ZoneId.of("Europe/Berlin"),
        ).also { it.sync() }

    private val inbox = "00-09 System/02 Eingang"
    private val bank = "10-19 Finanzen/11 Bank & Depot/11.01 Hanse Direktbank"
    private val washer = "50-59 Zuhause/55 Geräte & Garantien/55.01 Waschmaschine Klarwasch WM 8000"
    private val flat = "50-59 Zuhause/51 Wohnung/51.01 Kastanienallee 23"

    @AfterTest
    fun cleanUp() {
        root.toFile().deleteRecursively()
    }

    private fun sample(key: String): Document = service.snapshot!!.documents.single { it.meta.raw["sample"] == key }

    private fun inboxed(name: String): Document = service.snapshot!!.documents.single { it.path == "$inbox/$name" }

    private fun now(id: String): Document = service.snapshot!!.document(id)!!

    private fun apply(vararg ops: Op) = service.apply(service.propose(ops.toList(), "user").id)

    private fun file(
        document: Document,
        folder: String,
    ) = service.apply(
        Inbox(service).file(document.meta.id!!, Filing(folder, "Rechnung", LocalDate.of(2026, 11, 20))).id,
    )

    private fun newestFiled(): List<String> =
        service.snapshot!!
            .documents
            .filter { it.location.zone == Location.Zone.VAULT && it.meta.id != null }
            .sortedWith(Filed.NEWEST_FIRST)
            .map { it.meta.id!! }

    @Test
    fun `filing from the inbox writes when, it leads the list, and undoing it takes filed out again`() {
        val first = inboxed("Rechnung_8817.pdf")
        val second = inboxed("Zahlungserinnerung_2026-11.pdf")
        file(first, bank)
        clock.now = Instant.parse("2026-12-01T10:15:00Z")
        file(second, washer)

        assertEquals("2026-12-01T10:30:00+01:00", now(first.meta.id!!).meta.raw[Filed.KEY])
        assertEquals("2026-12-01T11:15:00+01:00", now(second.meta.id!!).meta.raw[Filed.KEY])
        // `added` stays when chiro first saw them.
        assertEquals(first.meta.raw["added"], now(first.meta.id!!).meta.raw["added"])
        // Filed today, they come before what the import brought in, which only has `added`.
        assertEquals(
            listOf(second.meta.id, first.meta.id, sample("bank-account-opening").meta.id),
            newestFiled().take(3),
        )

        // Undone, the letter is back in the inbox with its notes file as it was: no `filed`.
        val plan = service.appliedPlans().last().plan
        service.apply(service.undo(plan).id)
        val back = now(second.meta.id!!)
        assertEquals(Location.Zone.INBOX, back.location.zone)
        assertFalse(Filed.KEY in back.meta.raw)
        assertEquals("inbox", back.meta.status)
    }

    @Test
    fun `a move to another ID folder files it again, a rename or a folder renamed with its number does not`() {
        val warranty = sample("washing-machine-warranty")
        val id = warranty.meta.id!!
        val before = warranty.meta.raw[Filed.KEY]
        assertEquals("2026-11-28T10:04:00+01:00", before)

        apply(Rename(id, "2024-05-18 Klarwasch Hausgeräte - Garantie WM 8000.pdf"))
        assertEquals(before, now(id).meta.raw[Filed.KEY])
        apply(RenameFolder(washer, "55.01 Waschmaschine"))
        assertEquals("50-59 Zuhause/55 Geräte & Garantien/55.01 Waschmaschine", now(id).location.folder)
        assertEquals(before, now(id).meta.raw[Filed.KEY])

        clock.now = Instant.parse("2026-12-01T12:00:00Z")
        apply(Move(id, flat))
        assertEquals("2026-12-01T13:00:00+01:00", now(id).meta.raw[Filed.KEY])
        assertEquals(id, newestFiled().first())

        // Into a folder inside the same ID folder: still where it was filed.
        vault.resolve("$flat/Belege").createDirectories()
        service.sync()
        clock.now = Instant.parse("2026-12-01T14:00:00Z")
        apply(Move(id, "$flat/Belege"))
        assertEquals("2026-12-01T13:00:00+01:00", now(id).meta.raw[Filed.KEY])
    }

    @Test
    fun `a file imported straight into an ID folder is filed when it is added`() {
        val letter = TestPdfs.letter(root.resolve("outside/Brief.pdf"), listOf("Hanse Direktbank", "Zinsen 2026"))
        apply(ImportFile(letter.toString(), bank, "Brief.pdf"))
        val imported = service.snapshot!!.documents.single { it.path == "$bank/Brief.pdf" }
        assertEquals("2026-12-01T10:30:00+01:00", imported.meta.raw["added"])
        assertEquals(imported.meta.raw["added"], imported.meta.raw[Filed.KEY])

        // Into the inbox it is not filed yet.
        apply(ImportFile(letter.toString(), inbox, "Brief.pdf"))
        val waiting = service.snapshot!!.documents.single { it.path == "$inbox/Brief.pdf" }
        assertFalse(Filed.KEY in waiting.meta.raw)
    }

    @Test
    fun `the server writes filed from the journal for documents filed before chiro wrote it`() {
        val lease = sample("lease-contract")
        val fibre = sample("fibre-contract")
        val registration = sample("registration-confirmation")
        val certificate = sample("birth-certificate")
        val early = sample("bachelor-certificate")
        val bank = sample("bank-account-opening")

        fun moved(
            seq: Long,
            ts: String,
            doc: Document,
            from: String,
        ) = JournalEvent(
            seq = seq,
            ts = ts,
            type = JournalEvent.DOCUMENT_MOVED,
            by = "user",
            doc = doc.meta.id,
            from = from,
            to = doc.path,
        )
        val fibreFolder = fibre.location.folder
        val events =
            listOf(
                // Filed from the inbox in the web app before chiro wrote `filed`.
                moved(1, "2026-12-01T08:00:00.123Z", lease, "$inbox/Scan_0042.pdf"),
                // Its ID folder renamed, the number kept: the documents go along unfiled.
                JournalEvent(
                    seq = 2,
                    ts = "2026-12-01T08:05:00.000Z",
                    type = JournalEvent.FOLDER_MOVED,
                    by = "user",
                    from = "$fibreFolder alt",
                    to = fibreFolder,
                ),
                moved(3, "2026-12-01T08:05:00.000Z", fibre, "$fibreFolder alt/${fibre.fileName}"),
                // Renamed where it is.
                moved(4, "2026-12-01T08:06:00.000Z", registration, "${registration.location.folder}/Meldung.pdf"),
                // Filed, then put back into the inbox outside chiro: what it shows now does not count.
                moved(5, "2026-12-01T08:07:00.000Z", certificate, "$inbox/Urkunde.pdf"),
                JournalEvent(
                    seq = 6,
                    ts = "2026-12-01T08:08:00.000Z",
                    type = JournalEvent.DOCUMENT_MOVED,
                    by = "external",
                    doc = certificate.meta.id,
                    from = certificate.path,
                    to = "$inbox/Urkunde.pdf",
                ),
                // Journalled before it was added: `added` says more.
                moved(7, "2026-11-01T08:00:00.000Z", early, "$inbox/Zeugnis.pdf"),
                // It has `filed` already.
                moved(8, "2026-12-01T08:09:00.000Z", bank, "$inbox/Konto.pdf"),
            )
        val journal = vault.resolve("00-09 System/01 Chiro/journal").createDirectories().resolve("2026-12.jsonl")
        val json = Json { explicitNulls = false }
        journal.writeText(events.joinToString("") { json.encodeToString(JournalEvent.serializer(), it) + "\n" })

        val written = service.backfillFiled()
        assertEquals(listOf(JournalEvent.DOCUMENT_METADATA), written.map { it.type })
        assertEquals(lease.meta.id, written.single().doc)
        assertEquals("chiro", written.single().by)
        val notes = Frontmatter.parse(vault.resolve(lease.notesPath!!).readText())!!.data
        assertEquals("2026-12-01T09:00:00+01:00", notes[Filed.KEY])
        for (other in listOf(fibre, registration, certificate, early)) {
            assertFalse(
                Filed.KEY in now(other.meta.id!!).meta.raw,
            )
        }
        assertEquals(bank.meta.raw[Filed.KEY], now(bank.meta.id!!).meta.raw[Filed.KEY])
        // In the journal, and nothing more to do the next time.
        assertTrue(
            Journal(journal.parent).read().any {
                it.type == JournalEvent.DOCUMENT_METADATA &&
                    it.doc == lease.meta.id
            },
        )
        assertEquals(emptyList(), service.backfillFiled())
    }

    /** A clock the test moves on. */
    private class TestClock(
        var now: Instant,
    ) : Clock() {
        override fun instant(): Instant = now

        override fun getZone(): ZoneId = ZoneOffset.UTC

        override fun withZone(zone: ZoneId): Clock = fixed(now, zone)
    }
}
