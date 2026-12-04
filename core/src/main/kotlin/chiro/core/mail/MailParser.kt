package chiro.core.mail

import chiro.core.vault.FileNames
import chiro.core.vault.VaultScanner
import jakarta.mail.Message
import jakarta.mail.Multipart
import jakarta.mail.Part
import jakarta.mail.Session
import jakarta.mail.internet.ContentType
import jakarta.mail.internet.InternetAddress
import jakarta.mail.internet.MimeBodyPart
import jakarta.mail.internet.MimeMessage
import jakarta.mail.internet.MimePart
import jakarta.mail.internet.MimeUtility
import jakarta.mail.util.SharedFileInputStream
import java.io.BufferedInputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.Path
import java.text.Normalizer
import java.time.Instant
import java.util.Properties
import kotlin.io.path.exists
import kotlin.io.path.name

/** A file chiro may take from a mail, written into the mail's staging folder. */
data class MailFile(
    /** Its name in the staging folder: the mail's own name for it, made safe ([MailFiles.clean]). */
    val name: String,
    val file: Path,
    val sha256: String,
    /** The name as the mail gave it, decoded but not cleaned: what the injection patterns read. */
    val givenName: String?,
)

/** A part of a mail chiro did not take, and why. */
data class MailLeft(
    val name: String,
    val reason: String,
)

/**
 * A mail's own text as its parts give it, not yet read as text: what a mail program shows its
 * reader, and the alternatives it holds and does not show (the plain text beside an HTML part).
 */
data class MailBody(
    val shown: List<Text>,
    val unseen: List<Text>,
    /** Whether a part was cut, or left out, at the limit of what chiro reads of a mail's text. */
    val cut: Boolean = false,
) {
    data class Text(
        val html: Boolean,
        val text: String,
    )
}

/** A mail as chiro reads it: who it says it is from, and the files it brings. */
data class ParsedMail(
    /** The `Message-ID` header, trimmed; null when the mail has none. */
    val messageId: String?,
    /**
     * The addresses in `From` that can be read, lower case, for showing them. Not verified by
     * anything: any sender can write any address. Who the mail is from is [sender].
     */
    val from: List<String>,
    val subject: String?,
    /** The `Date` header; null when it is missing or cannot be read. */
    val date: Instant?,
    val files: List<MailFile>,
    val left: List<MailLeft>,
    /** Small inline pictures left out as decoration. */
    val decoration: Int = 0,
    /** The addresses in `To` and in `Cc`, lower case. */
    val to: List<String> = emptyList(),
    val cc: List<String> = emptyList(),
    /** The mail's own text, when it was asked for. */
    val body: MailBody? = null,
    /** The one address the mail says it is from ([MailParser.sender]); null for none, several or a `From` that says more. */
    val sender: String? = null,
)

/** A mail chiro does not take apart at all: it is past a limit, or not a mail. */
class MailRefused(
    val why: Why,
    message: String,
) : Exception(message) {
    enum class Why(
        /** The audit record's `error`. */
        val wire: String,
    ) {
        TOO_LARGE("too large"),
        TOO_MANY_PARTS("too many parts"),
        UNREADABLE("unreadable"),
    }
}

/**
 * Takes a mail apart: a raw message in a file, its attachments written into a staging folder.
 * Nothing in the mail is trusted. The limits ([MailLimits]) hold before the mail library sees the
 * bytes (a first pass over the file counts what could be parts) and again while it walks them; a
 * file's name and type are decided here, not by the mail; nothing is unpacked, rendered or fetched.
 */
class MailParser(
    private val limits: MailLimits = MailLimits(),
) {
    private val session: Session = Session.getInstance(Properties())

    /**
     * [raw] taken apart, its files written into [into] (an empty folder of this mail's own).
     * [withBody] also reads the mail's own text, for a mail that becomes a document itself.
     */
    fun parse(
        raw: Path,
        into: Path,
        withBody: Boolean = false,
    ): ParsedMail {
        val size = Files.size(raw)
        if (size > limits.maxBytes) throw tooLarge()
        val budget = Budget()
        Files.newInputStream(raw).use { prescan(it, budget) }
        val walk = Walk(into, budget)
        try {
            SharedFileInputStream(raw.toFile()).use { stream ->
                val message = MimeMessage(session, stream)
                val texts = if (withBody) Texts() else null
                walk.part(message, depth = 0, messages = 0, body = texts)
                return ParsedMail(
                    messageId = header(message, "Message-ID")?.trim()?.ifEmpty { null },
                    from = from(message),
                    subject = subject(message),
                    date = runCatching { message.sentDate?.toInstant() }.getOrNull(),
                    files = walk.files,
                    left = walk.left,
                    decoration = walk.decoration,
                    to = addresses(runCatching { message.getHeader("To", ",") }.getOrNull()),
                    cc = addresses(runCatching { message.getHeader("Cc", ",") }.getOrNull()),
                    body = texts?.let { MailBody(it.shown, it.unseen, walk.bodyCut) },
                    sender = sender(runCatching { message.getHeader("From", ",") }.getOrNull()),
                )
            }
        } catch (e: MailRefused) {
            throw e
        } catch (e: Exception) {
            // A structure the library cannot read at all. Never the exception's text: it may quote the mail.
            throw MailRefused(MailRefused.Why.UNREADABLE, "chiro cannot read this mail's structure.")
        } catch (e: StackOverflowError) {
            throw MailRefused(MailRefused.Why.TOO_MANY_PARTS, "This mail's parts are nested too deep.")
        }
    }

    private fun tooLarge() =
        MailRefused(MailRefused.Why.TOO_LARGE, "A mail may have at most ${limits.maxBytes shr 20} MiB.")

    private fun tooManyParts() =
        MailRefused(MailRefused.Why.TOO_MANY_PARTS, "A mail may have at most ${limits.maxParts} parts.")

    /**
     * A first pass over the bytes, before the mail library builds anything from them. The library
     * makes an object for every part and for every header line as soon as it is asked for a mail's
     * structure, so a mail built for it (millions of empty parts, or of header lines) would fill the
     * memory before any limit of the walk is reached. Counted here, as the library reads them:
     *
     * - lines that could start a part. A part starts with a line of `--` and its boundary, so a mail
     *   with more such lines than [MailLimits.maxParts] allows (with room for the dashes of
     *   signatures and tables in a text) is refused;
     * - what could be headers: the block the mail starts with, at most [MailLimits.maxHeaderBytes],
     *   and what follows each such line up to the next empty one, in bytes and in lines.
     *
     * A line ends as the library ends one: with LF, with CR, with CR LF, or with CR CR LF, which
     * some programs write and the library reads as one line end. Read as two, the second would
     * look like the empty line that ends the headers, and every line after it would go uncounted.
     *
     * The header lines of a mail and of the mails attached to it are counted together ([budget]):
     * each attached mail is passed again, and its lines are no cheaper than the outer mail's.
     */
    private fun prescan(
        input: InputStream,
        budget: Budget,
    ) {
        var top = true
        var inHeader = true
        var topBytes = 0L
        var lineLength = 0L
        var dashes = 0
        val stream = input as? BufferedInputStream ?: BufferedInputStream(input, 1 shl 16)
        while (true) {
            val b = stream.read()
            if (b < 0) break
            if (inHeader) {
                if (top) topBytes++ else budget.partHeaderBytes++
                if (topBytes > limits.maxHeaderBytes ||
                    budget.partHeaderBytes > MAX_PART_HEADER_BYTES
                ) {
                    throw headersTooLarge()
                }
            }
            if (b == '\n'.code || b == '\r'.code) {
                if (b == '\r'.code) {
                    // CR LF and CR CR LF are one line end; a CR before anything else is one by itself.
                    stream.mark(2)
                    var next = stream.read()
                    if (next == '\r'.code) next = stream.read()
                    if (next != '\n'.code) stream.reset()
                }
                if (inHeader && ++budget.headerLines > MAX_HEADER_LINES) throw headersTooLarge()
                when {
                    dashes == 2 -> {
                        if (++budget.boundaryLines > limits.maxParts * BOUNDARY_ROOM) throw tooManyParts()
                        // What follows a boundary is a part's headers, up to the next empty line.
                        top = false
                        inHeader = true
                    }
                    lineLength == 0L -> {
                        top = false
                        inHeader = false
                    }
                }
                lineLength = 0
                dashes = 0
            } else {
                if (lineLength < 2 && b == '-'.code && dashes.toLong() == lineLength) dashes++
                lineLength++
            }
        }
    }

    /** What the first passes over one mail have counted, the mails attached to it included. */
    private class Budget {
        var headerLines = 0L
        var partHeaderBytes = 0L
        var boundaryLines = 0L
    }

    private fun headersTooLarge() = MailRefused(MailRefused.Why.TOO_LARGE, "This mail's headers are too large.")

    private fun header(
        part: Part,
        name: String,
    ): String? = runCatching { part.getHeader(name)?.firstOrNull() }.getOrNull()

    private fun from(message: MimeMessage): List<String> =
        addresses(runCatching { message.getHeader("From", ",") }.getOrNull())

    private fun subject(message: MimeMessage): String? {
        // Cut before anything is decoded: a subject is a line, and the header may be a megabyte.
        val raw = header(message, "Subject")?.take(MAX_RAW_SUBJECT) ?: return null
        val decoded = runCatching { MimeUtility.decodeText(MimeUtility.unfold(raw)) }.getOrDefault(raw)
        return decoded
            .replace(Regex("""\s+"""), " ")
            // In NFC before anything is made of it: a character that only becomes markup when a
            // later step puts the text in order (a Greek accent that is a backtick then) is that
            // markup from here on.
            .let { Normalizer.normalize(MailFiles.seen(it), Normalizer.Form.NFC) }
            .replace(Regex("""\s+"""), " ")
            .trim()
            .let { FileNames.whole(it, MAX_SUBJECT) }
            // It is the title of the mail's documents and stands in their notes files' heads.
            .let { MailFiles.inert(it) }
            .ifEmpty { null }
    }

    /** The text parts of a mail, or of one branch of it, as the walk finds them. */
    private class Texts {
        val shown = mutableListOf<MailBody.Text>()
        val unseen = mutableListOf<MailBody.Text>()

        /**
         * Of the forms a mail offers of one text ([choices], a `multipart/alternative`), the one a
         * mail program shows: the HTML when there is one, else the last that has text. The others
         * are in the mail and before no reader's eyes.
         */
        fun choose(choices: List<Texts>) {
            val pick =
                choices.lastOrNull { c -> c.shown.any { it.html } } ?: choices.lastOrNull { it.shown.isNotEmpty() }
            for (choice in choices) {
                if (choice === pick) shown += choice.shown else unseen += choice.shown
                unseen += choice.unseen
            }
        }
    }

    /** One walk over a mail's parts, counting what it sees against the limits. */
    private inner class Walk(
        private val into: Path,
        private val budget: Budget,
    ) {
        val files = mutableListOf<MailFile>()
        val left = mutableListOf<MailLeft>()
        var decoration = 0
        var bodyCut = false
        private var parts = 0
        private var written = 0L
        private var unnamed = 0
        private var bodyBytes = 0L
        private var bodyParts = 0

        /** [body] collects the mail's own text; null where it is not wanted, as inside an attached mail. */
        fun part(
            part: Part,
            depth: Int,
            messages: Int,
            body: Texts? = null,
        ) {
            if (++parts > limits.maxParts) throw tooManyParts()
            if (depth > limits.maxDepth) {
                throw MailRefused(MailRefused.Why.TOO_MANY_PARTS, "This mail's parts are nested too deep.")
            }
            when {
                isType(part, "multipart/*") -> {
                    // Parts inside an encoding were not counted by the first pass, and no mail program sends them.
                    if (encoded(part)) return leave("a part of the mail", "its parts are hidden in an encoding")
                    // A part the library cannot take apart is left; the rest of the mail is still read.
                    val multipart = content<Multipart>(part) ?: return leave("a part of the mail", "could not be read")
                    val count =
                        runCatching { multipart.count }.getOrNull()
                            ?: return leave("a part of the mail", "could not be read")
                    if (parts + count > limits.maxParts) throw tooManyParts()
                    val choices =
                        if (body != null &&
                            isType(part, "multipart/alternative")
                        ) {
                            mutableListOf<Texts>()
                        } else {
                            null
                        }
                    for (i in 0 until count) {
                        val child = runCatching { multipart.getBodyPart(i) }.getOrNull() ?: continue
                        part(child, depth + 1, messages, choices?.let { Texts().also(it::add) } ?: body)
                    }
                    if (choices != null) body?.choose(choices)
                }
                isType(part, "message/rfc822") -> {
                    val name = nameOf(part) ?: "an attached mail"
                    if (messages >= limits.maxMessages) {
                        return leave(name, "an attached mail nested deeper than ${limits.maxMessages}")
                    }
                    if (encoded(part)) return leave(name, "an attached mail hidden in an encoding")
                    // The attached mail's own headers and parts, counted as the outer mail's were.
                    val bytes = raw(part) ?: return leave(name, "could not be read")
                    bytes.use { prescan(it, budget) }
                    val inner = content<Message>(part) ?: return leave(name, "could not be read")
                    // An attached mail's text is its own, not this mail's: a reader opens it to see it.
                    part(inner, depth + 1, messages + 1, body = null)
                }
                else -> leaf(part, body)
            }
        }

        /**
         * The text of [part], a `text/plain` or `text/html` part of the mail's own text: at most
         * [MAX_BODY_BYTES] of all such parts together, in the character set the part names.
         */
        private fun text(
            part: Part,
            html: Boolean,
        ): MailBody.Text? {
            val room = MAX_BODY_BYTES - bodyBytes
            if (room <= 0 || bodyParts >= MAX_BODY_PARTS) {
                bodyCut = true
                return null
            }
            val read =
                runCatching { part.inputStream.use { it.readNBytes(room.toInt() + 1) } }.getOrNull() ?: return null
            val bytes = if (read.size > room) read.copyOf(room.toInt()).also { bodyCut = true } else read
            bodyBytes += bytes.size
            bodyParts++
            val named =
                runCatching {
                    ContentType(
                        part.contentType,
                    ).getParameter("charset")?.let { Charset.forName(MimeUtility.javaCharset(it)) }
                }.getOrNull()?.takeIf { readable(it) }
            return MailBody.Text(html, decode(bytes, named)).takeIf { it.text.isNotBlank() }
        }

        /**
         * Whether [charset] is one mail programs read. The JVM knows hundreds more (EBCDIC among
         * them): text in one of those is garbage to a reader of the mail and words to chiro, so it
         * is read as a reader's program would, as if no character set were named.
         */
        private fun readable(charset: Charset): Boolean {
            val name = charset.name().lowercase()
            return name in CHARSETS || CHARSET_FAMILIES.any { name.startsWith(it) }
        }

        /** [bytes] as text: in the [named] character set, else UTF-8, else (not UTF-8 after all) Latin-1. */
        private fun decode(
            bytes: ByteArray,
            named: Charset?,
        ): String {
            val charset = named ?: Charsets.UTF_8
            return runCatching {
                charset
                    .newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes))
                    .toString()
            }.getOrElse { String(bytes, if (named == null) Charsets.ISO_8859_1 else charset) }
        }

        private inline fun <reified T> content(part: Part): T? = runCatching { part.content as? T }.getOrNull()

        /**
         * Whether [part] says its content is encoded (base64, quoted-printable, anything but the
         * three ways of saying "as it is"). Asked of every header of that name: a mail may have two.
         */
        private fun encoded(part: Part): Boolean {
            val said = runCatching { part.getHeader("Content-Transfer-Encoding") }.getOrNull() ?: return false
            return said.any { it.trim().substringBefore(' ').lowercase() !in AS_IT_IS }
        }

        /** The bytes of [part]'s content as they lie in the mail. */
        private fun raw(part: Part): InputStream? =
            runCatching {
                when (part) {
                    is MimeBodyPart -> part.rawInputStream
                    is MimeMessage -> part.rawInputStream
                    else -> null
                }
            }.getOrNull()

        private fun isType(
            part: Part,
            type: String,
        ): Boolean = runCatching { part.isMimeType(type) }.getOrDefault(false)

        private fun nameOf(part: Part): String? = runCatching { part.fileName }.getOrNull()?.let { MailFiles.clean(it) }

        private fun leaf(
            part: Part,
            body: Texts?,
        ) {
            // The type goes into what chiro writes down of a part it leaves: only if it reads as a type.
            val contentType =
                runCatching { part.contentType }
                    .getOrNull()
                    ?.substringBefore(';')
                    ?.trim()
                    ?.lowercase()
                    ?.takeIf { CONTENT_TYPE.matches(it) }
                    .orEmpty()
            val given = runCatching { part.fileName }.getOrNull()?.take(MailFiles.MAX_RAW_NAME)
            val disposition = runCatching { part.disposition }.getOrNull()?.lowercase()
            val attachment = disposition == Part.ATTACHMENT
            val cleaned = MailFiles.clean(given)
            // The mail's own text, and what belongs to its transport: never a document of their own.
            if (cleaned == null && !attachment && (contentType.startsWith("text/") || contentType in SILENT)) {
                if (body != null && (contentType == "text/plain" || contentType == "text/html")) {
                    text(part, html = contentType == "text/html")?.let { body.shown += it }
                }
                return
            }
            if (contentType in SILENT) return
            val named = cleaned?.let { MailFiles.extension(it) }
            val extension = named ?: MailFiles.extensionOf(contentType)
            val shown = cleaned ?: "an unnamed ${contentType.ifEmpty { "part" }}"
            when {
                contentType == "text/calendar" || named == "ics" -> return leave(shown, "a calendar invite")
                extension == null || extension !in MailFiles.TYPES -> {
                    val what = named ?: contentType.ifEmpty { "unknown" }
                    val reason =
                        if (named in ARCHIVES) {
                            "an archive, which chiro never unpacks (.$named)"
                        } else {
                            "not a type chiro takes ($what)"
                        }
                    return leave(shown, reason)
                }
            }
            val contentId = runCatching { (part as? MimePart)?.contentID }.getOrNull()
            val inline = !attachment && (disposition == Part.INLINE || contentId != null)
            val (name, target) =
                try {
                    val free =
                        free(
                            cleaned?.let { if (named == null) "$it.$extension" else it }
                                ?: "attachment-${unnamed + 1}.$extension",
                        )
                    free to into.resolve(free)
                } catch (e: InvalidPathException) {
                    // Whatever is left in a name that no file can have: this part is left, the mail is read on.
                    return leave(shown, "its name is none a file can have")
                }
            val size =
                try {
                    part.inputStream.use { write(it, target) }
                } catch (e: MailRefused) {
                    runCatching { Files.deleteIfExists(target) }
                    throw e
                } catch (e: Exception) {
                    runCatching { Files.deleteIfExists(target) }
                    return leave(shown, "could not be read")
                }
            when {
                size == 0L -> {
                    Files.deleteIfExists(target)
                    leave(shown, "empty")
                }
                inline && MailFiles.isImage(extension) && size < limits.decorationBytes -> {
                    Files.deleteIfExists(target)
                    decoration++
                }
                !MailFiles.looksLike(extension, head(target)) -> {
                    Files.deleteIfExists(target)
                    leave(shown, "its content is not what .$extension says")
                }
                else -> {
                    val sha = VaultScanner.sha256(target)
                    if (files.any { it.sha256 == sha }) {
                        // The same bytes twice in one mail: one document.
                        Files.deleteIfExists(target)
                    } else if (files.size >= limits.maxAttachments) {
                        // Past a limit a mail is not taken apart, and not taken by halves: it stays
                        // where it is, whole. Counted here, of the files that would be documents.
                        Files.deleteIfExists(target)
                        throw MailRefused(
                            MailRefused.Why.TOO_MANY_PARTS,
                            "This mail has more than ${limits.maxAttachments} attachments.",
                        )
                    } else {
                        if (cleaned == null) unnamed++
                        files += MailFile(name, target, sha, given)
                    }
                }
            }
        }

        private fun leave(
            name: String,
            reason: String,
        ) {
            if (left.size < MAX_LEFT) {
                left += MailLeft(FileNames.whole(name, MAX_LEFT_TEXT), FileNames.whole(reason, MAX_LEFT_TEXT))
            }
        }

        /** [name], or `name (2).ext` when the mail has two files of that name. */
        private fun free(name: String): String {
            if (!into.resolve(name).exists() && files.none { it.name.equals(name, ignoreCase = true) }) return name
            val stem = name.substringBeforeLast('.', name)
            val ext = name.substringAfterLast('.', "").let { if (it.isEmpty() || it == name) "" else ".$it" }
            var n = 2
            while (true) {
                val next = "$stem ($n)$ext"
                if (!into.resolve(next).exists() && files.none { it.name.equals(next, ignoreCase = true) }) return next
                n++
            }
        }

        /** Copies a part's decoded bytes into [target]; all files of a mail together stay within [MailLimits.maxBytes]. */
        private fun write(
            input: InputStream,
            target: Path,
        ): Long {
            require(target.parent == into && target.name == target.fileName.toString())
            var size = 0L
            Files.newOutputStream(target).use { out ->
                val buffer = ByteArray(1 shl 16)
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    size += n
                    written += n
                    if (written > limits.maxBytes) throw tooLarge()
                    out.write(buffer, 0, n)
                }
            }
            return size
        }

        private fun head(file: Path): ByteArray = Files.newInputStream(file).use { it.readNBytes(MailFiles.HEAD) }
    }

    companion object {
        /** A subject is a line, not a text. */
        const val MAX_SUBJECT = 200
        private const val MAX_RAW_SUBJECT = 4_000

        /** The most addresses chiro reads from one header. */
        private const val MAX_ADDRESSES = 50

        /** What chiro writes down of a part it left: its name and the reason, each a line. */
        private const val MAX_LEFT_TEXT = 200

        /** A content type as a mail may name one: `application/pdf`. Anything else is no type. */
        private val CONTENT_TYPE = Regex("""[a-z0-9][a-z0-9!#$&^_.+-]{0,63}/[a-z0-9][a-z0-9!#$&^_.+-]{0,63}""")

        /** The most parts chiro names as left, per mail. */
        private const val MAX_LEFT = 50

        /** What chiro reads of a mail's own text: all its text parts together, and how many of them. */
        private const val MAX_BODY_BYTES = 4L shl 20
        private const val MAX_BODY_PARTS = 20

        /** Lines of dashes a text may hold beside its parts' boundaries, per allowed part. */
        private const val BOUNDARY_ROOM = 20L

        /**
         * What may follow lines of dashes as possible headers, in a whole mail: far more than the
         * headers of [MailLimits.maxParts] parts need, and little enough to hold in memory. A text
         * with a line of dashes and no empty line after it for this long is refused with them.
         */
        private const val MAX_PART_HEADER_BYTES = 8L shl 20
        private const val MAX_HEADER_LINES = 50_000L

        /** The character sets of mail, by their names in the JVM, lower case. */
        private val CHARSETS =
            setOf(
                "utf-8",
                "us-ascii",
                "utf-16",
                "utf-16be",
                "utf-16le",
                "koi8-r",
                "koi8-u",
                "shift_jis",
                "windows-31j",
                "euc-jp",
                "iso-2022-jp",
                "euc-kr",
                "iso-2022-kr",
                "gb2312",
                "gbk",
                "gb18030",
                "big5",
                "big5-hkscs",
                "tis-620",
                "x-windows-874",
                "x-macroman",
            )
        private val CHARSET_FAMILIES = listOf("iso-8859-", "windows-125")

        /** A `Content-Transfer-Encoding` that changes nothing. */
        private val AS_IT_IS = setOf("7bit", "8bit", "binary", "")

        private val ADDRESS = Regex("""[^\s@<>"]{1,64}@[^\s@<>"]{1,255}""")

        /**
         * The addresses an address header names that can be read, lower case; none when it cannot
         * be read as addresses. For showing who a mail names: what cannot be read is left out, so
         * this never says who a mail is from ([sender]).
         */
        fun addresses(header: String?): List<String> {
            if (header.isNullOrBlank()) return emptyList()
            return runCatching { InternetAddress.parseHeader(header, false) }
                .getOrNull()
                .orEmpty()
                .take(MAX_ADDRESSES)
                .mapNotNull(::readable)
        }

        /**
         * The one address a `From` header names, lower case: the header names one mailbox and
         * nothing else. Null when it names none or several, and when it lists anything beside an
         * address chiro can read: a group (`Kunden:;`), an empty `<>`, a name in quotation marks
         * before the `@`, a second `From` line. Leaving such a part out and taking the rest would
         * make chiro's sender one a mail program does not show, and one the provider's check of
         * the sender may not have been about.
         */
        fun sender(header: String?): String? {
            if (header.isNullOrBlank() || !alone(header)) return null
            val named = runCatching { InternetAddress.parseHeader(header, false) }.getOrNull() ?: return null
            return named.singleOrNull()?.let(::readable)
        }

        /** [address] in lower case; null when it is not an address as a reader sees it. */
        private fun readable(address: InternetAddress): String? =
            address.address
                ?.trim()
                ?.lowercase()
                ?.takeIf {
                    // An address with a character no reader sees, or one that turns into another
                    // when a text is put in order (NFC), is not the address it looks like.
                    ADDRESS.matches(it) && MailFiles.seen(it) == it && Normalizer.isNormalized(it, Normalizer.Form.NFC)
                }

        /**
         * Whether [header] lists one thing: outside quotation marks and comments it has no `,`
         * (a list), no `:` or `;` (a group, a route), and at most one pair of angle brackets.
         */
        private fun alone(header: String): Boolean {
            var quoted = false
            var comments = 0
            var open = false
            var pairs = 0
            var i = 0
            while (i < header.length) {
                val c = header[i]
                when {
                    c == '\\' && (quoted || comments > 0) -> i++
                    quoted -> if (c == '"') quoted = false
                    comments > 0 ->
                        when (c) {
                            '(' -> comments++
                            ')' -> comments--
                        }
                    c == '"' -> quoted = true
                    c == '(' -> comments = 1
                    c == ',' || c == ';' || c == ':' -> return false
                    c == '<' -> if (open || pairs > 0) return false else open = true
                    c == '>' ->
                        if (!open) {
                            return false
                        } else {
                            open = false
                            pairs++
                        }
                }
                i++
            }
            return !quoted && comments == 0 && !open
        }

        /** Parts that carry a signature, a key or a delivery report: neither the mail's text nor a document. */
        private val SILENT =
            setOf(
                "application/pkcs7-signature",
                "application/x-pkcs7-signature",
                "application/pgp-signature",
                "application/pgp-encrypted",
                "message/delivery-status",
                "message/disposition-notification",
                "text/rfc822-headers",
            )

        private val ARCHIVES = setOf("zip", "rar", "7z", "gz", "tgz", "tar", "bz2", "xz", "zst", "cab", "iso", "jar")
    }
}
