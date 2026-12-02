package chiro.core.text

import chiro.core.vault.Document
import chiro.core.vault.Flags
import chiro.core.vault.Frontmatter
import chiro.core.vault.VaultScanner
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.concurrent.atomic.AtomicInteger
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.isDirectory
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.io.path.readText
import kotlin.io.path.reader

/**
 * The searchable text of a document: the PDF's text layer as a reader sees it, without hidden
 * text (never OCR here, that is ingestion's job), a plain text file's text, a Markdown
 * document's body, and its notes file's body, which carries your notes and, for images and for
 * scans OCRmyPDF could not rewrite, the OCR text chiro wrote there. Search, suggestions, the cloud classifier and clients
 * all read this text.
 *
 * With a [pdfCache] (the search index's `.chiro/text/`), a PDF's text is read once per content
 * and check version, `<sha256>-v<version>.txt`; the index is rebuilt after every change. The
 * daily full scan [prune]s what no document needs any more.
 */
class TextExtractor(
    private val root: Path,
    private val pdfCache: Path? = null,
) {
    /** A document's text and, for a PDF, what [PdfInspector] found in it. */
    data class Read(
        val text: String,
        val pdf: PdfInspection? = null,
    ) {
        /**
         * The flags the document calls for: a PDF's check; for any other
         * document, `injection_suspect` when its text aims at a model ([InjectionScanner]).
         */
        val flags: List<String>
            get() =
                pdf?.flags
                    ?: if (InjectionScanner.scan(text).isNotEmpty()) listOf(Flags.INJECTION_SUSPECT) else emptyList()
    }

    private val parses = AtomicInteger()

    /** How many PDFs this extractor has parsed, not taken from the cache: tests check that the cache spares them. */
    val parsed: Int get() = parses.get()

    /** The text alone: from the cache, for a PDF read before. */
    fun extract(document: Document): String = read(document, check = false).text

    /** The text and, for a PDF, its whole check: what ingestion needs to set flags. */
    fun read(document: Document): Read = read(document, check = true)

    /**
     * The first [chars] characters of what [extract] gives: what the suggester learns from a filed
     * document. A PDF's text comes from the cache by [hash], the SHA-256 the scan found,
     * so the PDF itself is not even opened. When the cache lacks it, the PDF is read and cached if
     * [parse] allows it; otherwise the answer is null.
     */
    fun head(
        document: Document,
        chars: Int,
        hash: String?,
        parse: Boolean,
    ): String? {
        val own =
            when {
                document.kind == Document.Kind.MARKDOWN -> bodyOf(document.path)
                isPdf(document.path) -> {
                    val cached = pdfCache?.let { cache -> hash?.let { headOf(cache.resolve(cacheName(it)), chars) } }
                    cached ?: return if (parse) extract(document).take(chars) else null
                }
                isPlainText(document.path) -> plainText(root.resolve(document.path), chars)
                else -> ""
            }
        val notes = if (document.kind == Document.Kind.FILE) document.notesPath?.let { bodyOf(it) } else null
        return listOfNotNull(own, notes).joinToString("\n").trim().take(chars)
    }

    private fun read(
        document: Document,
        check: Boolean,
    ): Read {
        var pdf: PdfInspection? = null
        val text =
            buildString {
                when (document.kind) {
                    Document.Kind.MARKDOWN -> append(bodyOf(document.path))
                    Document.Kind.FILE -> {
                        if (isPdf(document.path)) {
                            val file = root.resolve(document.path)
                            val cached = if (check) null else cached(file)
                            if (cached != null) {
                                append(cached)
                            } else {
                                parses.incrementAndGet()
                                pdf = PdfInspector.inspect(file)
                                pdf?.let { keep(file, it.text) }
                                append(pdf?.text ?: "")
                            }
                        } else if (isPlainText(document.path)) {
                            append(plainText(root.resolve(document.path)))
                        }
                        document.notesPath?.let { append('\n').append(bodyOf(it)) }
                    }
                }
            }.trim()
        return Read(text, pdf)
    }

    private fun cacheFile(file: Path): Path? {
        val cache = pdfCache ?: return null
        val hash = runCatching { VaultScanner.sha256(file) }.getOrNull() ?: return null
        return cache.resolve(cacheName(hash))
    }

    /** At most [chars] characters of a cached text; null when there is none. */
    private fun headOf(
        file: Path,
        chars: Int,
    ): String? = runCatching { prefix(file, chars) }.getOrNull()

    private fun cached(file: Path): String? =
        cacheFile(file)
            ?.takeIf {
                it.exists()
            }?.let { runCatching { it.readText() }.getOrNull() }

    private fun keep(
        file: Path,
        text: String,
    ) {
        val target = cacheFile(file) ?: return
        runCatching {
            target.parent.createDirectories()
            val temp = Files.createTempFile(target.parent, target.fileName.toString(), ".tmp")
            Files.writeString(temp, text)
            Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        }
    }

    companion object {
        private val CACHED = Regex("""^([0-9a-f]{64})-v(\d+)\.txt$""")

        /** The cached text's file name for a PDF with these bytes, read by this version of the check. */
        private fun cacheName(hash: String) = "$hash-v${PdfInspector.VERSION}.txt"

        /** The text read from a PDF with these bytes, as [cache] keeps it; null when none was read. */
        fun cached(
            cache: Path,
            hash: String,
        ): String? =
            cache
                .resolve(cacheName(hash))
                .takeIf { it.exists() }
                ?.let { runCatching { it.readText() }.getOrNull() }

        /**
         * Deletes the texts in [cache] that no document needs: those read by an older version of
         * the check ([PdfInspector.VERSION]), and those of bytes no file in [keep] has any more.
         * Returns how many it deleted.
         */
        fun prune(
            cache: Path,
            keep: Set<String>,
        ): Int {
            if (!cache.isDirectory()) return 0
            return cache.listDirectoryEntries("*.txt").count { file ->
                val match = CACHED.matchEntire(file.name)
                val needed =
                    match != null &&
                        match.groupValues[2] == PdfInspector.VERSION.toString() &&
                        match.groupValues[1] in keep
                !needed && runCatching { Files.delete(file) }.isSuccess
            }
        }
    }

    /** A plain text file's text, UTF-8 (bytes that are not become U+FFFD), at most [limit] characters. */
    private fun plainText(
        file: Path,
        limit: Int = MAX_PLAIN,
    ): String =
        runCatching {
            prefix(file, limit).removePrefix("\uFEFF").replace("\r\n", "\n").trimEnd()
        }.getOrDefault("")

    /** The first [limit] characters of [file], UTF-8; throws when it cannot be read. */
    private fun prefix(
        file: Path,
        limit: Int,
    ): String =
        file.reader().use { reader ->
            val buffer = CharArray(limit)
            var read = 0
            while (read < limit) {
                val n = reader.read(buffer, read, limit - read)
                if (n < 0) break
                read += n
            }
            String(buffer, 0, read)
        }

    private fun bodyOf(path: String): String {
        val text = runCatching { root.resolve(path).readText() }.getOrDefault("")
        val body = runCatching { Frontmatter.parse(text)?.body }.getOrNull() ?: text
        // The embed line names the file, which is indexed as the path already.
        return body.lineSequence().filterNot { it.trim().startsWith("![[") }.joinToString("\n")
    }
}

private fun isPdf(path: String) = path.endsWith(".pdf", ignoreCase = true)

/** Plain text files: read as they are. */
private fun isPlainText(path: String) = path.endsWith(".txt", ignoreCase = true)

/** How much of a plain text file chiro reads: a log of many megabytes is not a document's text. */
private const val MAX_PLAIN = 1_000_000
