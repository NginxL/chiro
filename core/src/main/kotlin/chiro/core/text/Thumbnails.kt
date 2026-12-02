package chiro.core.text

import chiro.core.vault.CacheDir
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.concurrent.Semaphore
import javax.imageio.IIOImage
import javax.imageio.ImageIO
import javax.imageio.ImageWriteParam
import kotlin.io.path.exists
import kotlin.io.path.fileSize
import kotlin.io.path.getLastModifiedTime
import kotlin.io.path.isDirectory
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.io.path.readBytes

/**
 * A document's first page, small, for the web app's tiles and search: a PDF's first
 * page as PDFBox draws it, or a picture scaled down. Drawn once per file content and width and
 * kept in [dir] (`.chiro/thumbs/`) as `<sha256>-w<width>.jpg`; a file chiro cannot draw
 * leaves an empty file, so it is not tried again on every visit.
 */
class Thumbnails(
    private val dir: Path,
) {
    /** What chiro can draw a picture of, by the file's name. */
    enum class Kind { PDF, IMAGE }

    /**
     * The picture of [file] about [width] pixels wide (one of [WIDTHS], the next above), or null
     * when chiro cannot draw one. [hash] is the file's sha256 when the scan has it.
     */
    fun jpeg(
        file: Path,
        kind: Kind,
        width: Int,
        hash: String?,
    ): ByteArray? {
        val w = WIDTHS.firstOrNull { it >= width } ?: WIDTHS.last()
        // Without a hash (hashing off), the file's size and time stand in; the full scan drops those.
        val key = hash ?: "f${file.fileSize()}-${file.getLastModifiedTime().toMillis()}"
        val cached = dir.resolve("$key-w$w.jpg")
        if (cached.exists()) {
            val bytes = runCatching { cached.readBytes() }.getOrNull()
            if (bytes != null) return bytes.takeIf { it.isNotEmpty() }
        }
        val bytes =
            runCatching {
                when (kind) {
                    Kind.PDF -> PdfPages.jpeg(file, 1, w)
                    Kind.IMAGE -> scaled(file, w)
                }
            }.getOrNull()
        runCatching {
            CacheDir.ensure(dir.parent)
            Files.createDirectories(dir)
            val temp = Files.createTempFile(dir, "thumb", ".tmp")
            Files.write(temp, bytes ?: ByteArray(0))
            Files.move(temp, cached, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        }
        return bytes
    }

    /** A picture file scaled to [width] pixels, never larger than it is; null when Java cannot read it. */
    private fun scaled(
        file: Path,
        width: Int,
    ): ByteArray? {
        drawing.acquire()
        try {
            val image = ImageIO.read(file.toFile()) ?: return null
            val scale = minOf(1.0, width.toDouble() / image.width, (width * MAX_RATIO) / image.height)
            val w = (image.width * scale).toInt().coerceAtLeast(1)
            val h = (image.height * scale).toInt().coerceAtLeast(1)
            val out = BufferedImage(w, h, BufferedImage.TYPE_INT_RGB)
            val g = out.createGraphics()
            try {
                g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR)
                g.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY)
                g.color = java.awt.Color.WHITE
                g.fillRect(0, 0, w, h)
                g.drawImage(image, 0, 0, w, h, null)
            } finally {
                g.dispose()
            }
            return jpeg(out)
        } finally {
            drawing.release()
        }
    }

    companion object {
        /** The widths chiro draws: a tile, a tile on a sharp screen, the search's preview. */
        val WIDTHS = listOf(160, 320, 640)
        private const val MAX_RATIO = 3.0
        private val drawing = Semaphore(2)
        private val CACHED = Regex("""^([0-9a-f]{64})-w\d+\.jpg$""")

        fun of(vault: Path): Thumbnails = Thumbnails(vault.resolve(CacheDir.NAME).resolve("thumbs"))

        /** What chiro can draw for a file named [name]; null for anything else. */
        fun kindOf(name: String): Kind? =
            when (name.substringAfterLast('.', "").lowercase()) {
                "pdf" -> Kind.PDF
                "png", "jpg", "jpeg", "gif", "bmp", "tif", "tiff" -> Kind.IMAGE
                else -> null
            }

        /**
         * Deletes the pictures in [cache] of bytes no file in [keep] has any more, and those keyed
         * by size and time. Returns how many it deleted.
         */
        fun prune(
            cache: Path,
            keep: Set<String>,
        ): Int {
            if (!cache.isDirectory()) return 0
            return cache.listDirectoryEntries().count { file ->
                val hash = CACHED.matchEntire(file.name)?.groupValues?.get(1)
                (hash == null || hash !in keep) && runCatching { Files.delete(file) }.isSuccess
            }
        }

        private fun jpeg(image: BufferedImage): ByteArray {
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
    }
}
