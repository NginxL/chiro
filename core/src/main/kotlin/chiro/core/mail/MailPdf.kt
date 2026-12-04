package chiro.core.mail

import org.apache.pdfbox.cos.COSName
import org.apache.pdfbox.io.IOUtils
import org.apache.pdfbox.pdmodel.PDDocument
import org.apache.pdfbox.pdmodel.PDDocumentInformation
import org.apache.pdfbox.pdmodel.PDDocumentNameDictionary
import org.apache.pdfbox.pdmodel.PDEmbeddedFilesNameTreeNode
import org.apache.pdfbox.pdmodel.PDPage
import org.apache.pdfbox.pdmodel.PDPageContentStream
import org.apache.pdfbox.pdmodel.common.PDRectangle
import org.apache.pdfbox.pdmodel.common.filespecification.PDComplexFileSpecification
import org.apache.pdfbox.pdmodel.common.filespecification.PDEmbeddedFile
import org.apache.pdfbox.pdmodel.font.PDFont
import org.apache.pdfbox.pdmodel.font.PDType0Font
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.util.GregorianCalendar
import java.util.TimeZone

/**
 * A mail printed as a PDF: who it says it is from, when, its subject and the text a reader sees,
 * in one plain font, black on white, with the mail itself attached to the PDF as it came. Text
 * only: no picture, no link a reader's program could follow, nothing of the mail's own layout, so
 * the pages hold nothing chiro did not write. The font draws Latin, Greek and Cyrillic; a
 * character it has no shape for prints as `?`, and the attached original has it.
 */
object MailPdf {
    /** The most lines a printed mail has; the rest is in the attached original. */
    const val MAX_LINES = 6_000

    private const val FONT = "/org/apache/pdfbox/resources/ttf/LiberationSans-Regular.ttf"
    private const val SIZE = 10f
    private const val LEADING = 14f
    private const val MARGIN = 56f
    private const val CUT = "(The mail goes on: the rest is in the attached original.)"
    private const val NO_SHAPE = -1f

    /**
     * Writes [target]: [text] printed line by line, and [original] (the mail as it came) attached
     * under [originalName]. [created] is the date the PDF gives itself: the mail's.
     */
    fun write(
        target: Path,
        text: String,
        original: Path,
        originalName: String,
        created: Instant,
    ) {
        // The attached mail may be tens of megabytes: it waits in a temporary file, not in memory.
        PDDocument(IOUtils.createTempFileOnlyStreamCache()).use { document ->
            val font =
                MailPdf::class.java.getResourceAsStream(FONT)?.use { PDType0Font.load(document, it) }
                    ?: error("The PDF library's font is missing.")
            val sheet = PDRectangle.A4
            val pen = Pen(font, sheet.width - 2 * MARGIN)
            val lines = ArrayList<String>()
            for (line in text.lineSequence()) {
                if (lines.size > MAX_LINES) break
                pen.wrap(line, lines)
            }
            val printed = if (lines.size > MAX_LINES) lines.subList(0, MAX_LINES) + listOf("", CUT) else lines
            val perPage = ((sheet.height - 2 * MARGIN) / LEADING).toInt()
            printed.chunked(perPage).ifEmpty { listOf(emptyList()) }.forEach { chunk ->
                val page = PDPage(sheet).also { document.addPage(it) }
                PDPageContentStream(document, page).use { content ->
                    content.beginText()
                    content.setFont(font, SIZE)
                    content.setLeading(LEADING)
                    content.newLineAtOffset(MARGIN, sheet.height - MARGIN - SIZE)
                    chunk.forEach { line ->
                        if (line.isNotEmpty()) content.showText(line)
                        content.newLine()
                    }
                    content.endText()
                }
            }
            val calendar =
                GregorianCalendar(
                    TimeZone.getTimeZone("UTC"),
                ).apply { timeInMillis = created.toEpochMilli() }
            attach(document, original, originalName, calendar)
            document.documentInformation =
                PDDocumentInformation().apply {
                    producer = "chiro"
                    creationDate = calendar
                    modificationDate = calendar
                }
            document.save(target.toFile())
        }
    }

    private fun attach(
        document: PDDocument,
        original: Path,
        name: String,
        created: GregorianCalendar,
    ) {
        val embedded =
            Files.newInputStream(original).use { PDEmbeddedFile(document, it, COSName.FLATE_DECODE) }.apply {
                subtype = "message/rfc822"
                size = Files.size(original).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
                creationDate = created
            }
        val spec =
            PDComplexFileSpecification().apply {
                file = name
                fileUnicode = name
                embeddedFile = embedded
                embeddedFileUnicode = embedded
            }
        val tree = PDEmbeddedFilesNameTreeNode().apply { names = mapOf(name to spec) }
        document.documentCatalog.names =
            PDDocumentNameDictionary(document.documentCatalog).apply { embeddedFiles = tree }
    }

    /** Lines no wider than the page, in characters the font can draw. One pass over each line, whatever its length. */
    private class Pen(
        private val font: PDFont,
        private val width: Float,
    ) {
        /** A code point's width on the page, asked of the font once; [NO_SHAPE] for one it cannot draw. */
        private val widths = HashMap<Int, Float>()

        private fun width(point: Int): Float? =
            widths
                .getOrPut(point) {
                    runCatching { font.getStringWidth(String(Character.toChars(point))) / 1000f * SIZE }
                        .getOrDefault(NO_SHAPE)
                }.takeIf { it >= 0f }

        /** [line] cut into lines that fit, at a blank where the line has one, and added to [into]. */
        fun wrap(
            line: String,
            into: MutableList<String>,
        ) {
            val current = StringBuilder()
            var used = 0f
            // Where the last blank of the current line is, and how wide the line is up to it.
            var blankAt = -1
            var i = 0
            while (i < line.length) {
                var point = line.codePointAt(i)
                i += Character.charCount(point)
                if (point == '\t'.code || Character.isWhitespace(point)) point = ' '.code
                if (Character.isISOControl(point)) continue
                var wide = width(point)
                if (wide == null) {
                    point = '?'.code
                    wide = width(point) ?: 0f
                }
                if (used + wide > width && current.isNotEmpty()) {
                    if (blankAt >= 0 && point != ' '.code) {
                        // Back to the last blank: the word that does not fit starts the next line.
                        val rest = current.substring(blankAt + 1)
                        into += current.substring(0, blankAt).trimEnd()
                        current.setLength(0)
                        current.append(rest)
                        used = measure(rest)
                        if (used + wide > width && current.isNotEmpty()) {
                            into += current.toString()
                            current.setLength(0)
                            used = 0f
                        }
                    } else {
                        into += current.toString().trimEnd()
                        current.setLength(0)
                        used = 0f
                    }
                    blankAt = -1
                    if (point == ' '.code) continue
                }
                if (point == ' '.code) {
                    if (current.isEmpty()) continue
                    blankAt = current.length
                }
                current.appendCodePoint(point)
                used += wide
            }
            into += current.toString().trimEnd()
        }

        private fun measure(text: String): Float {
            var sum = 0f
            var i = 0
            while (i < text.length) {
                val point = text.codePointAt(i)
                i += Character.charCount(point)
                sum += width(point) ?: 0f
            }
            return sum
        }
    }
}
