package chiro.core.ocr

import chiro.core.service.VaultService
import chiro.core.vault.Document
import chiro.core.vault.Location
import org.apache.pdfbox.pdmodel.PDDocument
import org.apache.pdfbox.pdmodel.PDPage
import org.apache.pdfbox.pdmodel.PDPageContentStream
import org.apache.pdfbox.pdmodel.font.PDType1Font
import org.apache.pdfbox.pdmodel.font.Standard14Fonts
import org.junit.jupiter.api.Assumptions.assumeFalse
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.time.Duration
import kotlin.io.path.createDirectories
import kotlin.io.path.createTempDirectory
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The OCR page's survey: each file is opened once, a visit answers in time, the rest follows. */
class OcrSurveyTest {
    private val sample = Path.of(System.getProperty("chiro.sampleVault") ?: "../sample-vault")
    private val temp: Path = createTempDirectory("chiro-ocr-survey")
    private val vault: Path =
        temp.resolve("vault").also {
            sample.toFile().copyRecursively(it.toFile())
            it.resolve(".chiro").toFile().deleteRecursively()
        }
    private val service = VaultService(vault, embedder = null).also { it.sync() }
    private val filed = setOf(Location.Zone.VAULT)

    @AfterTest
    fun cleanUp() {
        temp.toFile().deleteRecursively()
    }

    private fun key(key: String): Document = service.snapshot!!.documents.single { it.meta.raw["sample"] == key }

    private fun ids(list: List<OcrCandidate>) = list.map { it.document.meta.id }

    /** A PDF of [pages] pages, with a line of text on [textOn] only (1-based), none when null. */
    private fun pdf(
        file: Path,
        pages: Int,
        textOn: Int?,
    ) {
        file.parent.createDirectories()
        PDDocument().use { pdf ->
            for (n in 1..pages) {
                val page = PDPage().also { pdf.addPage(it) }
                if (n == textOn) {
                    PDPageContentStream(pdf, page).use {
                        it.beginText()
                        it.setFont(PDType1Font(Standard14Fonts.FontName.HELVETICA), 12f)
                        it.newLineAtOffset(72f, 700f)
                        it.showText("Kapitel 1")
                        it.endText()
                    }
                }
            }
            pdf.save(file.toFile())
        }
    }

    @Test
    fun `a PDF with text on a later page only has a text layer, one without any is a scan of all its pages`() {
        val book = temp.resolve("book.pdf").also { pdf(it, pages = 40, textOn = 37) }
        val scan = temp.resolve("scan.pdf").also { pdf(it, pages = 4, textOn = null) }
        assertTrue(OcrCheck.pdf(book)!!.hasText)
        assertEquals(null, OcrCheck.job(book))
        assertEquals(OcrCheck.Job(OcrCheck.Need.PDF, 4), OcrCheck.job(scan))
    }

    @Test
    fun `a survey within no time checks nothing new and counts it, the next one without a limit checks it all`() {
        val ocr = VaultOcr(service, OcrTools())
        val quick = ocr.survey(filed, within = Duration.ZERO)
        assertTrue(quick.unchecked > 0)
        assertEquals(emptyList(), quick.candidates + quick.off)

        val full = ocr.survey(filed)
        assertEquals(0, full.unchecked)
        assertContains(ids(full.candidates), key("lease-contract").meta.id)
        assertEquals(listOf(key("birth-certificate").meta.id), ids(full.off))

        // Now everything is known: no time is needed.
        val again = VaultOcr(service, OcrTools()).survey(filed, within = Duration.ZERO)
        assertEquals(0, again.unchecked)
        assertEquals(ids(full.candidates), ids(again.candidates))
        assertEquals(ids(full.off), ids(again.off))
    }

    @Test
    fun `what a file needs is kept in the vault's cache and not read from the file again`() {
        assumeFalse(System.getProperty("os.name").startsWith("Windows"), "file permissions")
        val lease = key("lease-contract")
        val first = VaultOcr(service, OcrTools()).survey(filed)
        assertContains(ids(first.candidates), lease.meta.id)
        val hash = service.snapshot!!.hashes.getValue(lease.path)
        assertContains(vault.resolve(".chiro/ocr-needs.json").readText(), hash)

        // The file can no longer be read: a new survey still knows what it needs.
        val file = vault.resolve(lease.path)
        Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("---------"))
        try {
            val second = VaultOcr(service, OcrTools()).survey(filed, within = Duration.ZERO)
            assertEquals(ids(first.candidates), ids(second.candidates))
        } finally {
            Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-r--r--"))
        }
    }

    @Test
    fun `a PDF whose text chiro has read is not opened to look for a text layer`() {
        val lease = key("lease-contract")
        val hash = service.snapshot!!.hashes.getValue(lease.path)
        val texts = vault.resolve(".chiro/text").createDirectories()
        texts.resolve("$hash-v${chiro.core.text.PdfInspector.VERSION}.txt").writeText("Mietvertrag")
        val survey = VaultOcr(service, OcrTools()).survey(filed)
        assertFalse(lease.meta.id in ids(survey.candidates))
    }
}
