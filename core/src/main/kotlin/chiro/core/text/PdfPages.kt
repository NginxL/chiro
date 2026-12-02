package chiro.core.text

import org.apache.pdfbox.Loader
import org.apache.pdfbox.pdmodel.PDPage
import org.apache.pdfbox.rendering.ImageType
import org.apache.pdfbox.rendering.PDFRenderer
import java.io.ByteArrayOutputStream
import java.nio.file.Path
import java.util.concurrent.Semaphore
import javax.imageio.IIOImage
import javax.imageio.ImageIO
import javax.imageio.ImageWriteParam

/**
 * A PDF's pages as pictures, for browsers without a PDF viewer of their own (Chrome on Android
 * shows none, not even in a frame). PDFBox draws a page at the width asked for, within
 * [MAX_WIDTH] and [MAX_HEIGHT] pixels, as a JPEG. Two pages at a time at most, so a phone that
 * scrolls through a long scan cannot take the server's memory.
 */
object PdfPages {
    const val MAX_WIDTH = 1600
    private const val MAX_HEIGHT = 4000
    private val drawing = Semaphore(2)

    /** A page's size in points as it is shown, its rotation applied. */
    data class Size(
        val width: Int,
        val height: Int,
    )

    /** The size of every page, in order. */
    fun sizes(file: Path): List<Size> = Loader.loadPDF(file.toFile()).use { pdf -> pdf.pages.map(::size) }

    /** Page [page] (from 1) as a JPEG about [width] pixels wide; null when the PDF has no such page. */
    fun jpeg(
        file: Path,
        page: Int,
        width: Int,
    ): ByteArray? {
        drawing.acquire()
        try {
            Loader.loadPDF(file.toFile()).use { pdf ->
                if (page !in 1..pdf.numberOfPages) return null
                val size = size(pdf.getPage(page - 1))
                val wanted = width.coerceIn(1, MAX_WIDTH).toFloat()
                val scale = minOf(wanted / size.width, MAX_HEIGHT.toFloat() / size.height)
                val image = PDFRenderer(pdf).renderImage(page - 1, scale, ImageType.RGB)
                val writer = ImageIO.getImageWritersByFormatName("jpeg").next()
                val out = ByteArrayOutputStream()
                ImageIO.createImageOutputStream(out).use { stream ->
                    writer.output = stream
                    val params =
                        writer.defaultWriteParam.apply {
                            compressionMode = ImageWriteParam.MODE_EXPLICIT
                            compressionQuality = 0.85f
                        }
                    writer.write(null, IIOImage(image, null, null), params)
                    writer.dispose()
                }
                return out.toByteArray()
            }
        } finally {
            drawing.release()
        }
    }

    private fun size(page: PDPage): Size {
        val box = page.cropBox
        val turned = page.rotation % 180 != 0
        return Size(
            (if (turned) box.height else box.width).toInt().coerceAtLeast(1),
            (if (turned) box.width else box.height).toInt().coerceAtLeast(1),
        )
    }
}
