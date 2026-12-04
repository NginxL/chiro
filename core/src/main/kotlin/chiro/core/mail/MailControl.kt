package chiro.core.mail

import chiro.core.approval.Notifier
import chiro.core.classify.CloudClassifier
import chiro.core.journal.AuditRecord
import chiro.core.service.VaultService
import chiro.core.util.Ulid
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.nio.file.Path
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/** One mail account as the web app shows it. */
data class MailView(
    val account: MailAccount,
    val state: MailAccountState,
    /** Whether chiro is looking at it now. */
    val running: Boolean,
)

/** What a test of an account's connection found. */
data class MailTest(
    val folders: List<String>,
    /** Whether the server can move a mail into a done folder. */
    val canMove: Boolean,
)

/**
 * The mail accounts, read on a thread of their own every few minutes. For each folder of each
 * account that is on, chiro asks for the mail newer than the last it dealt with, takes each one
 * into the inbox ([MailIntake]), and then does what the folder's rule says: nothing, mark it read,
 * or move it to a done folder. It never deletes a mail.
 *
 * Mail is the one way in that anyone can write to, so a look has brakes: a mail past a limit is
 * left where it is, an account takes at most its daily limit of documents, and a mail chiro has
 * taken before (by its Message-ID, across accounts) is not taken again.
 */
class MailControl(
    private val vault: VaultService,
    private val settings: MailSettingsStore,
    private val states: MailStateStore,
    /** Where a mail's files wait while they are read: outside the vault. */
    staging: Path,
    /** An account's password, from chiro's secret lookup; null when none is set. Never kept here. */
    private val password: (MailAccount) -> String?,
    private val notifier: Notifier? = null,
    private val clock: Clock = Clock.systemUTC(),
    private val log: (String) -> Unit = {},
    private val warn: (String) -> Unit = {},
    classifier: () -> CloudClassifier? = { null },
    private val limits: MailLimits = MailLimits(),
    /** How chiro reaches an account: the real server, or a test's. */
    private val connect: (
        MailAccount,
        String,
    ) -> ImapSession = { account, secret -> ImapSession.connect(account, secret) },
    /** After a look that took documents: the server wakes what reads the inbox. */
    private val onTaken: () -> Unit = {},
) : AutoCloseable {
    private val intake = MailIntake(vault, staging, classifier, limits, clock)
    private val executor: ScheduledExecutorService =
        Executors.newSingleThreadScheduledExecutor { Thread(it, "chiro-mail").apply { isDaemon = true } }

    /** One look at a time, whoever asks: the schedule, the owner's "check now", a test. */
    private val looking = Any()
    private val running = ConcurrentHashMap.newKeySet<String>()

    @Volatile
    private var lastRound: Instant? = null

    /** Looks at the accounts every [MailSettings.everyMinutes], from a minute after the start. */
    fun start(): MailControl {
        intake.sweep()
        executor.scheduleWithFixedDelay(::tick, TICK.toSeconds(), TICK.toSeconds(), TimeUnit.SECONDS)
        return this
    }

    private fun tick() {
        try {
            val every = Duration.ofMinutes(settings.get().everyMinutes.toLong())
            val last = lastRound
            if (last != null && Duration.between(last, clock.instant()) < every) return
            runAll()
        } catch (e: Exception) {
            warn("Mail: a look broke off: ${e.javaClass.simpleName}")
        }
    }

    /** One look at every account that is on. */
    fun runAll() {
        lastRound = clock.instant()
        settings
            .get()
            .accounts
            .filter { it.enabled }
            .forEach { run(it) }
    }

    /** The owner's "check now": soon, on the mail thread. False when there is no such account. */
    fun check(id: String): Boolean {
        val account = settings.get().find(id) ?: return false
        try {
            running += id
            executor.execute {
                try {
                    run(account)
                } catch (e: Exception) {
                    warn("Mail: a look at ${account.name} broke off: ${e.javaClass.simpleName}")
                }
            }
        } catch (_: RejectedExecutionException) {
            running -= id
        }
        return true
    }

    /**
     * The owner lifts [id]'s bulk brake for today: a daily limit more may come in, and a look
     * follows. False when the brake holds nothing.
     */
    fun lift(id: String): Boolean {
        val today = today()
        if (!states.get(id).on(today).held) return false
        states.update(id) { it.on(today).let { s -> s.copy(lifted = s.lifted + 1, held = false) } }
        return check(id)
    }

    fun views(): List<MailView> =
        settings.get().accounts.map {
            MailView(
                it,
                states.get(it.id).on(today()),
                it.id in running,
            )
        }

    /** Connects to [account] as it is given (saved or not) and lists its folders. Throws [MailFailure]. */
    fun test(
        account: MailAccount,
        secret: String,
    ): MailTest = connect(account, secret).use { session -> MailTest(session.folders(), session.canMove) }

    /** Forgets what chiro knew of [id]'s folders: the account was removed. */
    fun forget(id: String) = states.remove(id)

    private fun today(): LocalDate = LocalDate.ofInstant(clock.instant(), vault.zone)

    private fun now(): String = clock.instant().toString()

    /** One look at [account]; for tests and "check now", on the caller's thread. */
    fun run(account: MailAccount) {
        synchronized(looking) {
            running += account.id
            try {
                look(account)
            } finally {
                running -= account.id
            }
        }
    }

    private fun look(account: MailAccount) {
        val id = account.id
        states.update(id) { it.on(today()).copy(lastLook = now()) }
        val secret = password(account)
        if (secret.isNullOrEmpty()) {
            return failed(account, MailFailure("${account.name} has no password yet.", login = true))
        }
        val before = states.get(id).taken
        try {
            connect(account, secret).use { session ->
                val notes = mutableListOf<String>()
                var waiting = 0
                var held = false
                for (rule in account.folders) {
                    if (held) {
                        // The brake holds: only count what waits here.
                        waiting += session.open(rule.folder, write = false) { waitingIn(id, rule, it) }
                        continue
                    }
                    val (left, stopped) = folder(account, rule, session, notes)
                    waiting += left
                    held = stopped
                }
                val state =
                    states.update(id) {
                        it.copy(
                            lastSuccess = now(),
                            failure = null,
                            failures = 0,
                            failurePushed = false,
                            waiting = waiting,
                            held = held,
                            notes = notes.distinct(),
                        )
                    }
                if (held) brakeHolds(account, state)
            }
        } catch (e: MailFailure) {
            failed(account, e)
        } catch (e: Exception) {
            // Whatever it was, its text may quote a mail or a login: only its kind is kept.
            failed(account, MailFailure("chiro could not finish the look: ${e.javaClass.simpleName}."))
        }
        val taken = states.get(id).taken - before
        if (taken > 0) {
            log("Mail: ${account.name}: $taken ${if (taken == 1) "document" else "documents"} into the inbox")
            runCatching { vault.sync() }
            onTaken()
        }
    }

    /** How many mails in [rule]'s folder chiro has not dealt with. */
    private fun waitingIn(
        id: String,
        rule: MailFolder,
        folder: ImapSession.OpenFolder,
    ): Int {
        val known = states.get(id).folders[rule.folder] ?: return 0
        if (known.uidValidity != folder.uidValidity) return 0
        return folder.after(known.lastUid, 0).second
    }

    /**
     * One folder: the mail newer than the last chiro dealt with, oldest first. Returns how many
     * still wait, and whether the bulk brake stopped the look.
     */
    private fun folder(
        account: MailAccount,
        rule: MailFolder,
        session: ImapSession,
        notes: MutableList<String>,
    ): Pair<Int, Boolean> {
        val id = account.id
        val move = rule.after == MailFolder.AFTER_MOVE
        if (move && !session.canMove) {
            notes += "This server cannot move one mail without touching others, so chiro marks finished mail in " +
                "${rule.folder} read instead of moving it."
        }
        return session.open(rule.folder, write = rule.after != MailFolder.AFTER_LEAVE) { folder ->
            val validity = folder.uidValidity
            val known = states.get(id).folders[rule.folder]
            val last =
                when {
                    // A folder chiro reads for the first time: from the next mail on, unless its rule says otherwise.
                    known == null -> if (rule.existing) 0 else folder.highestUid
                    // The server numbered the folder anew: read it again; what was taken is known by its Message-ID.
                    known.uidValidity != validity -> 0
                    else -> known.lastUid
                }
            if (known == null || known.uidValidity != validity) position(id, rule, validity, last)
            val (batch, total) = folder.after(last, limits.perRun)
            var dealt = 0
            var held = false
            for (mail in batch) {
                val state = states.get(id)
                if (state.taken >= state.allowed(account.dailyLimit)) {
                    held = true
                    break
                }
                try {
                    one(account, rule, folder, mail, canMove = session.canMove, notes)
                } catch (e: MailFailure) {
                    throw e
                } catch (e: Exception) {
                    // Not the server: the import itself broke. A few tries, in case it was the disk or
                    // a busy vault; then this mail is left where it is, so one mail never blocks a folder.
                    if (stuck(id, rule, validity, last = mail.uid - 1, uid = mail.uid) < MailFolderState.MOST_TRIES) {
                        throw MailFailure(
                            "chiro could not import a mail from ${rule.folder}: ${e.javaClass.simpleName}.",
                        )
                    }
                    refused(
                        account,
                        rule,
                        null,
                        null,
                        null,
                        MailRefused.Why.UNREADABLE.wire,
                        "chiro could not import it",
                    )
                }
                position(id, rule, validity, mail.uid)
                dealt++
            }
            (total - dealt) to held
        }
    }

    private fun position(
        id: String,
        rule: MailFolder,
        validity: Long,
        uid: Long,
    ) {
        states.update(id) { it.copy(folders = it.folders + (rule.folder to MailFolderState(validity, uid))) }
    }

    /** Counts one more failed try at the mail [uid], with the folder's position still before it; returns the tries. */
    private fun stuck(
        id: String,
        rule: MailFolder,
        validity: Long,
        last: Long,
        uid: Long,
    ): Int {
        val before = states.get(id).folders[rule.folder]
        val tries = if (before?.stuckUid == uid) before.stuckTries + 1 else 1
        val lastUid = before?.lastUid ?: last
        states.update(id) {
            it.copy(
                folders =
                    it.folders + (rule.folder to MailFolderState(validity, lastUid, uid, tries)),
            )
        }
        return tries
    }

    /** One mail: fetched, known or taken, written into the audit log, and then left, marked or moved. */
    private fun one(
        account: MailAccount,
        rule: MailFolder,
        folder: ImapSession.OpenFolder,
        waiting: WaitingMail,
        canMove: Boolean,
        notes: MutableList<String>,
    ) {
        val id = account.id
        if (waiting.size > limits.maxBytes) {
            return refused(
                account,
                rule,
                null,
                null,
                null,
                MailRefused.Why.TOO_LARGE.wire,
                "larger than ${limits.maxBytes shr 20} MiB",
            )
        }
        val workspace = intake.workspace()
        try {
            val raw = workspace.resolve("mail.eml")
            try {
                if (!folder.download(waiting.uid, raw, limits.maxBytes)) return
            } catch (e: MailRefused) {
                return refused(account, rule, null, null, null, e.why.wire, "larger than ${limits.maxBytes shr 20} MiB")
            }
            val key = MailIntake.key(MailIntake.messageId(raw, limits.maxHeaderBytes), raw)
            if (states.seen(key)) {
                audit(account, "known", rule, null, key)
                return finish(rule, folder, waiting.uid, canMove, notes)
            }
            val taken =
                try {
                    intake.take(account, raw, workspace)
                } catch (e: MailRefused) {
                    val from = MailIntake.sender(raw, limits.maxHeaderBytes)
                    return refused(account, rule, from, null, key, e.why.wire, e.message ?: e.why.wire)
                }
            val from = taken.mail.from.singleOrNull()
            val time = now()
            val left =
                taken.left.map {
                    MailLeftRecord(
                        time,
                        rule.folder,
                        from,
                        taken.mail.subject,
                        it.name,
                        it.reason,
                    )
                }
            when {
                taken.docs.isNotEmpty() -> {
                    states.remember(key, today())
                    states.update(id) { it.copy(taken = it.taken + taken.docs.size, lastTaken = time).leaving(left) }
                    audit(account, "added", rule, from, key, docs = taken.docs)
                    finish(rule, folder, waiting.uid, canMove, notes)
                }
                taken.known > 0 -> {
                    // Every file of it is in the vault already: finished, with nothing added.
                    states.remember(key, today())
                    states.update(id) { it.leaving(left) }
                    audit(account, "known", rule, from, key)
                    finish(rule, folder, waiting.uid, canMove, notes)
                }
                // Nothing chiro takes: an ordinary mail. It stays as it is; parts it named are on the page.
                else -> states.update(id) { it.leaving(left) }
            }
        } finally {
            intake.done(workspace)
        }
    }

    /**
     * What the folder's rule says happens to a mail chiro is done with. Never a delete. A server
     * that refuses (a folder that is read-only, a done folder it will not make) does not undo the
     * intake and does not stop the folder: the mail stays, and the page says why.
     */
    private fun finish(
        rule: MailFolder,
        folder: ImapSession.OpenFolder,
        uid: Long,
        canMove: Boolean,
        notes: MutableList<String>,
    ) {
        fun read() {
            try {
                folder.markRead(uid)
            } catch (e: MailFailure) {
                notes += "chiro could not mark finished mail in ${rule.folder} read. ${e.message}"
            }
        }
        when (rule.after) {
            MailFolder.AFTER_READ -> read()
            MailFolder.AFTER_MOVE -> {
                val to = rule.moveTo!!.trim()
                val moved =
                    canMove &&
                        try {
                            folder.move(uid, to)
                        } catch (e: MailFailure) {
                            notes +=
                                "chiro could not move finished mail from ${rule.folder} to $to, and marks it read instead. ${e.message}"
                            false
                        }
                if (!moved) read()
            }
        }
    }

    /** A mail chiro did not take at all: on the page, in the audit log, and untouched in its folder. */
    private fun refused(
        account: MailAccount,
        rule: MailFolder,
        from: String?,
        subject: String?,
        key: String?,
        error: String,
        reason: String,
    ) {
        states.update(
            account.id,
        ) { it.leaving(listOf(MailLeftRecord(now(), rule.folder, from, subject, null, reason))) }
        audit(account, "refused", rule, from, key, error = error)
    }

    private fun audit(
        account: MailAccount,
        decision: String,
        rule: MailFolder,
        from: String?,
        key: String?,
        docs: List<String> = emptyList(),
        error: String? = null,
    ) {
        runCatching {
            vault.audit()?.append(
                AuditRecord(
                    by = account.source,
                    request = Ulid.next(clock.instant()),
                    tool = TOOL,
                    decision = decision,
                    docs = docs.ifEmpty { null },
                    files = docs.size.takeIf { it > 0 },
                    error = error,
                    // Where it lay, who it says it is from, and which mail: never its subject or its text.
                    args =
                        buildJsonObject {
                            put("folder", rule.folder)
                            from?.let { put("from", it) }
                            key?.let { put("message", it) }
                        },
                ),
            )
        }.onFailure { warn("Mail: the audit log was not written: ${it.javaClass.simpleName}") }
    }

    private fun failed(
        account: MailAccount,
        failure: MailFailure,
    ) {
        val words = failure.message ?: "The look failed."
        val state = states.update(account.id) { it.copy(failure = words, failures = it.failures + 1) }
        warn("Mail: ${account.name}: $words")
        if (state.failures >= FAILURES_BEFORE_PUSH && !state.failurePushed) {
            states.update(account.id) { it.copy(failurePushed = true) }
            notifier?.notice(
                "chiro: mail account ${account.name} fails",
                "$words See Mail in chiro.",
                urgent = false,
            )
        }
    }

    private fun brakeHolds(
        account: MailAccount,
        state: MailAccountState,
    ) {
        val day = today().toString()
        if (state.heldPushed == day) return
        states.update(account.id) { it.copy(heldPushed = day) }
        val words =
            "${account.name} brought ${state.taken} documents today, its limit is " +
                "${state.allowed(account.dailyLimit)}. ${state.waiting} more " +
                "${if (state.waiting == 1) "mail waits" else "mails wait"} in the mailbox."
        warn("Mail: $words")
        notifier?.notice("chiro: mail from ${account.name} is held", "$words See Mail in chiro.", urgent = true)
    }

    override fun close() {
        executor.shutdownNow()
    }

    companion object {
        /** The audit records' `tool`. */
        const val TOOL = "mail"

        /** How often the schedule asks whether a round is due. */
        private val TICK: Duration = Duration.ofMinutes(1)

        /** A look that fails this often in a row is pushed to the owner's phone, once. */
        const val FAILURES_BEFORE_PUSH = 3
    }
}
