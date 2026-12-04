package chiro.core.mail

import jakarta.mail.AuthenticationFailedException
import jakarta.mail.FetchProfile
import jakarta.mail.Flags
import jakarta.mail.Folder
import jakarta.mail.FolderNotFoundException
import jakarta.mail.MessagingException
import jakarta.mail.Session
import jakarta.mail.UIDFolder
import org.eclipse.angus.mail.imap.IMAPFolder
import org.eclipse.angus.mail.imap.IMAPMessage
import org.eclipse.angus.mail.imap.IMAPStore
import java.io.OutputStream
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.nio.file.Files
import java.nio.file.Path
import java.security.cert.CertificateException
import java.time.Duration
import java.util.Base64
import java.util.Properties
import javax.net.ssl.SSLException
import javax.net.ssl.SSLSocketFactory

/** A mail in a folder that chiro has not dealt with yet. */
data class WaitingMail(
    val uid: Long,
    /** Its size as the server reports it; checked again while the bytes come. */
    val size: Long,
)

/** A mail server said no, or could not be reached: [message] is a sentence for the owner, without the password. */
class MailFailure(
    message: String,
    /** Whether the login itself was refused: the password, not the network. */
    val login: Boolean = false,
) : Exception(message)

/**
 * One connection to a mail account over IMAP. TLS from the first byte, or
 * STARTTLS that must succeed before anything else is sent; the server's certificate and its name
 * are checked against the JVM's trust store, and nothing turns that off. The mail library's debug
 * output stays off: the login line is written nowhere.
 */
class ImapSession private constructor(
    private val store: IMAPStore,
    private val password: String,
    private val user: String,
) : AutoCloseable {
    /**
     * Whether the connection still stands (asks the server). After a failure it tells the two
     * kinds apart: the server said no to one thing, or the server is gone.
     */
    val alive: Boolean get() = runCatching { store.isConnected }.getOrDefault(false)

    /** Whether the server can move one mail without touching another: `MOVE`, or `UIDPLUS` for a copy and a `UID EXPUNGE`. */
    val canMove: Boolean get() = guarded { store.hasCapability("MOVE") || store.hasCapability("UIDPLUS") }

    /** The account's folders, by their full names, at most [MAX_FOLDERS]. */
    fun folders(): List<String> =
        guarded {
            store.defaultFolder
                .list("*")
                .asSequence()
                .filter { runCatching { it.type and Folder.HOLDS_MESSAGES != 0 }.getOrDefault(true) }
                .map { it.fullName }
                .take(MAX_FOLDERS)
                .toList()
        }

    /**
     * Runs [block] on the folder [name]. Opened to read only unless [write]: a look that changes
     * nothing cannot change anything. It is closed without an expunge, whatever happened.
     */
    fun <T> open(
        name: String,
        write: Boolean,
        block: (OpenFolder) -> T,
    ): T {
        val folder =
            guarded {
                val f = store.getFolder(name) as IMAPFolder
                if (!f.exists()) throw MailFailure("The mail account has no folder \"$name\".")
                f.open(if (write) Folder.READ_WRITE else Folder.READ_ONLY)
                f
            }
        try {
            return block(OpenFolder(folder))
        } finally {
            // Never `close(true)`: that would expunge what another mail program marked deleted.
            runCatching { folder.close(false) }
        }
    }

    inner class OpenFolder internal constructor(
        private val folder: IMAPFolder,
    ) {
        /** Changes when the server renumbers the folder: the UIDs chiro remembered then mean nothing. */
        val uidValidity: Long get() = guarded { folder.uidValidity }

        /** The highest UID in the folder now; 0 for an empty one. */
        val highestUid: Long
            get() =
                guarded {
                    val next = folder.uidNext
                    if (next > 0) return@guarded next - 1
                    val count = folder.messageCount
                    if (count == 0) 0 else folder.getUID(folder.getMessage(count))
                }

        /** The mail with a UID above [uid], oldest first: at most [limit] of it, and how much there is in all. */
        fun after(
            uid: Long,
            limit: Int,
        ): Pair<List<WaitingMail>, Int> =
            guarded {
                val messages = folder.getMessagesByUID(uid + 1, UIDFolder.LASTUID).filterNotNull()
                // `n:*` always names the last mail, even when its UID is below n.
                val newer = messages.map { it to folder.getUID(it) }.filter { it.second > uid }.sortedBy { it.second }
                val batch = newer.take(limit)
                if (batch.isNotEmpty()) {
                    folder.fetch(
                        batch.map { it.first }.toTypedArray(),
                        FetchProfile().apply { add(FetchProfile.Item.SIZE) },
                    )
                }
                batch.map { (message, id) -> WaitingMail(id, message.size.toLong()) } to newer.size
            }

        /**
         * Writes the mail [uid] into [into] as it is, without marking it read (`BODY.PEEK`). Past
         * [max] bytes it stops and refuses the mail, whatever size the server had named. False when
         * the mail is gone.
         */
        fun download(
            uid: Long,
            into: Path,
            max: Long,
        ): Boolean =
            guarded {
                val message = folder.getMessageByUID(uid) as? IMAPMessage ?: return@guarded false
                message.peek = true
                Capped(
                    Files.newOutputStream(into),
                    max,
                    System.nanoTime() + DOWNLOAD.toNanos(),
                ).use { message.writeTo(it) }
                true
            }

        /**
         * The first bytes of the mail [uid], [max] at most, without marking it read: its headers,
         * to decide on a mail before all of it is asked for. Null when the mail is gone.
         */
        fun head(
            uid: Long,
            max: Int,
        ): ByteArray? =
            guarded {
                val message = folder.getMessageByUID(uid) as? IMAPMessage ?: return@guarded null
                message.peek = true
                val head = Head(max)
                try {
                    message.writeTo(head)
                } catch (e: Head.Full) {
                    // Enough: the mail is fetched piece by piece, and no further piece is asked for.
                }
                head.bytes()
            }

        fun markRead(uid: Long) {
            guarded { folder.getMessageByUID(uid)?.setFlag(Flags.Flag.SEEN, true) }
        }

        /**
         * Moves the mail [uid] into the folder [to], which is made when it is missing. With the
         * server's `MOVE`; else a copy, and a `UID EXPUNGE` of this one UID. False when the server
         * can do neither: chiro never runs a plain `EXPUNGE`, which would remove every mail another
         * program marked deleted.
         */
        fun move(
            uid: Long,
            to: String,
        ): Boolean =
            guarded {
                val message = folder.getMessageByUID(uid) ?: return@guarded true
                val move = store.hasCapability("MOVE")
                if (!move && !store.hasCapability("UIDPLUS")) return@guarded false
                val target = store.getFolder(to) as IMAPFolder
                if (!target.exists()) target.create(Folder.HOLDS_MESSAGES)
                if (move) {
                    folder.moveMessages(arrayOf(message), target)
                } else {
                    folder.copyMessages(arrayOf(message), target)
                    message.setFlag(Flags.Flag.DELETED, true)
                    folder.expunge(arrayOf(message))
                }
                true
            }
    }

    override fun close() {
        runCatching { store.close() }
    }

    /** Runs [block]; what the mail library or the network throws becomes a [MailFailure] in plain words. */
    private inline fun <T> guarded(block: () -> T): T =
        try {
            block()
        } catch (e: MailFailure) {
            throw e
        } catch (e: MailRefused) {
            throw e
        } catch (e: Exception) {
            throw failure(e, password, user = user)
        }

    /**
     * Stops a download past [max] bytes: the size a server names is its word, not a fact. And past
     * [deadline] (of `System.nanoTime`): a server that sends a byte a minute never times out on a
     * read, and would hold the one thread that reads every account.
     */
    private class Capped(
        private val out: OutputStream,
        private val max: Long,
        private val deadline: Long,
    ) : OutputStream() {
        private var written = 0L

        private fun count(n: Int) {
            written += n
            if (written > max) {
                throw MailRefused(MailRefused.Why.TOO_LARGE, "A mail may have at most ${max shr 20} MiB.")
            }
            if (System.nanoTime() - deadline > 0) {
                throw MailFailure("The mail server took more than ${DOWNLOAD.toMinutes()} minutes to send one mail.")
            }
        }

        override fun write(b: Int) {
            count(1)
            out.write(b)
        }

        override fun write(
            b: ByteArray,
            off: Int,
            len: Int,
        ) {
            count(len)
            out.write(b, off, len)
        }

        override fun flush() = out.flush()

        override fun close() = out.close()
    }

    /** Keeps the first [max] bytes written to it, and then says that it is full. */
    private class Head(
        private val max: Int,
    ) : OutputStream() {
        class Full : java.io.IOException()

        private val kept = java.io.ByteArrayOutputStream()

        fun bytes(): ByteArray = kept.toByteArray()

        override fun write(b: Int) {
            if (kept.size() >= max) throw Full()
            kept.write(b)
        }

        override fun write(
            b: ByteArray,
            off: Int,
            len: Int,
        ) {
            val room = max - kept.size()
            kept.write(b, off, minOf(len, room.coerceAtLeast(0)))
            if (len >= room) throw Full()
        }
    }

    companion object {
        const val MAX_FOLDERS = 500

        private val CONNECT = Duration.ofSeconds(20)
        private val READ = Duration.ofSeconds(60)

        /** The longest one mail may take to arrive. */
        private val DOWNLOAD = Duration.ofMinutes(10)

        /**
         * Connects to [account] and logs in with [password]. [trust] replaces the JVM's trust store
         * for the connection: only tests pass it, for a test server's own certificate.
         */
        fun connect(
            account: MailAccount,
            password: String,
            trust: SSLSocketFactory? = null,
        ): ImapSession {
            val session = Session.getInstance(properties(account, trust))
            // Never on: the debug output would hold the mail's text, and with it whatever a mail says.
            session.debug = false
            val store = session.getStore("imap") as IMAPStore
            try {
                store.connect(account.host.trim(), account.portInUse, account.user, password)
            } catch (e: Exception) {
                runCatching { store.close() }
                throw failure(e, password, account)
            }
            // The settings above leave no way to an unencrypted login; this is the same said twice.
            if (!store.isSSL) {
                runCatching { store.close() }
                throw MailFailure("No encrypted connection to ${account.host.trim()}:${account.portInUse}.")
            }
            return ImapSession(store, password, account.user)
        }

        /** How chiro talks to a mail server: what [connect] gives the mail library. */
        internal fun properties(
            account: MailAccount,
            trust: SSLSocketFactory? = null,
        ): Properties =
            Properties().apply {
                require(account.security in MailAccount.SECURITIES) { "an account without TLS" }
                if (account.security == MailAccount.SECURITY_STARTTLS) {
                    put("mail.imap.starttls.enable", "true")
                    // No fallback: a server, or someone in between, that offers no STARTTLS gets no login.
                    put("mail.imap.starttls.required", "true")
                } else {
                    put("mail.imap.ssl.enable", "true")
                }
                put("mail.imap.ssl.checkserveridentity", "true")
                put("mail.imap.ssl.protocols", "TLSv1.2 TLSv1.3")
                trust?.let { put("mail.imap.ssl.socketFactory", it) }
                // No second try with other sockets when the first one failed.
                put("mail.imap.socketFactory.fallback", "false")
                // The password as a password, and nothing a server could talk chiro into instead.
                put("mail.imap.auth.mechanisms", "PLAIN LOGIN")
                put("mail.imap.connectiontimeout", CONNECT.toMillis().toString())
                put("mail.imap.timeout", READ.toMillis().toString())
                put("mail.imap.writetimeout", READ.toMillis().toString())
                // Reading a mail never marks it read.
                put("mail.imap.peek", "true")
                put("mail.imap.fetchsize", (1 shl 20).toString())
                put("mail.debug", "false")
                put("mail.debug.auth", "false")
            }

        /** [e] as a sentence for the owner: the server's own words where they help, never the password. */
        internal fun failure(
            e: Throwable,
            password: String?,
            account: MailAccount? = null,
            user: String? = account?.user,
        ): MailFailure {
            fun masked(raw: String?) = masked(raw, password, user)

            val causes = generateSequence(e) { it.cause.takeIf { c -> c !== it } }.take(8).toList()
            val where = account?.let { "${it.host.trim()}:${it.portInUse}" } ?: "the mail server"
            val server = account?.let { "The server $where" } ?: "The mail server"
            val said = masked(e.message)
            return when {
                e is AuthenticationFailedException ->
                    MailFailure("The mail server refused the login" + (said?.let { ": $it" } ?: "."), login = true)
                e is FolderNotFoundException -> MailFailure("The mail account has no folder \"${e.folder?.fullName}\".")
                causes.any { it is CertificateException } ->
                    MailFailure(
                        "The certificate of $where could not be verified, so chiro did not log in" +
                            (
                                masked(causes.first { it is CertificateException }.message)?.let { ": $it" }
                                    ?: "."
                            ),
                    )
                causes.any { it is SSLException } ->
                    MailFailure(
                        "No encrypted connection to $where" +
                            (masked(causes.first { it is SSLException }.message)?.let { ": $it" } ?: "."),
                    )
                causes.any { it is UnknownHostException } ->
                    MailFailure(
                        "There is no server named ${account?.host?.trim() ?: "that"}.",
                    )
                causes.any { it is SocketTimeoutException } -> MailFailure("$server did not answer in time.")
                causes.any { it is ConnectException } -> MailFailure("$server refused the connection.")
                e is MessagingException && said?.contains("STARTTLS", ignoreCase = true) == true ->
                    MailFailure("$server offers no STARTTLS, so chiro did not log in.")
                else -> MailFailure("The mail server said: ${said ?: e.javaClass.simpleName}")
            }
        }

        private const val MOST_SAID = 300
        private val BLANKS = Regex("""[\s\p{Cc}\p{Cf}]+""")

        /**
         * [raw] on one line, without [password], at most [MOST_SAID] characters; null when it says
         * nothing. The password is taken out in every form a login sends it in, since a server may
         * answer with what it was sent: as it is, quoted, and in base64 alone or with [user].
         */
        internal fun masked(
            raw: String?,
            password: String?,
            user: String? = null,
        ): String? {
            var text = raw ?: return null
            if (!password.isNullOrEmpty()) {
                val quoted = password.replace("\\", "\\\\").replace("\"", "\\\"")
                val logins =
                    listOfNotNull(
                        password,
                        user?.let { "\u0000$it\u0000$password" },
                        user?.let { "$it\u0000$it\u0000$password" },
                    )
                        // Without the padding: a server may cut it, or go on behind it.
                        .map { Base64.getEncoder().encodeToString(it.toByteArray()).trimEnd('=') }
                (listOf(password, quoted) + logins).filter { it.isNotEmpty() }.forEach {
                    text =
                        text.replace(it, "(password)")
                }
            }
            text = text.replace(BLANKS, " ").trim()
            return when {
                text.isEmpty() -> null
                text.length > MOST_SAID -> text.take(MOST_SAID).trimEnd() + "…"
                else -> text
            }
        }
    }
}
