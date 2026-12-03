package chiro.core.service

import chiro.core.plan.CreateFolder
import chiro.core.plan.RemoveFolder
import chiro.core.policy.Policies
import chiro.core.text.PdfFlags
import chiro.core.vault.NumberGaps
import chiro.core.vault.Problem
import chiro.core.vault.VaultScanner
import java.nio.file.Path
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.concurrent.CancellationException
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.moveTo
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** The doctor as the CLI and the server run it, and the gaps in the numbers it reports. */
class DoctorTest {
    private val sample = Path.of(System.getProperty("chiro.sampleVault") ?: "../sample-vault")
    private val vault: Path =
        kotlin.io.path.createTempDirectory("chiro-doctor").resolve("vault").also {
            sample.toFile().copyRecursively(it.toFile())
            it.resolve(".chiro").toFile().deleteRecursively()
        }
    private val service = VaultService(vault).also { it.sync() }
    private val category = "50-59 Zuhause/52 Energie & Wasser"
    private val area = "50-59 Zuhause"

    @AfterTest
    fun cleanUp() {
        vault.parent.toFile().deleteRecursively()
    }

    private fun scan() = VaultScanner(vault).scan()

    private fun doctor(
        pdfs: Boolean = false,
        verdicts: PdfFlags.Verdicts? = null,
        cancelled: () -> Boolean = { false },
    ): Doctor.Result {
        val snapshot = scan()
        return Doctor(vault, snapshot, Policies.of(snapshot), pdfs, verdicts, cancelled).check()
    }

    private fun create(vararg folders: String) {
        service.apply(service.propose(folders.map { CreateFolder("$category/$it") }, "user").id)
    }

    @Test
    fun `the sample vault has no gaps`() {
        assertEquals(emptyList(), NumberGaps.of(vault, scan()))
        assertTrue(doctor().notices.none { it.code == Problem.Code.NUMBER_GAP })
    }

    @Test
    fun `free IDs below the highest are one notice for their category, in ranges`() {
        create("52.03 Wasser", "52.07 Gas")
        val gaps = NumberGaps.of(vault, scan())
        assertEquals(1, gaps.size)
        val gap = gaps.single()
        assertEquals(category, gap.folder)
        assertEquals("id", gap.level)
        assertEquals(listOf("52.02", "52.04", "52.05", "52.06"), gap.free)
        assertEquals("free below 52.07: 52.02, 52.04-52.06", gap.message)
        val notice = doctor().notices.single { it.code == Problem.Code.NUMBER_GAP }
        assertEquals(category, notice.path)
        assertTrue(doctor().problems.none { it.code == Problem.Code.NUMBER_GAP }, "a gap is a notice, never a problem")
    }

    @Test
    fun `a free number whose folder chiro deleted says so`() {
        create("52.02 Wasser", "52.03 Gas")
        service.apply(service.propose(listOf(RemoveFolder("$category/52.02 Wasser")), "user").id)
        val gap = NumberGaps.of(vault, scan()).single()
        val day = LocalDate.now(ZoneOffset.UTC)
        assertEquals(mapOf("52.02" to day.toString()), gap.trashed)
        assertEquals("free below 52.03: 52.02 (deleted $day, its note is in the trash)", gap.message)
    }

    @Test
    fun `free categories in an area are a gap too, but x0 and the System area never are`() {
        // 55 moved to 58: 56 and 57 are free below it. 55 is free too, but the starter structure keeps it.
        vault.resolve("$area/55 Geräte & Garantien").moveTo(vault.resolve("$area/58 Geräte & Garantien"))
        // An x0 category and a .00 ID belong to the folder above.
        vault.resolve("$area/50 Verwaltung").createDirectories()
        vault.resolve("$category/52.00 Index").createDirectories()
        val gaps = NumberGaps.of(vault, VaultScanner(vault, verifyHashes = false).scan())
        val gap = gaps.single()
        assertEquals(area, gap.folder)
        assertEquals("category", gap.level)
        assertEquals(listOf("56", "57"), gap.free)
        assertEquals("free below 58: 56-57", gap.message)
    }

    @Test
    fun `numbers the starter structure keeps and those below an area's x9 are no gap`() {
        // The sample vault's 90-99 has 91-95 and 99: 96-98 lie below the catch-all.
        assertTrue(NumberGaps.of(vault, scan()).none { it.folder.startsWith("90-99") })
        // 54 is the starter's, for some countries: free, it is no gap ...
        vault.resolve("$area/54 Rundfunkbeitrag").toFile().deleteRecursively()
        assertTrue(NumberGaps.of(vault, VaultScanner(vault, verifyHashes = false).scan()).none { it.folder == area })
        // ... and 56 is no gap either while 59 is the highest.
        vault.resolve("$area/59 Sonstiges").createDirectories()
        assertTrue(NumberGaps.of(vault, VaultScanner(vault, verifyHashes = false).scan()).none { it.folder == area })
        // A number the starter does not keep, below one that is not x9, is a gap.
        vault.resolve("$area/57 Garten").createDirectories()
        assertEquals(listOf("56"), NumberGaps.of(vault, VaultScanner(vault, verifyHashes = false).scan()).single().free)
    }

    @Test
    fun `the pdf check remembers what it found, by the bytes, and can be cancelled`() {
        val verdicts = PdfFlags.Verdicts(vault.resolve(".chiro/doctor/pdfs.json"))
        val first = doctor(pdfs = true, verdicts = verdicts)
        val flagged = first.notices.single { it.code == Problem.Code.FLAGS_MISSING }
        assertContains(flagged.message, "flags injection_suspect, hidden_text missing")
        assertTrue(vault.resolve(".chiro/doctor/pdfs.json").exists())
        // A second run reads the verdicts and finds the same, without opening a PDF.
        val again = PdfFlags.Verdicts(vault.resolve(".chiro/doctor/pdfs.json"))
        val pdf = scan().documents.first { it.path == flagged.path }
        assertTrue(again.get(scan().hashes.getValue(pdf.path))!!.flags.isNotEmpty())
        assertEquals(first.notices, doctor(pdfs = true, verdicts = again).notices)
        var asked = 0
        assertFailsWith<CancellationException> { doctor(pdfs = true, cancelled = { ++asked > 3 }) }
    }

    @Test
    fun `every kind of finding says what it means and what to do`() {
        assertEquals(Problem.Code.entries.toSet(), Doctor.KINDS.keys)
        assertEquals("Number gap", Doctor.KINDS.getValue(Problem.Code.NUMBER_GAP).label)
        assertTrue(Doctor.KINDS.getValue(Problem.Code.NUMBER_GAP).notice)
    }
}
