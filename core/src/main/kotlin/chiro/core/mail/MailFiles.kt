package chiro.core.mail

import chiro.core.intake.Capture
import chiro.core.text.NoteText
import chiro.core.vault.FileNames
import jakarta.mail.internet.MimeUtility

/**
 * The limits on one mail, and on one look at a folder. A mail is written by someone chiro does not
 * know: none of its sizes, counts or depths is taken on trust.
 */
data class MailLimits(
    /** The largest mail chiro reads, by the size the server reports and again while its bytes stream. */
    val maxBytes: Long = 50L shl 20,
    /** The most header bytes a mail may start with. */
    val maxHeaderBytes: Long = 1L shl 20,
    /** The most MIME parts in a mail, attached messages' parts among them. */
    val maxParts: Int = 500,
    /** How deep parts may lie in each other. */
    val maxDepth: Int = 20,
    /** How many attached messages may lie in each other: a forward of a forward of a forward. */
    val maxMessages: Int = 3,
    /** The most files chiro takes from one mail. */
    val maxAttachments: Int = 30,
    /** A picture the mail shows inline and that is smaller than this is decoration: a logo, a pixel. */
    val decorationBytes: Long = 100L shl 10,
    /** The most mails one look takes from one folder; the rest wait for the next look. */
    val perRun: Int = 25,
)

/** The names and types of the files a mail brings, made safe before anything is written. */
object MailFiles {
    /**
     * What chiro takes from a mail: the web capture's types without Markdown, whose frontmatter
     * would speak for the document (a title, a date, tags of the sender's choosing).
     */
    val TYPES: Set<String> = Capture.TYPES - "md"

    /** The extension a content type stands for, for a part that came without a usable name. */
    private val BY_CONTENT_TYPE =
        mapOf(
            "application/pdf" to "pdf",
            "image/jpeg" to "jpg",
            "image/jpg" to "jpg",
            "image/png" to "png",
            "image/gif" to "gif",
            "image/webp" to "webp",
            "image/tiff" to "tif",
            "image/heic" to "heic",
            "image/heif" to "heif",
            "text/plain" to "txt",
        )

    private val IMAGES = setOf("png", "jpg", "jpeg", "heic", "heif", "webp", "tif", "tiff", "gif")

    private val EXTENSION = Regex("""\.([A-Za-z0-9]{1,10})$""")
    private val BLANKS = Regex("""\s+""")
    private const val MAX_NAME = 150

    /** A name's length in bytes: file systems count those, and a name of other scripts has three to a character. */
    private const val MAX_NAME_BYTES = 200

    /** What chiro reads of a name a mail gives, before any of the work on it: a megabyte of header is no name. */
    const val MAX_RAW_NAME = 2_000

    fun isImage(extension: String): Boolean = extension.lowercase() in IMAGES

    /** The extension [name] ends with, lower case; null when it has none. */
    fun extension(name: String): String? =
        EXTENSION
            .find(name)
            ?.groupValues
            ?.get(1)
            ?.lowercase()

    /** The extension of [contentType] (`application/pdf; name=…`), when it is a type chiro takes. */
    fun extensionOf(contentType: String?): String? =
        contentType
            ?.substringBefore(';')
            ?.trim()
            ?.lowercase()
            ?.let { BY_CONTENT_TYPE[it] }

    /**
     * A mail's name for a file, made fit to be a file's name: decoded (RFC 2047; RFC 2231 is the
     * mail library's), its last path element only, in NFC, without control characters and without the
     * invisible direction and format characters that make `…fdp.exe` read as `…exe.pdf`. Null when
     * nothing usable is left: the caller names the file itself.
     */
    fun clean(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        val given = raw.take(MAX_RAW_NAME)
        val decoded = runCatching { MimeUtility.decodeText(given) }.getOrDefault(given)
        val last =
            decoded
                .replace('\\', '/')
                .substringAfterLast('/')
                // Line breaks and tabs are blanks first, so the words on both sides stay apart.
                .replace(BLANKS, " ")
                // What no reader sees goes before NFC: taking it out can bring a letter and its accent together.
                .let { FileNames.nfc(seen(it)) }
                .replace(BLANKS, " ")
                .trim()
        // A hidden file's name (`.profile`, `.pdf`) is a dot and a word: no name to keep.
        if (last.startsWith(".") && '.' !in last.trimStart('.')) return null
        var name = last.trimStart('.').trim()
        val ext = extension(name)?.let { name.takeLast(it.length + 1) }.orEmpty()
        if (name.length > MAX_NAME) {
            // Never half of a character that is two: no file can have such a name.
            name = FileNames.whole(name.dropLast(ext.length), MAX_NAME - ext.length).trimEnd(' ', '.') + ext
        }
        while (name.toByteArray(Charsets.UTF_8).size > MAX_NAME_BYTES) {
            // One character less, whole: never half of a pair.
            val stem = name.dropLast(ext.length)
            if (stem.isEmpty()) return null
            name = stem.substring(0, stem.offsetByCodePoints(stem.length, -1)).trimEnd(' ', '.') + ext
        }
        // A name that is only an extension, or only dots and blanks, names nothing.
        val stem = name.substringBeforeLast('.', name).trim(' ', '.')
        // The name becomes the document's title.
        return inert(name).takeIf { stem.isNotEmpty() }
    }

    /** The kinds of character no reader sees, or that are no character at all. */
    private val UNSEEN =
        setOf(
            Character.CONTROL,
            Character.FORMAT,
            Character.LINE_SEPARATOR,
            Character.PARAGRAPH_SEPARATOR,
            Character.PRIVATE_USE,
            Character.SURROGATE,
            Character.UNASSIGNED,
        ).map { it.toInt() }.toSet()

    private val MARKS =
        setOf(
            Character.NON_SPACING_MARK,
            Character.COMBINING_SPACING_MARK,
            Character.ENCLOSING_MARK,
        ).map { it.toInt() }.toSet()

    /** The most marks one letter carries: no writing stacks more, and putting a longer run in order costs its square. */
    private const val MAX_MARKS = 16

    /**
     * [text] without what no reader sees: control characters, the format characters that turn text
     * around or hide in it (direction overrides, zero-width marks), the tag characters that spell
     * words only a program reads, private-use and unassigned characters and halves of a pair. Read
     * by code point: the tag characters lie outside the first plane, where a `Char` is half of one.
     * Of the marks stacked on one letter the first [MAX_MARKS] stay. [lineBreaks] keeps `\n`, for a
     * text of several lines.
     */
    fun seen(
        text: String,
        lineBreaks: Boolean = false,
    ): String {
        val out = StringBuilder(text.length)
        var marks = 0
        var i = 0
        while (i < text.length) {
            val point = text.codePointAt(i)
            i += Character.charCount(point)
            val type = Character.getType(point)
            val kept = if (point == '\n'.code) lineBreaks else type !in UNSEEN
            if (!kept) continue
            // Counted over what stays: a character that is dropped between two marks does not part them.
            if (type in MARKS) {
                if (++marks > MAX_MARKS) continue
            } else {
                marks = 0
            }
            out.appendCodePoint(point)
        }
        return out.toString()
    }

    /** [text] for the head of a notes file, without the opening of a template command ([NoteText.inert]). */
    fun inert(text: String): String = NoteText.inert(text)

    /**
     * Whether a file's first bytes are what its extension says. A program named `invoice.pdf` is not
     * taken as a PDF: it would lie in the vault, and in every mirror, under a name that invites
     * opening it. Plain text must not hold a NUL byte.
     */
    fun looksLike(
        extension: String,
        head: ByteArray,
    ): Boolean {
        fun at(
            offset: Int,
            vararg bytes: Int,
        ) = head.size >= offset + bytes.size && bytes.indices.all { head[offset + it].toInt() and 0xFF == bytes[it] }

        fun ascii(
            offset: Int,
            text: String,
        ) = at(offset, *text.map { it.code }.toIntArray())
        return when (extension.lowercase()) {
            // At the very start, after at most a byte order mark and blanks. PDF readers also take a
            // header further in; so does a file that is something else first and a PDF second.
            "pdf" -> {
                var at = if (at(0, 0xEF, 0xBB, 0xBF)) 3 else 0
                while (at < head.size && at < PDF_LEAD && head[at].toInt() in BLANK_BYTES) at++
                ascii(at, "%PDF-")
            }
            "png" -> at(0, 0x89, 0x50, 0x4E, 0x47)
            "jpg", "jpeg" -> at(0, 0xFF, 0xD8, 0xFF)
            "gif" -> ascii(0, "GIF8")
            "webp" -> ascii(0, "RIFF") && ascii(8, "WEBP")
            "tif", "tiff" -> at(0, 0x49, 0x49, 0x2A, 0x00) || at(0, 0x4D, 0x4D, 0x00, 0x2A)
            // The box that names the kind of file, and a kind that is a picture: a film has the same box.
            "heic", "heif" -> ascii(4, "ftyp") && HEIF_BRANDS.any { ascii(8, it) }
            "txt" -> head.none { it.toInt() == 0 }
            else -> false
        }
    }

    /** How many of a file's first bytes [looksLike] reads. */
    const val HEAD = 1024

    private const val PDF_LEAD = 16
    private val BLANK_BYTES = setOf(0x09, 0x0A, 0x0C, 0x0D, 0x20)

    /** The major brands of HEIF pictures and picture sequences (ISO/IEC 23008-12), HEVC and others. */
    private val HEIF_BRANDS =
        setOf("heic", "heix", "heim", "heis", "hevc", "hevx", "hevm", "hevs", "mif1", "msf1", "heif")
}
