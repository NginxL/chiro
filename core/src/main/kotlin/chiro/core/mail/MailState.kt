package chiro.core.mail

import chiro.core.config.DataDir
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.time.LocalDate
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText

/** How far chiro has read a folder: the server's numbering of it, and the highest UID dealt with. */
@Serializable
data class MailFolderState(
    val uidValidity: Long = 0,
    val lastUid: Long = 0,
    /** A mail chiro could not import, and how often it tried: after [MOST_TRIES] it is left and the next one is read. */
    val stuckUid: Long? = null,
    val stuckTries: Int = 0,
    /**
     * A mail the bulk brake holds, and how many documents it would bring: while fewer are allowed
     * it is not fetched again to find out the same.
     */
    val heldUid: Long? = null,
    val heldNeeds: Int = 0,
) {
    companion object {
        const val MOST_TRIES = 3
    }
}

/** A mail, or a part of one, that chiro did not take: for the owner's page, the newest first. */
@Serializable
data class MailLeftRecord(
    val time: String,
    val folder: String,
    /** The address the mail says it is from; not verified. */
    val from: String? = null,
    val subject: String? = null,
    /** The part's name, for a part of a mail whose other parts were taken; null for a whole mail. */
    val name: String? = null,
    val reason: String,
)

/** How one mail account stands. */
@Serializable
data class MailAccountState(
    val folders: Map<String, MailFolderState> = emptyMap(),
    /** The day [taken] and [lifted] count for, in the vault's zone. */
    val day: String? = null,
    /** Documents taken on [day]. */
    val taken: Int = 0,
    /** How often the owner lifted the bulk brake on [day]: each allows a daily limit more. */
    val lifted: Int = 0,
    /** Whether the bulk brake stopped the last look. */
    val held: Boolean = false,
    /** The day a push last went out for the brake. */
    val heldPushed: String? = null,
    /** Mails that still waited in the folders when the last look ended. */
    val waiting: Int = 0,
    /** Mails on [day] from senders that are not on the account's list: left untouched, and only counted. */
    val unlisted: Int = 0,
    val lastLook: String? = null,
    val lastSuccess: String? = null,
    /** When a document last came in from this account. */
    val lastTaken: String? = null,
    /** Why the last look failed, as a sentence without the password; null when it worked. */
    val failure: String? = null,
    /** Looks that failed in a row. */
    val failures: Int = 0,
    val failurePushed: Boolean = false,
    /** What the owner should know about this server, such as that it cannot move mail. */
    val notes: List<String> = emptyList(),
    val left: List<MailLeftRecord> = emptyList(),
) {
    /** This state on [today]: yesterday's count and lifts are gone. */
    fun on(today: LocalDate): MailAccountState =
        if (day == today.toString()) {
            this
        } else {
            copy(day = today.toString(), taken = 0, lifted = 0, held = false, unlisted = 0)
        }

    /** The documents the brake allows on [day] with [dailyLimit]. */
    fun allowed(dailyLimit: Int): Int = dailyLimit * (1 + lifted)

    /** With [records] in front of [left], the newest [MOST_LEFT] kept. */
    fun leaving(records: List<MailLeftRecord>): MailAccountState =
        if (records.isEmpty()) this else copy(left = (records.reversed() + left).take(MOST_LEFT))

    companion object {
        const val MOST_LEFT = 50
    }
}

@Serializable
private data class MailStateFile(
    val accounts: Map<String, MailAccountState> = emptyMap(),
    /** The mails chiro has taken or finished, each by its key ([MailIntake.ledgerKey]), with the day it was seen. */
    val seen: Map<String, String> = emptyMap(),
)

/**
 * `mail.json` in chiro's data folder: how each mail account stands, and the ledger of the mails
 * chiro has taken, by a hash of their Message-ID and of the files they brought, so that the same
 * mail in a second account or in a folder read again is not taken twice. Never in the vault, and
 * in no backup.
 */
class MailStateStore(
    val file: Path,
    /** The most mails the ledger remembers at once. */
    private val mostSeen: Int = MOST_SEEN,
) {
    private val json =
        Json {
            ignoreUnknownKeys = true
            encodeDefaults = false
            explicitNulls = false
        }

    private var cached: MailStateFile? = null
    private var problem: String? = null

    /**
     * Why chiro reads no mail: its file is there and cannot be read. Null when all is well. An
     * empty state in its place would have every folder read as a new one, with the mail in it
     * marked or moved a second time and the day's limit begun again. So nothing is written over the
     * file, and what is kept until it is put right is kept in memory alone.
     */
    @Synchronized
    fun unreadable(): String? {
        read()
        return problem
    }

    private fun read(): MailStateFile =
        cached ?: (
            if (!file.exists()) {
                MailStateFile()
            } else {
                try {
                    json.decodeFromString(MailStateFile.serializer(), file.readText())
                } catch (e: Exception) {
                    problem =
                        "chiro cannot read ${file.fileName} in its data folder, where it keeps how far it has read " +
                        "each mail account (${e.javaClass.simpleName}). It reads no mail until the file is put " +
                        "right, or moved away and chiro started again: it then begins every folder as a new one."
                    MailStateFile()
                }
            }
        ).also { cached = it }

    private fun write(state: MailStateFile) {
        if (problem != null) {
            cached = state
            return
        }
        DataDir.ensure(file.parent)
        val temp = file.resolveSibling(".${file.fileName}.tmp")
        temp.writeText(json.encodeToString(MailStateFile.serializer(), state))
        Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        cached = state
    }

    @Synchronized
    fun get(id: String): MailAccountState = read().accounts[id] ?: MailAccountState()

    @Synchronized
    fun update(
        id: String,
        change: (MailAccountState) -> MailAccountState,
    ): MailAccountState {
        val all = read()
        val next = change(all.accounts[id] ?: MailAccountState())
        write(all.copy(accounts = all.accounts + (id to next)))
        return next
    }

    /** Forgets an account's state: it was removed. The ledger stays: its mails were still taken. */
    @Synchronized
    fun remove(id: String) {
        val all = read()
        if (id in all.accounts) write(all.copy(accounts = all.accounts - id))
    }

    /** Whether chiro has taken or finished the mail with this [key] ([MailIntake.ledgerKey]) before. */
    @Synchronized
    fun seen(key: String): Boolean = key in read().seen

    /** Remembers [key] as seen on [day], and forgets what was seen more than [KEEP_DAYS] days before it. */
    @Synchronized
    fun remember(
        key: String,
        day: LocalDate,
    ) {
        val all = read()
        val oldest = day.minusDays(KEEP_DAYS).toString()
        var seen = all.seen.filterValues { it >= oldest } + (key to day.toString())
        // Never more than a file can hold lightly: the oldest go first.
        if (seen.size > mostSeen) {
            seen =
                seen.entries
                    .sortedByDescending { it.value }
                    .take(mostSeen)
                    .associate { it.key to it.value }
        }
        write(all.copy(seen = seen))
    }

    companion object {
        /** How long a mail's Message-ID is remembered. A file's hash is known for as long as the vault holds it. */
        const val KEEP_DAYS = 730L

        /** The most mails remembered at once. */
        const val MOST_SEEN = 100_000

        /** `mail.json` in chiro's data folder, else in the vault's `.chiro/` for a run without one. */
        fun locate(
            vault: Path,
            data: Path? = DataDir.locate(),
        ): Path = DataDir.state(vault, data).resolve(DataDir.MAIL)
    }
}
