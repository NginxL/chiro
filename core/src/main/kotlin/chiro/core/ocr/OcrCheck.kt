package chiro.core.ocr

import chiro.core.vault.FolderNote
import chiro.core.vault.Location
import chiro.core.vault.NotesMeta
import org.apache.pdfbox.Loader
import org.apache.pdfbox.pdmodel.PDDocument
import org.apache.pdfbox.text.PDFTextStripper
import java.nio.file.Path

/**
 * Which files chiro OCRs: a PDF with no text layer and no signature, which the
 * OCR'd PDF/A then replaces, and an image, whose text goes into its notes file. A document whose
 * notes say `ocr` already (true or false) is done, and one below a folder note with `ocr: off`
 * gets none.
 */
object OcrCheck {
    enum class Need {
        /** A scan: OCRmyPDF makes a PDF/A with a text layer that replaces it. */
        PDF,

        /** An image: Tesseract reads it, the file stays as it is. */
        IMAGE,
    }

    /** What a file needs, and how many pages OCR reads in it: an image is one. */
    data class Job(
        val need: Need,
        val pages: Int,
    )

    /** What a PDF is, as far as OCR goes. */
    data class PdfInfo(
        val pages: Int,
        val hasText: Boolean,
        val signed: Boolean,
        val encrypted: Boolean,
    ) {
        val isScan get() = !hasText && !signed && !encrypted
    }

    /** Image types Tesseract reads. HEIC is not among them. */
    val IMAGE_EXTENSIONS = setOf("png", "jpg", "jpeg", "tif", "tiff", "webp", "gif", "bmp")

    fun isPdf(name: String) = name.substringAfterLast('.', "").equals("pdf", ignoreCase = true)

    fun isImage(name: String) = name.substringAfterLast('.', "").lowercase() in IMAGE_EXTENSIONS

    /** What [file] needs, given its notes' [meta] (null for a file that has none yet); null for nothing. */
    fun need(
        file: Path,
        meta: NotesMeta? = null,
    ): Need? = job(file, meta)?.need

    /** Like [need], with the number of pages OCR would read. */
    fun job(
        file: Path,
        meta: NotesMeta? = null,
    ): Job? {
        if (meta?.ocr != null || meta?.signed == true) return null
        val name = file.fileName.toString()
        return when {
            isImage(name) -> Job(Need.IMAGE, 1)
            isPdf(name) -> pdf(file)?.takeIf { it.isScan }?.let { Job(Need.PDF, it.pages) }
            else -> null
        }
    }

    /**
     * The folder whose note says `ocr: off` for the vault folder [folder]: itself or one above
     * it, the highest if several do; null when OCR is on there. Like `tier`, it holds for
     * everything below. The inbox is never off: what arrives there gets OCR, wherever it is
     * filed later.
     */
    fun offBy(
        folder: String,
        folderNotes: Map<String, FolderNote>,
    ): String? {
        val location = Location.of(folder)
        if (location.zone != Location.Zone.VAULT) return null
        return location.chain.firstOrNull { folderNotes[it]?.ocrOff == true }
    }

    /** Null when [file] is not a PDF PDFBox can open (damaged, or locked with a password). */
    fun pdf(file: Path): PdfInfo? =
        runCatching {
            Loader.loadPDF(file.toFile()).use { pdf ->
                val signed = pdf.signatureDictionaries.isNotEmpty()
                PdfInfo(pdf.numberOfPages, !pdf.isEncrypted && hasText(pdf), signed, pdf.isEncrypted)
            }
        }.getOrNull()

    /**
     * Whether any page has text, read page by page: a book is done at its first page of text
     * instead of having every page's text pulled out.
     */
    private fun hasText(pdf: PDDocument): Boolean {
        val stripper = PDFTextStripper()
        for (page in 1..pdf.numberOfPages) {
            stripper.startPage = page
            stripper.endPage = page
            if (stripper.getText(pdf).any { !it.isWhitespace() }) return true
        }
        return false
    }
}
