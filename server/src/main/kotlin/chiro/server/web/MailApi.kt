package chiro.server.web

import chiro.core.config.SecretNames
import chiro.core.journal.AuditRecord
import chiro.core.mail.MailAccount
import chiro.core.mail.MailControl
import chiro.core.mail.MailFailure
import chiro.core.mail.MailFolder
import chiro.core.mail.MailLimits
import chiro.core.mail.MailSettings
import chiro.core.mail.MailSettingsStore
import chiro.core.mail.MailView
import chiro.core.util.Ulid
import io.ktor.http.HttpStatusCode
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import org.slf4j.LoggerFactory

/** One folder of a mail account and its rule, as the Mail page shows and sends it. */
@Serializable
data class MailFolderView(
    val folder: String = "",
    /** `attachments`, `markdown` or `pdf`. */
    val take: String = MailFolder.TAKE_ATTACHMENTS,
    /** `leave`, `read` or `move`. */
    val after: String = MailFolder.AFTER_LEAVE,
    val moveTo: String? = null,
    val existing: Boolean = false,
)

/** A mail, or a part of one, that chiro did not take. What it says of itself is the sender's word. */
@Serializable
data class MailLeftView(
    val time: String,
    val folder: String,
    val from: String? = null,
    val subject: String? = null,
    /** The part's name, when the rest of the mail was taken. */
    val name: String? = null,
    val reason: String,
)

/** A mail account as the Mail page shows it: its settings, where its password comes from, how it stands. */
@Serializable
data class MailAccountView(
    val id: String,
    val name: String,
    val host: String,
    /** The port as set; null for the usual one. */
    val port: Int? = null,
    val portInUse: Int,
    val security: String,
    val user: String,
    val enabled: Boolean,
    val folders: List<MailFolderView>,
    val dailyLimit: Int,
    val senders: List<String> = emptyList(),
    val authserv: String? = null,
    /** Where its password comes from, never the password. */
    val password: KeyView,
    /** Whether chiro looks at it now. */
    val running: Boolean = false,
    val lastLook: String? = null,
    val lastSuccess: String? = null,
    val lastTaken: String? = null,
    /** Why the last look failed, as a sentence; null when it worked or there was none. */
    val failure: String? = null,
    /** Documents taken today, and how many the bulk brake allows today. */
    val taken: Int = 0,
    val allowed: Int = 0,
    /** The bulk brake stopped the last look. */
    val held: Boolean = false,
    /** Mails that still waited when the last look ended. */
    val waiting: Int = 0,
    /** Today's mails from senders that are not on its list. */
    val unlisted: Int = 0,
    val notes: List<String> = emptyList(),
    val left: List<MailLeftView> = emptyList(),
)

@Serializable
data class MailPageView(
    val accounts: List<MailAccountView>,
    /** Minutes between two looks at every account. */
    val everyMinutes: Int,
    /** Whether accounts can be added here: only with a place for this server's settings. */
    val editable: Boolean,
    /** Whether passwords can be set in the web app, and what to do when they cannot. */
    val store: StoreView? = null,
    /** The largest mail chiro takes, in MiB. */
    val maxMegabytes: Int = (MailLimits().maxBytes shr 20).toInt(),
)

@Serializable
data class MailAccountRequest(
    val id: String? = null,
    val name: String = "",
    val host: String = "",
    val port: Int? = null,
    val security: String = MailAccount.SECURITY_TLS,
    val user: String = "",
    val enabled: Boolean = true,
    val folders: List<MailFolderView> = listOf(MailFolderView("INBOX")),
    val dailyLimit: Int = MailAccount.DAILY_LIMIT,
    val senders: List<String> = emptyList(),
    val authserv: String? = null,
)

@Serializable
data class MailRhythm(
    val everyMinutes: Int = MailSettings.EVERY_MINUTES,
)

/** What a test of an account's connection found. */
@Serializable
data class MailTestView(
    val ok: Boolean,
    val message: String,
    /** The account's folders, as the server names them. */
    val folders: List<String> = emptyList(),
    /** The name the provider signs its checks of senders with, as the newest mails have it. */
    val authserv: String? = null,
)

/**
 * The Mail page: the accounts chiro reads over IMAP, like backup targets. An account is a setting
 * of this server; its password is a secret of its own, set with the keys API under
 * `CHIRO_MAIL_<ID>_PASSWORD` and never part of anything here.
 */
internal fun Route.mailRoutes(context: OwnerContext) {
    get("/mail") {
        val settings = context.mailSettings?.get() ?: MailSettings()
        val views = context.mail?.views().orEmpty()
        call.respond(
            MailPageView(
                accounts = views.map { view(context, it) },
                everyMinutes = settings.everyMinutes,
                editable = context.mail != null && context.mailSettings != null,
                store = StoreView.of(context.secretResolver.status()),
            ),
        )
    }
    post("/mail/rhythm") {
        val r = call.receive<MailRhythm>()
        val store = store(context)
        save(store, store.get().copy(everyMinutes = r.everyMinutes))
        call.respond(Done(message = "chiro looks for mail every ${minutes(r.everyMinutes)}."))
    }
    post("/mail/accounts") {
        val r = call.receive<MailAccountRequest>()
        val store = store(context)
        val account = cleaned(r, r.id.orEmpty().trim())
        val settings = store.get()
        if (settings.find(account.id) != null) {
            throw ApiException(HttpStatusCode.Conflict, "A mail account \"${account.id}\" exists already.")
        }
        save(store, settings.copy(accounts = settings.accounts + account))
        // Whatever chiro knew under this id belonged to an account that is gone.
        context.mail?.forget(account.id)
        changed(context, account, "added", "${account.user} at ${account.host.trim()}")
        val hint =
            if (context.secretResolver.value(account.passwordVariable).isNullOrEmpty()) {
                " Set its password next: chiro reads no mail from it until then."
            } else {
                ""
            }
        call.respond(Done(message = "Added ${account.name}.$hint"))
    }
    post("/mail/accounts/{id}") {
        val r = call.receive<MailAccountRequest>()
        val store = store(context)
        val before = own(store, call.parameters["id"])
        // Its id stays: documents name it as their source, and the password's name is made from it.
        val account = cleaned(r, before.id)
        val settings = store.get()
        save(store, settings.copy(accounts = settings.accounts.map { if (it.id == before.id) account else it }))
        // A password set in the web app was set for one login at one server: an account pointed
        // elsewhere does not take it along.
        val moved = account.host.trim() != before.host.trim() || account.user != before.user
        val cleared =
            if (moved && forgetPassword(context, before)) {
                " Its password was set here for the old login and is cleared: set it again for the new one."
            } else {
                ""
            }
        // Another mailbox: how far chiro had read the old one says nothing about it.
        if (moved) context.mail?.forget(before.id)
        if (account != before) changed(context, account, "changed", what(before, account))
        call.respond(Done(message = "Saved ${account.name}.$cleared"))
    }
    post("/mail/accounts/{id}/remove") {
        val store = store(context)
        val account = own(store, call.parameters["id"])
        save(store, store.get().let { s -> s.copy(accounts = s.accounts.filterNot { it.id == account.id }) })
        context.mail?.forget(account.id)
        val cleared = if (forgetPassword(context, account)) " Its password in the web app is cleared too." else ""
        changed(context, account, "removed", "chiro reads no mail from it any more")
        call.respond(Done(message = "Removed ${account.name}. The documents it brought stay.$cleared"))
    }
    post("/mail/accounts/{id}/check") {
        val account = own(store(context), call.parameters["id"])
        if (context.mail?.check(account.id) != true) throw ApiException(HttpStatusCode.NotFound, NO_ACCOUNT)
        call.respond(Done(message = "chiro looks at ${account.name} now."))
    }
    // The bulk brake held mail back today: the owner lets a daily limit more in.
    post("/mail/accounts/{id}/lift") {
        val account = own(store(context), call.parameters["id"])
        if (context.mail?.lift(account.id) != true) {
            throw ApiException(HttpStatusCode.Conflict, "Nothing of ${account.name} is held back today.")
        }
        val more = if (account.dailyLimit == 1) "1 more document" else "${account.dailyLimit} more documents"
        call.respond(Done(message = "${account.name} may bring $more today."))
    }
    // Signs in and lists the folders: the address answers, the certificate holds and the password
    // is taken. No mail is taken and none is marked.
    post("/mail/accounts/{id}/test") {
        val account = own(store(context), call.parameters["id"])
        val mail = context.mail ?: throw ApiException(HttpStatusCode.NotFound, NO_ACCOUNT)
        val secret = context.secretResolver.value(account.passwordVariable)
        if (secret.isNullOrEmpty()) {
            call.respond(MailTestView(false, "${account.name} has no password yet. Set it, then test again."))
            return@post
        }
        val test =
            try {
                val found = withContext(Dispatchers.IO) { mail.test(account, secret) }
                val missing = account.folders.map { it.folder.trim() }.filterNot { it in found.folders }
                val said =
                    buildString {
                        val folders = if (found.folders.size == 1) "1 folder" else "${found.folders.size} folders"
                        append("${account.name} answers and has $folders.")
                        if (missing.isNotEmpty()) {
                            append(" It has no folder named ${missing.joinToString { "\"$it\"" }}: check the spelling.")
                        }
                        if (!found.canMove && account.folders.any { it.after == MailFolder.AFTER_MOVE }) {
                            append(
                                " It cannot move one mail on its own, so chiro would mark finished mail read instead.",
                            )
                        }
                    }
                MailTestView(missing.isEmpty(), said, found.folders, found.authserv)
            } catch (e: MailFailure) {
                // Its words are chiro's own, with the password blanked.
                MailTestView(false, sentence(e.message ?: "The test failed."))
            } catch (e: Exception) {
                // Whatever it was, its text may quote the server or the login: only its kind is said.
                MailTestView(false, "The test broke off: ${e.javaClass.simpleName}.")
            }
        call.respond(test)
    }
}

private const val NO_ACCOUNT = "This mail account is not set up (any more)."

private fun minutes(n: Int): String = if (n == 1) "minute" else "$n minutes"

private fun store(context: OwnerContext): MailSettingsStore =
    context.mailSettings?.takeIf { context.mail != null }
        ?: throw ApiException(
            HttpStatusCode.Conflict,
            "This chiro has no place for its settings, so mail accounts cannot be added.",
        )

private fun own(
    store: MailSettingsStore,
    id: String?,
): MailAccount = id?.let { store.get().find(it) } ?: throw ApiException(HttpStatusCode.NotFound, NO_ACCOUNT)

/** Saves [settings], or answers 400 with what is wrong with them. */
private fun save(
    store: MailSettingsStore,
    settings: MailSettings,
) {
    val problems = settings.problems()
    if (problems.isNotEmpty()) throw ApiException(HttpStatusCode.BadRequest, problems.joinToString(" "))
    store.save(settings)
}

/** The request as an account with [id], its texts trimmed; what is wrong with it is said when it is saved. */
private fun cleaned(
    r: MailAccountRequest,
    id: String,
): MailAccount =
    MailAccount(
        id = id,
        name =
            r.name
                .trim()
                .replace(Regex("\\s+"), " ")
                .ifEmpty { id },
        host = r.host.trim(),
        port = r.port,
        security = r.security,
        user = r.user.trim(),
        enabled = r.enabled,
        folders =
            r.folders.map {
                val move = it.after == MailFolder.AFTER_MOVE
                MailFolder(
                    folder = it.folder.trim(),
                    take = it.take,
                    after = it.after,
                    moveTo =
                        it.moveTo
                            ?.trim()
                            ?.ifEmpty { null }
                            .takeIf { move },
                    existing = it.existing,
                )
            },
        dailyLimit = r.dailyLimit,
        senders =
            r.senders
                .map { it.trim().lowercase() }
                .filter { it.isNotEmpty() }
                .distinct(),
        authserv =
            r.authserv
                ?.trim()
                ?.trimEnd('.')
                ?.lowercase()
                ?.ifEmpty { null },
    )

/** What changed between [before] and [after], in a few words for the owner's phone. */
private fun what(
    before: MailAccount,
    after: MailAccount,
): String =
    listOfNotNull(
        "it now signs in as ${after.user} at ${after.host.trim()}"
            .takeIf {
                after.host.trim() != before.host.trim() ||
                    after.user != before.user ||
                    after.portInUse != before.portInUse
            },
        "its folders or their rules".takeIf { after.folders != before.folders },
        "its list of senders".takeIf { after.senders != before.senders || after.authserv != before.authserv },
        "its daily limit is ${after.dailyLimit}".takeIf { after.dailyLimit != before.dailyLimit },
        (if (after.enabled) "it is on again" else "it is off").takeIf { after.enabled != before.enabled },
        "its name".takeIf { after.name != before.name },
    ).joinToString("; ").ifEmpty { "its settings" }

/**
 * A mail account is a way into the inbox that anyone who knows its address can write to: adding,
 * changing or removing one is a record in the audit log and a push to the owner's phone.
 */
private fun changed(
    context: OwnerContext,
    account: MailAccount,
    change: String,
    detail: String,
) {
    runCatching {
        context.vault.audit()?.append(
            AuditRecord(
                by = "user",
                request = Ulid.next(),
                tool = MailControl.TOOL,
                decision = "account_$change",
                target = account.id,
            ),
        )
    }.onFailure { LoggerFactory.getLogger("chiro.mail").warn("The audit log was not written: {}", it.message) }
    context.notifier?.notice(
        "chiro: mail account ${account.name} $change",
        "${account.name} was $change in the web app: $detail. If you did not do this, sign out every browser and " +
            "check the Mail page.",
        urgent = change != "removed",
    )
}

/** Clears [account]'s password in the web app, with an audit record and a push; false when it had none there. */
private fun forgetPassword(
    context: OwnerContext,
    account: MailAccount,
): Boolean {
    val name = SecretNames.mailPassword(account.id)
    if (name !in context.secretResolver.stored()) return false
    return runCatching { changeSecret(context, name, null) != null }.getOrDefault(false)
}

private fun view(
    context: OwnerContext,
    view: MailView,
): MailAccountView {
    val account = view.account
    val state = view.state
    return MailAccountView(
        id = account.id,
        name = account.name,
        host = account.host,
        port = account.port,
        portInUse = account.portInUse,
        security = account.security,
        user = account.user,
        enabled = account.enabled,
        folders = account.folders.map { MailFolderView(it.folder, it.take, it.after, it.moveTo, it.existing) },
        dailyLimit = account.dailyLimit,
        senders = account.senders,
        authserv = account.authserv,
        password = KeyView.of(context.secretResolver.state(account.passwordVariable)),
        running = view.running,
        lastLook = state.lastLook,
        lastSuccess = state.lastSuccess,
        lastTaken = state.lastTaken,
        failure = state.failure,
        taken = state.taken,
        allowed = state.allowed(account.dailyLimit),
        held = state.held,
        waiting = state.waiting,
        unlisted = state.unlisted,
        notes = state.notes,
        left = state.left.map { MailLeftView(it.time, it.folder, it.from, it.subject, it.name, it.reason) },
    )
}
