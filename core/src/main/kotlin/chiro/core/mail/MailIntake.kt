package chiro.core.mail

import chiro.core.classify.CloudClassifier
import chiro.core.intake.ImportMapping
import chiro.core.intake.Importer
import chiro.core.plan.ImportFile
import chiro.core.service.VaultService
import chiro.core.text.InjectionScanner
import chiro.core.text.Instructions
import chiro.core.vault.FileNames
import chiro.core.vault.Flags
import chiro.core.vault.VaultScanner
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.security.MessageDigest
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlin.io.path.createDirectories
import kotlin.io.path.exists

/** What became of one mail. */
data class MailTaken(
    val mail: ParsedMail,
    /** The documents now in the inbox. */
    val docs: List<String>,
    /** Files of the mail whose bytes the vault holds already. */
    val known: Int,
    /** Parts chiro did not take, each with its reason. */
    val left: List<MailLeft>,
    /** What the ledger knows this mail by: its files ([MailIntake.ledgerKey]) and, where the rule takes it, the mail itself. */
    val ledger: List<String>,
    /** The ledger knew the mail: nothing of it was looked at further. */
    val duplicate: Boolean = false,
    /** The documents the mail would have brought, when they are more than the bulk brake had room for: none was taken. */
    val over: Int = 0,
)

/**
 * One mail into the inbox. Its files are written into a staging folder outside the vault and
 * handed to the import engine, as the owner's own capture is: so every one of them gets the same
 * check for hidden text, the same patterns, the same suggestion, and a plan that puts it into the
 * inbox and nowhere else. Nothing here files a document, sets a tier or trusts the sender: who a
 * mail says it is from is written down for the owner's review, and decides nothing.
 */
class MailIntake(
    private val vault: VaultService,
    /** Where a mail's files wait while they are read: outside the vault. */
    private val staging: Path,
    private val classifier: () -> CloudClassifier? = { null },
    private val limits: MailLimits = MailLimits(),
    private val clock: Clock = Clock.systemUTC(),
    /** Where a mail's date and time are read: the day a mail of 23:30 UTC belongs to. */
    private val zone: ZoneId = ZoneId.systemDefault(),
) {
    private val parser = MailParser(limits)

    /** A new, empty folder for one mail; [done] deletes it. */
    fun workspace(): Path = Files.createTempDirectory(staging.createDirectories(), "mail-")

    fun done(workspace: Path) {
        workspace.toFile().deleteRecursively()
    }

    /** Deletes what a stopped chiro left in the staging folder. */
    fun sweep() {
        runCatching {
            Files.newDirectoryStream(staging).use { dirs -> dirs.forEach { it.toFile().deleteRecursively() } }
        }
    }

    /**
     * The mail in [raw] (a file in [workspace]) taken apart and its files imported into the inbox,
     * with `source` [MailAccount.source]. [take] is the folder's rule: the attachments, or also the
     * mail itself as a document ([MailFolder.TAKE_MARKDOWN], [MailFolder.TAKE_PDF]). Throws
     * [MailRefused] for a mail past a limit.
     *
     * [seen] asks the ledger, once for the mail's files and once for the mail itself: what it knows
     * is not taken again, so a mail read under two rules, or in two accounts, becomes each document
     * once. [room] is how many documents the account's bulk brake still allows today: a mail that
     * would bring more is not taken at all, so the limit holds to the document and no mail comes in
     * by halves. [gaveUp] is asked before anything is written into the vault: whoever waited for
     * this mail no longer does, and nothing of it comes in.
     */
    fun take(
        account: MailAccount,
        raw: Path,
        workspace: Path,
        take: String = MailFolder.TAKE_ATTACHMENTS,
        room: Int = Int.MAX_VALUE,
        seen: (String) -> Boolean = { false },
        gaveUp: () -> Boolean = { false },
    ): MailTaken {
        val files = workspace.resolve("files").createDirectories()
        val whole = take == MailFolder.TAKE_MARKDOWN || take == MailFolder.TAKE_PDF
        val mail = parser.parse(raw, files, withBody = whole)
        val left = mail.left.toMutableList()
        val key = key(mail.messageId, raw)
        val filesKey = mail.files.takeIf { it.isNotEmpty() }?.let { all -> ledgerKey(key, all.map { it.sha256 }) }
        val wholeKey = if (whole) wholeKey(key, mail) else null
        val ledger = listOfNotNull(filesKey, wholeKey)
        val filesSeen = filesKey != null && seen(filesKey)
        val wholeSeen = wholeKey != null && seen(wholeKey)
        // Everything this rule takes of the mail is known: the same mail, in a second account or a folder read again.
        if (if (whole) wholeSeen && (filesKey == null || filesSeen) else filesSeen) {
            return MailTaken(mail, emptyList(), 0, left, ledger, duplicate = true)
        }
        // Its files came before, under a rule that takes the attachments alone: now only the mail itself.
        if (filesSeen) mail.files.forEach { Files.deleteIfExists(it.file) }
        val snapshot = vault.snapshot ?: vault.sync().let { vault.snapshot!! }
        val held = snapshot.hashes.values.toSet()
        val (known, fresh) = (if (filesSeen) emptyList() else mail.files).partition { it.sha256 in held }
        known.forEach { Files.deleteIfExists(it.file) }
        // The very bytes of this mail lie in the vault: not a second time.
        val same = whole && !wholeSeen && take == MailFolder.TAKE_MARKDOWN && VaultScanner.sha256(raw) in held
        val wanted = whole && !wholeSeen && !same
        val there = known.size + if (same) 1 else 0
        val coming = fresh.size + if (wanted) 1 else 0
        if (coming == 0) return MailTaken(mail, emptyList(), there, left, ledger)
        if (coming > room) return MailTaken(mail, emptyList(), there, left, ledger, over = coming)
        // Read as text only now: a mail chiro knows, or one that waits for the bulk brake, is not read for nothing.
        val itself = if (wanted) MailText.of(mail, zone) else null

        // A file without a date of its own gets the mail's: the day it was sent, never one still to come.
        val now = clock.instant()
        val dated = mail.date?.takeIf { it.isBefore(now) && it.isAfter(EARLIEST) }
        val sent = dated ?: now
        fresh.forEach { runCatching { Files.setLastModifiedTime(it.file, FileTime.from(sent)) } }

        val subjectAims = aimsAtModel(mail.subject, hidden = false)
        val given =
            fresh.associateTo(mutableMapOf()) { file ->
                val why =
                    listOfNotNull(
                        "the mail's subject reads like instructions to a model".takeIf { subjectAims },
                        "its name reads like instructions to a model"
                            .takeIf {
                                aimsAtModel(file.givenName, hidden = true) ||
                                    aimsAtModel(file.name, hidden = true)
                            },
                        "its text reads like instructions to a model".takeIf { textAims(file) },
                    )
                // By the name as the import engine reads it from the folder.
                FileNames.nfc(file.name) to
                    Importer.Given(
                        set = about(mail),
                        flags = if (why.isEmpty()) emptyList() else listOf(Flags.INJECTION_SUSPECT),
                        why = why.joinToString("; ").ifEmpty { null },
                    )
            }
        if (itself != null) {
            val (name, known) = itself(mail, itself, raw, files, take == MailFolder.TAKE_PDF, sent, dated)
            given[name] = known
        }
        val importer =
            Importer(
                vault,
                files,
                ImportMapping(),
                classifier = classifier(),
                // chiro's own job, as the inbox's intake is: a mail account is no client and makes no plan.
                by = "chiro",
                origin = account.source,
                given = given,
            )
        val preview = importer.preview()
        preview.skipped.forEach { (relative, reason) -> left += MailLeft(relative, reason) }
        val plans =
            try {
                check(!gaveUp()) { "the mail's time was over" }
                importer.propose(preview).onEach {
                    check(!gaveUp()) { "the mail's time was over" }
                    vault.apply(it.id)
                }
            } catch (e: Throwable) {
                // The files go with the workspace: a plan left waiting would ask the owner to import what is gone.
                runCatching {
                    vault
                        .pendingPlans()
                        .filter { plan -> plan.ops.any { it is ImportFile && Path.of(it.source).startsWith(files) } }
                        .forEach { vault.reject(it.id) }
                }
                throw e
            }
        val docs = plans.flatMap { plan -> plan.ops.filterIsInstance<ImportFile>().mapNotNull { it.id } }
        return MailTaken(mail, docs, there, left, ledger)
    }

    /**
     * The mail itself as a file in [files], and what chiro knows of it: its text, its subject as
     * the title, its day. As [MailFolder.TAKE_MARKDOWN] the file is the mail as it came, and the
     * text goes into the notes file; as [MailFolder.TAKE_PDF] the file is the text printed, with
     * the mail attached to it.
     */
    private fun itself(
        mail: ParsedMail,
        text: MailText,
        raw: Path,
        files: Path,
        pdf: Boolean,
        sent: Instant,
        dated: Instant?,
    ): Pair<String, Importer.Given> {
        val name = free(files, "Mail", if (pdf) "pdf" else "eml")
        val file = files.resolve(name)
        if (pdf) {
            val original =
                (
                    MailFiles
                        .clean(mail.subject)
                        ?.let { FileNames.whole(it, MAX_ORIGINAL_NAME) }
                        ?.trim(' ', '.')
                        ?.ifEmpty { null } ?: "Mail"
                ) +
                    ".eml"
            MailPdf.write(file, text.plain, raw, original, sent)
        } else {
            Files.copy(raw, file)
        }
        runCatching { Files.setLastModifiedTime(file, FileTime.from(sent)) }
        val why =
            listOfNotNull(
                // The subject is this document's title, which a client may be shown.
                "the mail's subject reads like instructions to a model".takeIf {
                    aimsAtModel(
                        mail.subject,
                        hidden = true,
                    )
                },
                "the mail's text reads like instructions to a model"
                    .takeIf {
                        InjectionScanner.scan(text.body).isNotEmpty() ||
                            // Where chiro could not read all of a mail's styles, what it counts as
                            // seen may be hidden from a reader: the patterns for hidden text read it too.
                            (text.strained && Instructions.found(text.body, visible = false))
                    },
                // The HTML's hidden text, and the plain text beside it that a mail program does not show.
                "text the mail shows no reader reads like instructions to a model"
                    .takeIf { unseenAims(text.hidden) || unseenAims(text.other) },
                "the mail holds more text it shows no reader than chiro reads, and what was not read was not checked"
                    .takeIf { text.unread },
            )
        return FileNames.nfc(name) to
            Importer.Given(
                set = about(mail),
                flags = if (why.isEmpty()) emptyList() else listOf(Flags.INJECTION_SUSPECT),
                why = why.joinToString("; ").ifEmpty { null },
                // A PDF is read from its own pages; the original's text stands beside it in the notes file.
                text = if (pdf) null else text.markdown,
                title = mail.subject ?: "Mail",
                date = dated?.let { LocalDate.ofInstant(it, zone) },
            )
    }

    /** Whether [text], which no reader of the mail is shown, reads as written for a model: by the patterns for hidden text too. */
    private fun unseenAims(text: String): Boolean =
        text.isNotBlank() && (InjectionScanner.scan(text).isNotEmpty() || Instructions.found(text, visible = false))

    /** `stem.ext`, or `stem (2).ext` when an attachment has that name. */
    private fun free(
        folder: Path,
        stem: String,
        ext: String,
    ): String {
        var name = "$stem.$ext"
        var n = 2
        while (folder.resolve(name).exists()) name = "$stem (${n++}).$ext"
        return name
    }

    /** What a mail says about itself, for the owner's review of its documents. No client gets these keys. */
    private fun about(mail: ParsedMail): Map<String, JsonElement> =
        buildMap {
            // Several senders, or none: nothing chiro could name as the sender.
            mail.sender?.let { put(FROM, JsonPrimitive(it)) }
            mail.subject?.let { put(SUBJECT, JsonPrimitive(it)) }
        }

    /**
     * Whether a line a mail brought (its subject, a file's name) is written for a model. A file's
     * name becomes its document's title, which a client may be shown: there the looser patterns
     * count too ([hidden]), since a file name has no reason to address anyone.
     */
    private fun aimsAtModel(
        line: String?,
        hidden: Boolean,
    ): Boolean {
        if (line.isNullOrBlank()) return false
        val words = line.replace('_', ' ').replace('.', ' ')
        return InjectionScanner.scan(line).isNotEmpty() || (hidden && Instructions.found(words, visible = false))
    }

    /** Whether a plain-text file's text is written for a model; a PDF's own check is the import engine's. */
    private fun textAims(file: MailFile): Boolean {
        if (MailFiles.extension(file.name) != "txt") return false
        val text =
            runCatching {
                Files.newInputStream(file.file).use { String(it.readNBytes(MAX_TEXT), Charsets.UTF_8) }
            }.getOrDefault("")
        return InjectionScanner.scan(text).isNotEmpty()
    }

    companion object {
        /** The notes-file keys a document from mail carries for the owner. */
        const val FROM = "mail_from"
        const val SUBJECT = "mail_subject"

        private const val MAX_TEXT = 1_000_000

        /** The longest name the mail attached to its PDF gets. */
        private const val MAX_ORIGINAL_NAME = 100

        /** More lines than this before a mail's text are no headers chiro reads. */
        private const val MAX_HEADER_LINES = 5_000

        /** A `Date` before this is a mistake or a lie; the file then gets today's date. */
        private val EARLIEST: Instant = Instant.parse("1990-01-01T00:00:00Z")

        /**
         * What the ledger knows a mail by: its [key], and the hashes of the files it brings
         * ([files], in any order). The Message-ID alone is the sender's word: another mail under an
         * ID chiro knows (a sender's mistake, or someone who guessed the ID of a mail still to
         * come) brings other files, has another key, and is read like any mail.
         */
        fun ledgerKey(
            key: String,
            files: List<String>,
        ): String {
            if (files.isEmpty()) return key
            val digest = MessageDigest.getInstance("SHA-256")
            digest.update(key.toByteArray())
            files.sorted().forEach { digest.update("\n$it".toByteArray()) }
            return digest.digest().joinToString("") { "%02x".format(it) }
        }

        /**
         * What the ledger knows a mail itself by, as a document: its [key], what its head says, and
         * every character of its text parts as they came, also those no reader is shown. Another
         * text under the same Message-ID is another document. Nothing chiro makes of the mail goes
         * into it (not the text it reads from the HTML, not a date in the server's time zone): the
         * same mail has the same key after an update of chiro.
         */
        fun wholeKey(
            key: String,
            mail: ParsedMail,
        ): String {
            val digest = MessageDigest.getInstance("SHA-256")

            fun add(text: String?) {
                digest.update(0)
                digest.update((text ?: "").toByteArray())
            }
            digest.update("mail:$key".toByteArray())
            add(mail.from.joinToString("\n"))
            add(mail.to.joinToString("\n"))
            add(mail.cc.joinToString("\n"))
            add(mail.date?.epochSecond?.toString())
            add(mail.subject)
            for ((kind, parts) in listOf("shown" to mail.body?.shown, "unseen" to mail.body?.unseen)) {
                parts.orEmpty().forEach { part ->
                    add(if (part.html) "$kind html" else "$kind text")
                    add(part.text)
                }
            }
            return digest.digest().joinToString("") { "%02x".format(it) }
        }

        /**
         * A mail's name in the audit log, and what its ledger key starts from: the SHA-256 of its
         * Message-ID, or of the whole mail when it has none. The same mail delivered to two
         * accounts differs in its delivery headers, so the file's hash alone would not find it.
         */
        fun key(
            messageId: String?,
            raw: Path,
        ): String {
            val digest = MessageDigest.getInstance("SHA-256")
            val id = messageId?.trim()?.ifEmpty { null }
            if (id != null) {
                digest.update("message-id:".toByteArray())
                digest.update(id.toByteArray())
            } else {
                Files.newInputStream(raw).use { input ->
                    val buffer = ByteArray(1 shl 16)
                    while (true) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        digest.update(buffer, 0, n)
                    }
                }
            }
            return digest.digest().joinToString("") { "%02x".format(it) }
        }

        /**
         * The headers the mail in [raw] starts with; null when they cannot be read, or are more
         * than a mail's headers are: at most [maxHeaderBytes] and [MAX_HEADER_LINES] lines, since
         * the mail library keeps an object for each.
         */
        private fun headers(
            raw: Path,
            maxHeaderBytes: Long,
        ): jakarta.mail.internet.InternetHeaders? =
            runCatching { Files.newInputStream(raw).use { it.readNBytes(maxHeaderBytes.toInt()) } }
                .getOrNull()
                ?.let { headers(it) }

        /** The headers in [head], the first bytes of a mail; null when they are more lines than a mail's headers are. */
        private fun headers(head: ByteArray): jakarta.mail.internet.InternetHeaders? =
            runCatching {
                val lineEnds = head.count { it == '\n'.code.toByte() || it == '\r'.code.toByte() }
                if (lineEnds > 2 * MAX_HEADER_LINES) null else jakarta.mail.internet.InternetHeaders(head.inputStream())
            }.getOrNull()

        /** The Message-ID of the mail in [raw], read from its headers alone; null when it has none. */
        fun messageId(
            raw: Path,
            maxHeaderBytes: Long = MailLimits().maxHeaderBytes,
        ): String? =
            headers(raw, maxHeaderBytes)
                ?.let { runCatching { it.getHeader("Message-ID", null) }.getOrNull() }
                ?.trim()
                ?.ifEmpty { null }

        /**
         * The `Authentication-Results` headers of the mail in [raw], top first as they stand in
         * it; none when the headers cannot be read.
         */
        fun authResults(
            raw: Path,
            maxHeaderBytes: Long = MailLimits().maxHeaderBytes,
        ): List<String> = authResults(headers(raw, maxHeaderBytes))

        /** The same, of a mail's first bytes. */
        fun authResults(head: ByteArray): List<String> = authResults(headers(head))

        private fun authResults(headers: jakarta.mail.internet.InternetHeaders?): List<String> =
            headers
                ?.let { runCatching { it.getHeader("Authentication-Results") }.getOrNull() }
                ?.toList()
                .orEmpty()

        /** The one address a mail says it is from ([MailParser.sender]), by its first bytes; null for none or several. */
        fun sender(head: ByteArray): String? =
            MailParser.sender(headers(head)?.let { runCatching { it.getHeader("From", ",") }.getOrNull() })

        /** The one address the mail in [raw] says it is from, read from its headers alone; null for none or several. */
        fun sender(
            raw: Path,
            maxHeaderBytes: Long = MailLimits().maxHeaderBytes,
        ): String? =
            MailParser.sender(
                headers(raw, maxHeaderBytes)?.let { runCatching { it.getHeader("From", ",") }.getOrNull() },
            )
    }
}
