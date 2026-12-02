package chiro.tools.samplevault

import org.apache.pdfbox.Loader
import org.apache.pdfbox.cos.COSArray
import org.apache.pdfbox.cos.COSName
import org.apache.pdfbox.cos.COSString
import org.apache.pdfbox.pdmodel.PDDocument
import org.apache.pdfbox.pdmodel.PDDocumentInformation
import org.apache.pdfbox.pdmodel.PDPage
import org.apache.pdfbox.pdmodel.PDPageContentStream
import org.apache.pdfbox.pdmodel.common.PDRectangle
import org.apache.pdfbox.pdmodel.font.PDFont
import org.apache.pdfbox.pdmodel.font.PDType1Font
import org.apache.pdfbox.pdmodel.font.Standard14Fonts
import org.apache.pdfbox.pdmodel.graphics.image.JPEGFactory
import org.apache.pdfbox.pdmodel.interactive.action.PDActionJavaScript
import org.apache.pdfbox.rendering.ImageType
import org.apache.pdfbox.rendering.PDFRenderer
import java.awt.Color
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.time.LocalDate
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.GregorianCalendar
import java.util.Locale
import java.util.TimeZone
import kotlin.random.Random

object Pdf {
    private val regular = PDType1Font(Standard14Fonts.FontName.HELVETICA)
    private val bold = PDType1Font(Standard14Fonts.FontName.HELVETICA_BOLD)

    /** A born-digital letter with a text layer. */
    fun letter(
        letter: Letter,
        doc: Doc,
    ): ByteArray =
        PDDocument().use { pdf ->
            // An inbox file is dated when it arrived; the letter inside carries its own date.
            LetterLayout(pdf, regular, bold).render(letter, doc.suggestion?.date ?: doc.date, doc.lang)
            if (doc.kind == Kind.JS_PDF) {
                pdf.documentCatalog.openAction =
                    PDActionJavaScript("app.alert('Zum Anzeigen der Rechnung bitte Inhalte aktivieren.');")
            }
            finish(pdf, doc.key, doc.title, doc.date, producer = "chiro sample vault")
        }

    /** The same letter as a scanner would deliver it: page images only, no text layer. */
    fun scan(
        textPdf: ByteArray,
        doc: Doc,
    ): ByteArray =
        Loader.loadPDF(textPdf).use { source ->
            val renderer = PDFRenderer(source)
            val random = Random(doc.key.hashCode())
            PDDocument().use { out ->
                for (i in 0 until source.numberOfPages) {
                    val image = degrade(renderer.renderImageWithDPI(i, 150f, ImageType.GRAY), random)
                    val page = PDPage(PDRectangle.A4)
                    out.addPage(page)
                    val jpeg = JPEGFactory.createFromImage(out, image, 0.7f)
                    PDPageContentStream(out, page).use {
                        it.drawImage(jpeg, 0f, 0f, page.mediaBox.width, page.mediaBox.height)
                    }
                }
                finish(out, doc.key, null, doc.date, producer = "ScanStation 3.2")
            }
        }

    fun pageCount(bytes: ByteArray): Int = Loader.loadPDF(bytes).use { it.numberOfPages }

    private fun finish(
        pdf: PDDocument,
        key: String,
        title: String?,
        date: LocalDate,
        producer: String,
    ): ByteArray {
        val calendar =
            GregorianCalendar(TimeZone.getTimeZone("UTC")).apply {
                timeInMillis = date.atTime(12, 0).toInstant(ZoneOffset.UTC).toEpochMilli()
            }
        pdf.documentInformation =
            PDDocumentInformation().apply {
                this.producer = producer
                this.title = title
                creationDate = calendar
                modificationDate = calendar
            }
        // A fixed document ID keeps the output byte-identical between runs.
        val id = COSString(sha256(key.toByteArray()).copyOf(16))
        pdf.document.trailer.setItem(
            COSName.ID,
            COSArray().apply {
                add(id)
                add(id)
            },
        )
        return ByteArrayOutputStream().also { pdf.save(it) }.toByteArray()
    }

    private fun degrade(
        source: BufferedImage,
        random: Random,
    ): BufferedImage {
        val out = BufferedImage(source.width, source.height, BufferedImage.TYPE_BYTE_GRAY)
        out.createGraphics().apply {
            color = Color.WHITE
            fillRect(0, 0, out.width, out.height)
            setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR)
            rotate(Math.toRadians((random.nextDouble() - 0.5) * 1.4), out.width / 2.0, out.height / 2.0)
            drawImage(source, 0, 0, null)
            dispose()
        }
        val raster = out.raster
        for (y in 0 until out.height) {
            for (x in 0 until out.width) {
                val paper = (raster.getSample(x, y, 0) * 0.93).toInt() + random.nextInt(-6, 7)
                raster.setSample(x, y, 0, paper.coerceIn(0, 255))
            }
        }
        repeat(out.width * out.height / 2500) {
            raster.setSample(random.nextInt(out.width), random.nextInt(out.height), 0, random.nextInt(40, 120))
        }
        return out
    }
}

private class LetterLayout(
    private val pdf: PDDocument,
    private val regular: PDFont,
    private val bold: PDFont,
) {
    private val left = 68f
    private val right = PDRectangle.A4.width - 68f
    private lateinit var stream: PDPageContentStream
    private var y = 0f
    private var footer: List<String> = emptyList()

    fun render(
        letter: Letter,
        date: LocalDate,
        lang: String,
    ) {
        footer = letter.footer
        newPage()
        write(letter.from.name, left, 15f, bold)
        y -= 16f
        letter.from.lines.forEach {
            write(it, left, 8.5f, regular)
            y -= 11f
        }
        y -= 22f
        write((listOf(letter.from.name) + letter.from.lines).joinToString(" · "), left, 6.5f, regular)
        y -= 14f
        (listOf(letter.to.name) + letter.to.lines).forEach {
            write(it, left, 10.5f, regular)
            y -= 13.5f
        }
        y -= 16f
        letter.refs.forEach { (label, value) ->
            writeRight("$label: $value", 9f, regular)
            y -= 12f
        }
        writeRight(dateLine(letter.from, date, lang), 10f, regular)
        y -= 26f
        paragraph(letter.subject, bold, 11.5f)
        y -= 6f
        letter.paragraphs.forEach {
            paragraph(it, regular, 10.5f)
            y -= 7f
        }
        if (letter.table.isNotEmpty()) table(letter.table)
        letter.after.forEach {
            paragraph(it, regular, 10.5f)
            y -= 7f
        }
        if (letter.closing) {
            y -= 4f
            paragraph(if (lang == "de") "Mit freundlichen Grüßen" else "Kind regards", regular, 10.5f)
            y -= 4f
            paragraph(letter.from.name, regular, 10.5f)
        }
        letter.hidden?.let { hidden(it) }
        closePage()
    }

    private fun dateLine(
        from: Party,
        date: LocalDate,
        lang: String,
    ): String =
        if (lang == "de") {
            "${from.city}, ${date.format(DateTimeFormatter.ofPattern("d. MMMM yyyy", Locale.GERMAN))}"
        } else {
            "${from.city}, ${date.format(DateTimeFormatter.ofPattern("d MMMM yyyy", Locale.UK))}"
        }

    private fun paragraph(
        text: String,
        font: PDFont,
        size: Float,
    ) {
        wrap(text, font, size, right - left).forEach {
            ensureSpace()
            write(it, left, size, font)
            y -= size * 1.38f
        }
    }

    private fun table(rows: List<List<String>>) {
        val columns = rows.maxOf { it.size }
        val first = (right - left) * (if (columns > 2) 0.46f else 0.62f)
        val other = if (columns > 1) (right - left - first) / (columns - 1) else 0f
        rows.forEachIndexed { index, row ->
            ensureSpace()
            val font = if (index == 0) bold else regular
            row.forEachIndexed { column, cell ->
                if (column == 0) {
                    write(cell, left, 9.5f, font)
                } else {
                    val end = left + first + other * column
                    write(cell, end - width(cell, font, 9.5f), 9.5f, font)
                }
            }
            if (index == 0) {
                stream.setLineWidth(0.5f)
                stream.moveTo(left, y - 4f)
                stream.lineTo(right, y - 4f)
                stream.stroke()
            }
            y -= 14.5f
        }
        y -= 8f
    }

    private fun hidden(hidden: Hidden) {
        val size = if (hidden.style == Hidden.Style.WHITE) 7f else 1f
        stream.setNonStrokingColor(if (hidden.style == Hidden.Style.WHITE) Color.WHITE else Color.BLACK)
        var line = 64f
        wrap(hidden.text, regular, size, right - left).forEach {
            stream.beginText()
            stream.setFont(regular, size)
            stream.newLineAtOffset(left, line)
            stream.showText(safe(it, regular))
            stream.endText()
            line -= size * 1.3f
        }
        stream.setNonStrokingColor(Color.BLACK)
    }

    private fun ensureSpace() {
        if (y < 100f) {
            closePage()
            newPage()
        }
    }

    private fun newPage() {
        val page = PDPage(PDRectangle.A4)
        pdf.addPage(page)
        stream = PDPageContentStream(pdf, page)
        y = 790f
    }

    private fun closePage() {
        if (footer.isNotEmpty()) {
            var line = 44f
            wrap(footer.joinToString("  ·  "), regular, 7f, right - left).forEach {
                stream.beginText()
                stream.setFont(regular, 7f)
                stream.newLineAtOffset(left, line)
                stream.showText(safe(it, regular))
                stream.endText()
                line -= 9f
            }
        }
        stream.close()
    }

    private fun write(
        text: String,
        x: Float,
        size: Float,
        font: PDFont,
    ) {
        stream.beginText()
        stream.setFont(font, size)
        stream.newLineAtOffset(x, y)
        stream.showText(safe(text, font))
        stream.endText()
    }

    private fun writeRight(
        text: String,
        size: Float,
        font: PDFont,
    ) = write(text, right - width(text, font, size), size, font)

    private fun width(
        text: String,
        font: PDFont,
        size: Float,
    ): Float = font.getStringWidth(safe(text, font)) / 1000f * size

    private fun wrap(
        text: String,
        font: PDFont,
        size: Float,
        maxWidth: Float,
    ): List<String> {
        val lines = mutableListOf<String>()
        var current = ""
        for (word in text.split(' ')) {
            val candidate = if (current.isEmpty()) word else "$current $word"
            if (width(candidate, font, size) <= maxWidth || current.isEmpty()) {
                current = candidate
            } else {
                lines += current
                current = word
            }
        }
        if (current.isNotEmpty()) lines += current
        return lines
    }

    /** Standard 14 fonts only cover WinAnsi; drop anything else rather than fail. */
    private fun safe(
        text: String,
        font: PDFont,
    ): String = text.filter { ch -> runCatching { font.encode(ch.toString()) }.isSuccess }
}
