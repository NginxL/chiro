package chiro.core.mail

import org.apache.pdfbox.Loader
import org.apache.pdfbox.pdmodel.PDDocumentNameDictionary
import org.apache.pdfbox.text.PDFTextStripper
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import kotlin.io.path.createTempDirectory
import kotlin.io.path.writeText
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** A mail printed as a PDF: its text on plain pages, and the mail itself attached as it came. */
class MailPdfTest {
    private val temp: Path = createTempDirectory("chiro-mail-pdf")
    private val sent = Instant.parse("2026-11-30T08:14:00Z")

    @AfterTest
    fun cleanUp() {
        temp.toFile().deleteRecursively()
    }

    private fun print(
        text: String,
        original: String = "From: rechnung@stadtwerke-musterstadt.example\r\nSubject: Rechnung\r\n\r\nText\r\n",
    ): Path {
        val eml = temp.resolve("mail.eml").also { it.writeText(original) }
        return temp.resolve("Mail.pdf").also { MailPdf.write(it, text, eml, "Rechnung.eml", sent) }
    }

    private fun textOf(pdf: Path): String = Loader.loadPDF(pdf.toFile()).use { PDFTextStripper().getText(it) }

    @Test
    fun `the text is on the page, and the mail is attached to the PDF as it came`() {
        val from = "From: rechnung@stadtwerke-musterstadt.example"
        val original = "$from\r\nSubject: Rechnung\r\n\r\nGrüße aus Musterstadt\r\n"
        val pdf = print("$from\nSubject: Ihre Rechnung\n\nGrüße aus Musterstadt, Straße 5 – 84,20 €", original)
        val read = textOf(pdf)
        assertTrue("Subject: Ihre Rechnung" in read && "Grüße aus Musterstadt, Straße 5 – 84,20 €" in read, read)
        Loader.loadPDF(pdf.toFile()).use { document ->
            assertEquals(1, document.numberOfPages)
            assertEquals("chiro", document.documentInformation.producer)
            assertEquals(sent.toEpochMilli(), document.documentInformation.creationDate.timeInMillis)
            val files = PDDocumentNameDictionary(document.documentCatalog).embeddedFiles.names
            assertEquals(setOf("Rechnung.eml"), files.keys)
            val embedded = files.getValue("Rechnung.eml").embeddedFile
            assertEquals("message/rfc822", embedded.subtype)
            assertContentEquals(original.toByteArray(), embedded.toByteArray())
        }
    }

    @Test
    fun `long lines are wrapped at blanks, long words where the page ends, and nothing is lost`() {
        val words = (1..400).joinToString(" ") { "Wort$it" }
        val read = textOf(print(words + "\n\n" + "x".repeat(3000)))
        assertEquals((1..400).map { "Wort$it" }, read.split(Regex("\\s+")).filter { it.startsWith("Wort") })
        assertEquals(3000, read.count { it == 'x' })
        assertTrue(read.lines().none { it.length > 140 }, "no line runs off the page")
    }

    @Test
    fun `a character the font cannot draw prints as a question mark`() {
        val read = textOf(print("Gruß 你好 \uD83D\uDCF7 Привет ελληνικά\ttab"))
        assertTrue("Gruß ?? ? Привет ελληνικά tab" in read, read)
    }

    @Test
    fun `a mail of many pages ends where the limit is, and a megabyte without a blank is printed in one pass`() {
        val pdf = print((1..(MailPdf.MAX_LINES + 500)).joinToString("\n") { "Zeile $it" })
        Loader.loadPDF(pdf.toFile()).use { document ->
            assertTrue(document.numberOfPages in 100..130, "${document.numberOfPages} pages")
            val last = PDFTextStripper().apply { startPage = document.numberOfPages }.getText(document)
            assertTrue("The mail goes on: the rest is in the attached original." in last, last)
        }
        // Measured from the start for every cut, this would take hours.
        assertTrue(Files.size(print("y".repeat(1_000_000))) > 0)
    }
}
