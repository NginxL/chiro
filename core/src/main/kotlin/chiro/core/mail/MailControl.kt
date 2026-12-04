package chiro.core.mail

import chiro.core.approval.Notifier
import chiro.core.classify.CloudClassifier
import chiro.core.config.DataDir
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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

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
    /**
     * The name the provider writes in front of its `Authentication-Results` header, as the newest
     * mails of the account's first folder have it: a proposal for [MailAccount.authserv]. Null
     * when they name none.
     */
    val authserv: String? = null,
    /** How many of the [sampled] mails name [authserv], and how many mails the proposal was read from. */
    val authservIn: Int = 0,
    val sampled: Int = 0,
    /**
     * What other mails among them name in the same place, the most frequent first. A mail can
     * bring such a header of its own making, and a few of them sent on purpose would otherwise
     * decide the proposal unseen.
     */
    val authservOthers: List<String> = emptyList(),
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
    /** The longest chiro reads one mail: taking it apart, reading its files, writing them into the inbox. */
    private val readingTime: Duration = Duration.ofMinutes(10),
) : AutoCloseable {
    private val intake = MailIntake(vault, staging, classifier, limits, clock, vault.zone)
    private val executor: ScheduledExecutorService =
        Executors.newSingleThreadScheduledExecutor { Thread(it, "chiro-mail").apply { isDaemon = true } }

    /** One look at a time, whoever asks: the schedule, the owner's "check now", a test. */
    private val looking = Any()
    private val running = ConcurrentHashMap.newKeySet<String>()

    @Volatile
    private var lastRound: Instant? = null

    /** How many documents the mail [one] just left for the bulk brake would bring. */
    private var over = 0

    /** Whether the owner was told that chiro's own file on mail cannot be read. */
    private var unreadablePushed = false

    /** The mail that is read now, or the last one. */
    @Volatile
    private var reading: Reading? = null

    /** One mail's reading, on a thread of its own. */
    private class Reading(
        val workspace: Path,
    ) {
        val done = CountDownLatch(1)

        /** Under this object's lock: whether the reading came to its end, */
        var ended = false

        /** and whether the look stopped waiting for it before that. Its files are then its own to clear. */
        var left = false
    }

    /**
     * Whether a mail that ran out of its time is still read. No other mail is read meanwhile: at
     * most one mail holds a thread, however many such mails come.
     */
    internal val stillReading: Boolean get() = reading?.let { it.done.count > 0 } == true

    /**
     * Runs [block], the reading of the mail in [workspace], on a thread of its own, and waits for
     * it for [readingTime]. A mail is written by a stranger, and reading one has no end chiro can
     * promise (a PDF's pages, an archive of text): without a limit, one mail would hold the thread
     * that reads every account. Past the limit the reading is told to stop and [TookTooLong] is
     * thrown; [block] is handed the question whether that has happened, and writes nothing into the
     * vault once it has.
     */
    private fun <T> read(
        workspace: Path,
        block: (gaveUp: () -> Boolean) -> T,
    ): T {
        val reading = Reading(workspace)
        this.reading = reading
        val outcome = AtomicReference<Result<T>>()
        val thread =
            Thread(
                {
                    try {
                        // An error too: a mail that ran the memory or the stack out failed its try, no more.
                        outcome.set(runCatching { block { synchronized(reading) { reading.left } } })
                    } finally {
                        // Whatever happened, the end is said: a reading never counted as ended would stop all mail.
                        val clear =
                            synchronized(reading) {
                                reading.ended = true
                                reading.left
                            }
                        try {
                            if (clear) intake.done(workspace)
                        } finally {
                            reading.done.countDown()
                        }
                    }
                },
                "chiro-mail-import",
            ).apply { isDaemon = true }
        thread.start()
        val inTime =
            try {
                reading.done.await(readingTime.toNanos(), TimeUnit.NANOSECONDS)
            } catch (e: InterruptedException) {
                // chiro is stopping.
                thread.interrupt()
                synchronized(reading) { reading.left = !reading.ended }
                throw e
            }
        if (!inTime) {
            // Told to stop: a read of a file or of the network ends there, a calculation may not.
            thread.interrupt()
            runCatching { reading.done.await(minOf(GRACE, readingTime).toMillis(), TimeUnit.MILLISECONDS) }
            val goesOn =
                synchronized(reading) {
                    reading.left = !reading.ended
                    reading.left
                }
            // Done after all, a moment late: then it is done.
            if (goesOn || outcome.get()?.isSuccess != true) throw TookTooLong(readingTime)
        }
        return (outcome.get() ?: Result.failure(IllegalStateException("a mail's reading ended without a result")))
            .getOrThrow()
    }

    /** A mail's reading did not come to an end in [time]. */
    private class TookTooLong(
        val time: Duration,
    ) : Exception()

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
        } catch (e: Throwable) {
            // An error too: one that leaves this method would end the schedule for good, without a word.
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
                } catch (e: Throwable) {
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
        settings.get().accounts.map { account ->
            val state = states.get(account.id).on(today())
            MailView(
                account,
                states.unreadable()?.let { state.copy(failure = it) } ?: state,
                account.id in running,
            )
        }

    /** Connects to [account] as it is given (saved or not) and lists its folders. Throws [MailFailure]. */
    fun test(
        account: MailAccount,
        secret: String,
    ): MailTest {
        // A test logs in at a server the caller names, as often as it is asked: so not as often as that.
        synchronized(tests) {
            val now = clock.instant()
            while (tests.isNotEmpty() && Duration.between(tests.first(), now) >= Duration.ofMinutes(1)) {
                tests.removeFirst()
            }
            if (tests.size >= TESTS_A_MINUTE) {
                throw MailFailure(
                    "chiro tests a connection $TESTS_A_MINUTE times a minute at most. Try again in a moment.",
                )
            }
            tests.addLast(now)
        }
        return connect(account, secret).use { session ->
            // Someone waits for the answer: the whole test has an end, however the server spreads its answers.
            session.endWithin(TEST, "the test of the connection")
            // The folders are the test; the provider's name is a proposal, and a folder without mail has none.
            val folders = session.folders()
            val names = runCatching { providers(account, session) }.getOrDefault(emptyList())
            val counted =
                names
                    .filterNotNull()
                    .groupingBy { it }
                    .eachCount()
                    .entries
                    .sortedByDescending { it.value }
            MailTest(
                folders,
                session.canMove,
                authserv = counted.firstOrNull()?.key,
                authservIn = counted.firstOrNull()?.value ?: 0,
                sampled = names.size,
                authservOthers = counted.drop(1).map { it.key }.take(OTHER_NAMES),
            )
        }
    }

    /** When the last tests of a connection began. */
    private val tests = ArrayDeque<Instant>()

    /**
     * The name each of the newest mails in [account]'s first folder carries in front of its
     * topmost header of checks; null for a mail that carries none.
     */
    private fun providers(
        account: MailAccount,
        session: ImapSession,
    ): List<String?> {
        val name =
            account.folders
                .firstOrNull()
                ?.folder
                ?.trim() ?: return emptyList()
        return session.open(name, write = false) { folder ->
            val (newest, _) = folder.after((folder.highestUid - SAMPLE).coerceAtLeast(0), SAMPLE)
            newest
                .mapNotNull { mail -> folder.head(mail.uid, limits.maxHeaderBytes.toInt()) }
                .map { MailAuth.authserv(MailIntake.authResults(it)) }
        }
    }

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
        val unreadable = states.unreadable()
        if (unreadable != null) {
            // Where chiro stood in each folder is not known: no mail is read, marked or moved.
            if (!unreadablePushed) {
                unreadablePushed = true
                warn("Mail: $unreadable")
                notifier?.notice("chiro: mail is not read", "$unreadable See Mail in chiro.", urgent = false)
            }
            return
        }
        states.update(id) { it.on(today()).copy(lastLook = now()) }
        val secret = password(account)
        if (secret.isNullOrEmpty()) {
            // No look that failed: nothing was tried. The page says what is missing, and no push
            // follows an account that was added a moment ago and waits for its password.
            states.update(id) { it.copy(failure = "${account.name} has no password yet.") }
            return
        }
        if (stillReading) {
            failed(account, MailFailure(STILL_READING))
            return
        }
        val before = states.get(id).taken
        try {
            connect(account, secret).use { session ->
                val notes = mutableListOf<String>()
                var waiting = 0
                var held = false
                var broken: MailFailure? = null
                // One account never keeps the others waiting for long: what is left waits for the next look.
                val until = System.nanoTime() + LOOK.toNanos()
                for (rule in account.folders) {
                    if (held) {
                        // The brake holds: only count what waits here.
                        waiting += session.open(rule.folder, write = false) { waitingIn(id, rule, it) }
                        continue
                    }
                    val read = folder(account, rule, session, notes, until)
                    waiting += read.waiting
                    held = read.held
                    broken = broken ?: read.failure
                }
                val failure = broken
                val state =
                    states.update(id) {
                        val read = it.copy(waiting = waiting, held = held, notes = notes.distinct())
                        if (failure == null) {
                            read.copy(lastSuccess = now(), failure = null, failures = 0, failurePushed = false)
                        } else {
                            read
                        }
                    }
                if (held) brakeHolds(account, state)
                // A mail that failed its try stopped its folder, not the look: said once the others are read.
                failure?.let { failed(account, it) }
            }
        } catch (e: MailFailure) {
            failed(account, e)
        } catch (e: Throwable) {
            // Whatever it was, its text may quote a mail or a login: only its kind is kept. An error
            // too (a mail that ran the memory or the stack out): the look failed, the thread goes on.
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

    /** How the look at one folder ended. */
    private class FolderRead(
        /** Mails that still wait in it. */
        val waiting: Int,
        /** Whether the bulk brake stopped the look. */
        val held: Boolean,
        /** A mail's try that failed: the folder waits at that mail for the next look. */
        val failure: MailFailure? = null,
    )

    /** One folder: the mail newer than the last chiro dealt with, oldest first. */
    private fun folder(
        account: MailAccount,
        rule: MailFolder,
        session: ImapSession,
        notes: MutableList<String>,
        until: Long,
    ): FolderRead {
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
                    // The server numbered the folder anew, and where chiro stood means nothing now. As for a
                    // folder read for the first time: never the old mail unless the rule asks for it.
                    known.uidValidity != validity -> {
                        val from = if (rule.existing) "reads it from the start" else "goes on with the next mail"
                        notes += "The server numbered ${rule.folder} anew, so chiro $from."
                        if (rule.existing) 0 else folder.highestUid
                    }
                    else -> known.lastUid
                }
            if (known == null || known.uidValidity != validity) position(id, rule, validity, last)
            val (batch, total) = folder.after(last, limits.perRun)
            var dealt = 0
            var held = false
            var failure: MailFailure? = null
            for (mail in batch) {
                if (System.nanoTime() - until > 0) break
                val state = states.get(id)
                val room = state.allowed(account.dailyLimit) - state.taken
                // Also a mail an earlier look found to bring more than is allowed: not fetched again to find out the same.
                if (room <= 0 || neededAt(id, rule, mail.uid) > room) {
                    held = true
                    break
                }
                if (stillReading) {
                    // The mail before ran out of its time and is still read: that was its try, and this is none.
                    failure = MailFailure(STILL_READING)
                    break
                }
                // Counted before the try, not after it failed: a mail that takes the whole process down
                // with it is counted too, and cannot do so at every start for ever.
                val tried = triesAt(id, rule, mail.uid)
                val gaveUp = "chiro could not import it"
                if (tried >= MailFolderState.MOST_TRIES) {
                    refused(account, rule, null, null, null, MailRefused.Why.UNREADABLE.wire, gaveUp)
                    position(id, rule, validity, mail.uid)
                    dealt++
                    continue
                }
                trying(id, rule, validity, last = mail.uid - 1, uid = mail.uid, tries = tried + 1)
                try {
                    if (!one(account, rule, folder, mail, canMove = session.canMove, notes, room)) {
                        // The mail would bring more than the brake allows: it waits, whole, and so does what follows.
                        trying(id, rule, validity, last = mail.uid - 1, uid = mail.uid, tries = tried, needs = over)
                        held = true
                        break
                    }
                } catch (e: Throwable) {
                    // The connection is gone: the look ends here, and the next one starts at this mail.
                    // That is no try at the mail.
                    if (e is MailFailure && !session.alive) {
                        trying(id, rule, validity, last = mail.uid - 1, uid = mail.uid, tries = tried)
                        throw e
                    }
                    // The server would not hand this one mail out, or the import itself broke, be it
                    // by an error (a mail that ran the memory or the stack out). A few tries, in case
                    // it was the disk or a busy vault; then the mail is left where it is, so that one
                    // mail never blocks a folder.
                    if (tried + 1 < MailFolderState.MOST_TRIES) {
                        // This folder waits at the mail for the next look; the account's other folders are still read.
                        failure = e as? MailFailure
                            ?: MailFailure(
                                if (e is TookTooLong) {
                                    "chiro did not get through a mail from ${rule.folder} in ${e.time.said()}."
                                } else {
                                    "chiro could not import a mail from ${rule.folder}: ${e.javaClass.simpleName}."
                                },
                            )
                        break
                    }
                    val why = if (e is MailFailure) "the mail server did not hand it out" else gaveUp
                    refused(account, rule, null, null, null, MailRefused.Why.UNREADABLE.wire, why)
                }
                position(id, rule, validity, mail.uid)
                dealt++
            }
            FolderRead(total - dealt, held, failure)
        }
    }

    /** How many documents the mail [uid] of [rule]'s folder would bring, as a look found that left it for the bulk brake; 0 when none did. */
    private fun neededAt(
        id: String,
        rule: MailFolder,
        uid: Long,
    ): Int =
        states
            .get(id)
            .folders[rule.folder]
            ?.takeIf { it.heldUid == uid }
            ?.heldNeeds ?: 0

    private fun position(
        id: String,
        rule: MailFolder,
        validity: Long,
        uid: Long,
    ) {
        states.update(id) { it.copy(folders = it.folders + (rule.folder to MailFolderState(validity, uid))) }
    }

    /** How often chiro has tried the mail [uid] of [rule]'s folder without getting to its end. */
    private fun triesAt(
        id: String,
        rule: MailFolder,
        uid: Long,
    ): Int =
        states
            .get(id)
            .folders[rule.folder]
            ?.takeIf { it.stuckUid == uid }
            ?.stuckTries ?: 0

    /**
     * Writes down that the mail [uid] has been tried [tries] times, with the folder's position
     * still before it; with [needs], that it would bring that many documents and waits for the
     * bulk brake.
     */
    private fun trying(
        id: String,
        rule: MailFolder,
        validity: Long,
        last: Long,
        uid: Long,
        tries: Int,
        needs: Int = 0,
    ) {
        states.update(id) {
            val lastUid = it.folders[rule.folder]?.lastUid ?: last
            val state =
                MailFolderState(
                    validity,
                    lastUid,
                    stuckUid = uid.takeIf { tries > 0 },
                    stuckTries = tries,
                    heldUid = uid.takeIf { needs > 0 },
                    heldNeeds = needs,
                )
            it.copy(folders = it.folders + (rule.folder to state))
        }
    }

    /**
     * One mail: fetched, known or taken, written into the audit log, and then left, marked or
     * moved. False when it would bring more documents than [room], what the bulk brake still
     * allows today: then nothing of it was taken, and it waits.
     */
    private fun one(
        account: MailAccount,
        rule: MailFolder,
        folder: ImapSession.OpenFolder,
        waiting: WaitingMail,
        canMove: Boolean,
        notes: MutableList<String>,
        room: Int,
    ): Boolean {
        val id = account.id
        val listed = account.senders.isNotEmpty()
        if (listed) {
            // Who the mail says it is from, by its first bytes: a stranger's mail is not even fetched.
            val head = folder.head(waiting.uid, limits.maxHeaderBytes.toInt()) ?: return true
            if (!account.allows(MailIntake.sender(head))) return unlisted(id)
        }
        val tooLarge = "larger than ${limits.maxBytes shr 20} MiB"
        if (waiting.size > limits.maxBytes) {
            refused(account, rule, null, null, null, MailRefused.Why.TOO_LARGE.wire, tooLarge)
            return true
        }
        val workspace = intake.workspace()
        try {
            val raw = workspace.resolve("mail.eml")
            try {
                if (!folder.download(waiting.uid, raw, limits.maxBytes)) return true
            } catch (e: MailRefused) {
                refused(account, rule, null, null, null, e.why.wire, tooLarge)
                return true
            }
            if (listed) {
                // Asked again of the mail as it now lies here, and then of the provider: an address
                // on the list is only a claim until the provider that took the mail in confirms it.
                val from = MailIntake.sender(raw, limits.maxHeaderBytes)
                if (from == null || !account.allows(from)) return unlisted(id)
                val checks = MailIntake.authResults(raw, limits.maxHeaderBytes)
                if (!MailAuth.verified(checks, account.authserv.orEmpty(), from)) {
                    val key = MailIntake.key(MailIntake.messageId(raw, limits.maxHeaderBytes), raw)
                    refused(
                        account,
                        rule,
                        from,
                        null,
                        key,
                        NOT_VERIFIED,
                        "your mail provider did not confirm the sender",
                    )
                    return true
                }
            }
            // The mail's name in the audit log: the hash of its Message-ID.
            val key = MailIntake.key(MailIntake.messageId(raw, limits.maxHeaderBytes), raw)
            val taken =
                try {
                    read(workspace) { gaveUp ->
                        intake.take(account, raw, workspace, rule.take, room, states::seen, gaveUp)
                    }
                } catch (e: MailRefused) {
                    val from = MailIntake.sender(raw, limits.maxHeaderBytes)
                    refused(account, rule, from, null, key, e.why.wire, e.message ?: e.why.wire)
                    return true
                }
            val from = taken.mail.sender
            if (taken.duplicate) {
                // The same mail, in a second account or in a folder read again.
                audit(account, "known", rule, from, key)
                finish(rule, folder, waiting.uid, canMove, notes)
                return true
            }
            if (taken.over > 0) {
                over = taken.over
                return false
            }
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
                    taken.ledger.forEach { states.remember(it, today()) }
                    states.update(id) { it.copy(taken = it.taken + taken.docs.size, lastTaken = time).leaving(left) }
                    audit(account, "added", rule, from, key, docs = taken.docs)
                    finish(rule, folder, waiting.uid, canMove, notes)
                }
                taken.known > 0 -> {
                    // Every file of it is in the vault already: finished, with nothing added.
                    taken.ledger.forEach { states.remember(it, today()) }
                    states.update(id) { it.leaving(left) }
                    audit(account, "known", rule, from, key)
                    finish(rule, folder, waiting.uid, canMove, notes)
                }
                // Nothing chiro takes: an ordinary mail. It stays as it is; parts it named are on the page.
                else -> states.update(id) { it.leaving(left) }
            }
            return true
        } finally {
            // A reading that still goes on clears its files itself, when it ends.
            val goesOn = reading?.takeIf { it.workspace == workspace }?.let { synchronized(it) { it.left } } == true
            if (!goesOn) intake.done(workspace)
        }
    }

    /**
     * A mail from a sender who is not on the account's list: left as it is, and counted. Not
     * named on the page and not in the audit log, which would otherwise list all the owner's mail.
     */
    private fun unlisted(id: String): Boolean {
        states.update(id) { it.copy(unlisted = it.unlisted + 1) }
        return true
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

        /** The longest one look at one account takes before it leaves the rest for the next. */
        private val LOOK: Duration = Duration.ofMinutes(15)

        /** A look that fails this often in a row is pushed to the owner's phone, once. */
        const val FAILURES_BEFORE_PUSH = 3

        /** The audit record's `error` for a mail from a listed address that the provider did not confirm. */
        const val NOT_VERIFIED = "sender not verified"

        /** How long a reading that was told to stop is waited for, before the look goes on without it. */
        private val GRACE: Duration = Duration.ofSeconds(5)

        private const val STILL_READING =
            "chiro is still reading a mail that did not come to an end in its time. No other mail is read until " +
                "it has, or until chiro is started again."

        /** The longest a test of an account takes once chiro is logged in. */
        private val TEST: Duration = Duration.ofMinutes(1)

        /** How many of the newest mails a test of an account reads the provider's name from. */
        private const val SAMPLE = 10

        /** How many names beside the proposed one a test reports. */
        private const val OTHER_NAMES = 3

        /** How many tests of a connection chiro runs in a minute, whichever accounts they are for. */
        const val TESTS_A_MINUTE = 6

        /**
         * Where a mail's files wait while they are read: a folder of its own in chiro's data
         * folder, else in the system's temporary folder. Never in the vault, and emptied at every
         * start.
         */
        fun staging(data: Path? = DataDir.locate()): Path =
            data?.resolve(DataDir.MAIL_STAGING) ?: Path.of(System.getProperty("java.io.tmpdir")).resolve("chiro-mail")
    }
}
