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
import org.eclipse.angus.mail.imap.protocol.BODY
import org.eclipse.angus.mail.imap.protocol.FetchResponse
import org.eclipse.angus.mail.imap.protocol.UID
import java.io.OutputStream
import java.net.ConnectException
import java.net.InetAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.nio.file.Files
import java.nio.file.Path
import java.security.cert.CertificateException
import java.time.Duration
import java.util.Base64
import java.util.Properties
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.net.SocketFactory
import javax.net.ssl.SSLException
import javax.net.ssl.SSLSocketFactory

/** A mail in a folder that chiro has not dealt with yet. */
data class WaitingMail(
    val uid: Long,
    /** Its size as the server reports it; checked again while the bytes come. */
    val size: Long,
)

/** A time as a failure names it: `40 seconds`, `1 minute`, `10 minutes`. */
internal fun Duration.said(): String {
    val (count, unit) = if (seconds < 60) seconds to "second" else toMinutes() to "minute"
    return "$count $unit${if (count == 1L) "" else "s"}"
}

/** A mail server said no, or could not be reached: [message] is a sentence for the owner, without the password. */
class MailFailure(
    message: String,
    /** Whether the login itself was refused: the password, not the network. */
    val login: Boolean = false,
) : Exception(message)

/**
 * How long chiro waits for a mail server. A limit on one read is no limit on an answer: a server
 * that sends a byte now and then meets it every time and never comes to an end, and would hold the
 * one thread that reads every account. So each thing asked of a server has an end of its own, and
 * when that has passed chiro closes the connection under it.
 */
data class ImapTimes(
    /** To reach the server. */
    val connect: Duration = Duration.ofSeconds(20),
    /** For one read or one write. */
    val read: Duration = Duration.ofSeconds(60),
    /** For the connection, its encryption and the login, together. */
    val login: Duration = Duration.ofMinutes(1),
    /** For one answer: a folder opened, its mail listed, a mail marked or moved. */
    val step: Duration = Duration.ofMinutes(2),
    /** For the header of one mail. */
    val head: Duration = Duration.ofMinutes(1),
    /** For one mail. */
    val download: Duration = Duration.ofMinutes(10),
)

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
    private val watch: Watch,
    private val times: ImapTimes,
) : AutoCloseable {
    /**
     * Whether the connection still stands (asks the server). After a failure it tells the two
     * kinds apart: the server said no to one thing, or the server is gone.
     */
    val alive: Boolean get() =
        runCatching {
            watch.within(
                times.step,
                ANSWER,
            ) { store.isConnected }
        }.getOrDefault(false)

    /**
     * Everything asked of the server from now on is done within [limit], all of it together: for
     * a test of an account, which someone waits for.
     */
    fun endWithin(
        limit: Duration,
        what: String,
    ) = watch.endWithin(limit, what)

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
            runCatching { watch.within(times.step, ANSWER) { folder.close(false) } }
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
            guarded(times.download, "send one mail") {
                val message = folder.getMessageByUID(uid) as? IMAPMessage ?: return@guarded false
                message.peek = true
                Capped(Files.newOutputStream(into), max).use { message.writeTo(it) }
                true
            }

        /**
         * The header of the mail [uid], its first [max] bytes at most, without marking the mail
         * read: to decide on a mail before it is asked for. Only the header is asked of the server
         * (`BODY.PEEK[HEADER]`), never the first piece of the whole mail: a mail from a sender the
         * owner did not list is not fetched, not even its start. Null when the mail is gone.
         */
        fun head(
            uid: Long,
            max: Int,
        ): ByteArray? =
            guarded(times.head, "send a mail's header") {
                folder.getMessageByUID(uid) ?: return@guarded null
                val header =
                    folder.doCommand { protocol ->
                        val answers = protocol.command("UID FETCH $uid (BODY.PEEK[HEADER]<0.$max>)", null)
                        val sent =
                            answers
                                .filterIsInstance<FetchResponse>()
                                // An answer about another mail (a flag that changed) carries no header.
                                .filter { it.getItem(UID::class.java)?.let { item -> item.uid == uid } ?: true }
                                .firstNotNullOfOrNull { it.getItem(BODY::class.java)?.byteArray }
                        // What else the server said on the way (a new mail, a changed flag) is the folder's to hear.
                        protocol.notifyResponseHandlers(answers)
                        protocol.handleResult(answers.last())
                        sent?.newBytes
                    } as ByteArray?
                // Never taken for a mail that is gone: the look would pass it by without a word.
                header ?: throw MailFailure("The mail server sent no header for a mail.")
                if (header.size > max) header.copyOf(max) else header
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
        runCatching { watch.within(times.step, ANSWER) { store.close() } }
        watch.close()
    }

    /**
     * Runs [block] within [limit]; what the mail library or the network throws becomes a
     * [MailFailure] in plain words, and so does a server that does not [what] in that time.
     */
    private fun <T> guarded(
        limit: Duration = times.step,
        what: String = ANSWER,
        block: () -> T,
    ): T =
        try {
            watch.within(limit, what, block)
        } catch (e: MailFailure) {
            throw e
        } catch (e: MailRefused) {
            throw e
        } catch (e: Exception) {
            throw failure(e, password, user = user)
        }

    /** Stops a download past [max] bytes: the size a server names is its word, not a fact. */
    private class Capped(
        private val out: OutputStream,
        private val max: Long,
    ) : OutputStream() {
        private var written = 0L

        private fun count(n: Int) {
            written += n
            if (written > max) {
                throw MailRefused(MailRefused.Why.TOO_LARGE, "A mail may have at most ${max shr 20} MiB.")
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

    /**
     * The sockets of one connection, and the end of what is asked of the server over them. When a
     * step's time has passed, the sockets are closed under it: the read it waits in fails at once,
     * however slowly the server was sending.
     */
    internal class Watch : AutoCloseable {
        private val sockets = CopyOnWriteArrayList<Socket>()

        /** The end of everything ([endWithin]), of `System.nanoTime`; null for none. */
        @Volatile
        private var end: Long? = null
        private var whole: Pair<Duration, String>? = null

        private fun keep(socket: Socket): Socket = socket.also { sockets += it }

        /** Makes the sockets of a connection that is not encrypted yet (STARTTLS), and remembers them. */
        val plain: SocketFactory =
            object : SocketFactory() {
                override fun createSocket(): Socket = keep(Socket())

                override fun createSocket(
                    host: String,
                    port: Int,
                ): Socket = keep(Socket(host, port))

                override fun createSocket(
                    host: String,
                    port: Int,
                    localHost: InetAddress,
                    localPort: Int,
                ): Socket = keep(Socket(host, port, localHost, localPort))

                override fun createSocket(
                    host: InetAddress,
                    port: Int,
                ): Socket = keep(Socket(host, port))

                override fun createSocket(
                    address: InetAddress,
                    port: Int,
                    localAddress: InetAddress,
                    localPort: Int,
                ): Socket = keep(Socket(address, port, localAddress, localPort))
            }

        /**
         * Encrypts a connection as [trust] does, or as the JVM does by default, and remembers the
         * socket below the encryption: closing that one ends a read at once, where closing an
         * encrypted socket first tries to say goodbye over it.
         */
        fun encrypted(trust: SSLSocketFactory?): SSLSocketFactory {
            val inner = trust ?: SSLSocketFactory.getDefault() as SSLSocketFactory
            return object : SSLSocketFactory() {
                override fun getDefaultCipherSuites(): Array<String> = inner.defaultCipherSuites

                override fun getSupportedCipherSuites(): Array<String> = inner.supportedCipherSuites

                override fun createSocket(
                    socket: Socket,
                    host: String?,
                    port: Int,
                    autoClose: Boolean,
                ): Socket = inner.createSocket(keep(socket), host, port, autoClose)

                override fun createSocket(): Socket = keep(inner.createSocket())

                override fun createSocket(
                    host: String,
                    port: Int,
                ): Socket = keep(inner.createSocket(host, port))

                override fun createSocket(
                    host: String,
                    port: Int,
                    localHost: InetAddress,
                    localPort: Int,
                ): Socket = keep(inner.createSocket(host, port, localHost, localPort))

                override fun createSocket(
                    host: InetAddress,
                    port: Int,
                ): Socket = keep(inner.createSocket(host, port))

                override fun createSocket(
                    address: InetAddress,
                    port: Int,
                    localAddress: InetAddress,
                    localPort: Int,
                ): Socket = keep(inner.createSocket(address, port, localAddress, localPort))
            }
        }

        fun endWithin(
            limit: Duration,
            what: String,
        ) {
            whole = limit to what
            end = System.nanoTime() + limit.toNanos()
        }

        /**
         * Runs [block], and closes the connection under it when the server does not [what] within
         * [limit] or by the end of everything: then, and whatever [block] made of it, a
         * [MailFailure] that says so.
         */
        fun <T> within(
            limit: Duration,
            what: String,
            block: () -> T,
        ): T {
            val left = end?.let { Duration.ofNanos(it - System.nanoTime()) }
            val late =
                if (left != null && left < limit) {
                    val (all, of) = whole!!
                    MailFailure("The mail server took more than ${all.said()} for $of.")
                } else {
                    MailFailure("The mail server took more than ${limit.said()} to $what.")
                }
            val time = if (left != null && left < limit) left else limit
            if (time <= Duration.ZERO) {
                close()
                throw late
            }
            val step = AtomicInteger(RUNNING)
            val closing =
                TIMER.schedule(
                    { if (step.compareAndSet(RUNNING, OVER)) close() },
                    time.toNanos(),
                    TimeUnit.NANOSECONDS,
                )
            val result =
                try {
                    block()
                } catch (e: Throwable) {
                    closing.cancel(false)
                    // The step ran out of time: what it threw is only how that looked from inside.
                    if (step.getAndSet(DONE) == OVER) throw late
                    throw e
                }
            closing.cancel(false)
            // Done in the moment the time ran out: the connection is closed all the same.
            if (step.getAndSet(DONE) == OVER) throw late
            return result
        }

        /** Closes every socket of the connection. */
        override fun close() {
            sockets.forEach { runCatching { it.close() } }
        }

        private companion object {
            const val RUNNING = 0
            const val DONE = 1
            const val OVER = 2

            /** Closes the connections whose time has passed, for every account. */
            val TIMER =
                ScheduledThreadPoolExecutor(1) { Thread(it, "chiro-mail-watch").apply { isDaemon = true } }
                    .apply { removeOnCancelPolicy = true }
        }
    }

    companion object {
        const val MAX_FOLDERS = 500

        /** What a server is given a step's time for, in the words of the failure. */
        private const val ANSWER = "answer"

        /**
         * Connects to [account] and logs in with [password]. [trust] replaces the JVM's trust store
         * for the connection: only tests pass it, for a test server's own certificate. [times] are
         * the ends of what is asked of the server.
         */
        fun connect(
            account: MailAccount,
            password: String,
            trust: SSLSocketFactory? = null,
            times: ImapTimes = ImapTimes(),
        ): ImapSession {
            val watch = Watch()
            val properties =
                properties(account, times).apply {
                    // Every socket of the connection is the watch's to close; who is trusted stays the same.
                    put("mail.imap.socketFactory", watch.plain)
                    put("mail.imap.ssl.socketFactory", watch.encrypted(trust))
                }
            val session = Session.getInstance(properties)
            // Never on: the debug output would hold the mail's text, and with it whatever a mail says.
            session.debug = false
            val store = session.getStore("imap") as IMAPStore
            try {
                watch.within(times.login, "connect and log in") {
                    store.connect(account.host.trim(), account.portInUse, account.user, password)
                }
            } catch (e: Exception) {
                watch.close()
                runCatching { store.close() }
                throw e as? MailFailure ?: failure(e, password, account)
            }
            // The settings above leave no way to an unencrypted login; this is the same said twice.
            if (!store.isSSL) {
                watch.close()
                runCatching { store.close() }
                throw MailFailure("No encrypted connection to ${account.host.trim()}:${account.portInUse}.")
            }
            return ImapSession(store, password, account.user, watch, times)
        }

        /**
         * How chiro talks to a mail server: what [connect] gives the mail library, beside the
         * sockets it makes for it.
         */
        internal fun properties(
            account: MailAccount,
            times: ImapTimes = ImapTimes(),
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
                // No second try with other sockets when the first one failed.
                put("mail.imap.socketFactory.fallback", "false")
                // The password as a password, and nothing a server could talk chiro into instead.
                put("mail.imap.auth.mechanisms", "PLAIN LOGIN")
                put("mail.imap.connectiontimeout", times.connect.toMillis().toString())
                put("mail.imap.timeout", times.read.toMillis().toString())
                put("mail.imap.writetimeout", times.read.toMillis().toString())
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
