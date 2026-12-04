package chiro.core.mail

import chiro.core.config.DataDir
import chiro.core.config.SecretNames
import chiro.core.config.SettingsFile
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.nio.file.Path

/** One folder of a mail account, and what chiro does with the mail in it. */
@Serializable
data class MailFolder(
    /** The folder's name as the mail server has it, such as `INBOX` or `Archive/Invoices`. */
    val folder: String,
    /**
     * What chiro takes from a mail: its attachments ([TAKE_ATTACHMENTS]), or the attachments and
     * the mail itself as a document, as its original with the text beside it ([TAKE_MARKDOWN]) or
     * printed as a PDF that carries the original ([TAKE_PDF]).
     */
    val take: String = TAKE_ATTACHMENTS,
    /** What happens to a mail chiro is done with: [AFTER_LEAVE], [AFTER_READ] or [AFTER_MOVE]. */
    val after: String = AFTER_LEAVE,
    /** For [AFTER_MOVE]: the folder a finished mail goes to. */
    val moveTo: String? = null,
    /** Whether the mail already in the folder when chiro first reads it is taken too. */
    val existing: Boolean = false,
) {
    fun problems(): List<String> {
        val problems = mutableListOf<String>()
        if (!usable(folder)) problems += "A folder needs a name of at most $MAX_NAME characters, without line breaks."
        if (take !in TAKES) problems += "What chiro takes from a mail is one of: ${TAKES.joinToString()}."
        if (after !in AFTERS) problems += "After a mail is done, chiro can: ${AFTERS.joinToString()}."
        val to = moveTo?.trim()?.ifEmpty { null }
        when {
            after == AFTER_MOVE && to == null -> problems += "Moving finished mail needs the folder it goes to."
            after == AFTER_MOVE && !usable(to!!) ->
                problems += "The folder for finished mail needs a name of at most $MAX_NAME characters."
            after == AFTER_MOVE && to.equals(folder.trim(), ignoreCase = true) ->
                problems += "Finished mail cannot move into the folder it is read from."
        }
        return problems
    }

    companion object {
        const val TAKE_ATTACHMENTS = "attachments"
        const val TAKE_MARKDOWN = "markdown"
        const val TAKE_PDF = "pdf"
        val TAKES = listOf(TAKE_ATTACHMENTS, TAKE_MARKDOWN, TAKE_PDF)

        const val AFTER_LEAVE = "leave"
        const val AFTER_READ = "read"
        const val AFTER_MOVE = "move"
        val AFTERS = listOf(AFTER_LEAVE, AFTER_READ, AFTER_MOVE)

        const val MAX_NAME = 200

        private fun usable(name: String): Boolean {
            val trimmed = name.trim()
            return trimmed.isNotEmpty() && trimmed.length <= MAX_NAME && trimmed.none { it.isISOControl() }
        }
    }
}

/**
 * A mail account chiro reads over IMAP. A setting of this server, since it names a server and a
 * login; its password is never part of it and comes from chiro's secret lookup under
 * [passwordVariable].
 */
@Serializable
data class MailAccount(
    /** A short lowercase name: a document's `source: mail:<id>`, and the password's name. */
    val id: String,
    val name: String = id,
    val host: String,
    /** The server's port; null for the usual one of [security]. */
    val port: Int? = null,
    /** [SECURITY_TLS] or [SECURITY_STARTTLS]. There is no way to connect without TLS. */
    val security: String = SECURITY_TLS,
    /** The login name. */
    val user: String,
    val enabled: Boolean = true,
    val folders: List<MailFolder> = listOf(MailFolder("INBOX")),
    /** The bulk brake: the documents chiro takes from this account in a day. */
    val dailyLimit: Int = DAILY_LIMIT,
    /**
     * The senders whose mail chiro takes: addresses (`rechnung@stadtwerke.example`) and domains
     * (`@musterbank.example`), lower case. Empty: every sender's. With a list, a mail is taken
     * only when its `From` address is on it and the provider named [authserv] says the address is
     * real ([MailAuth]).
     */
    val senders: List<String> = emptyList(),
    /**
     * The name the account's mail provider writes in front of its `Authentication-Results`
     * header, such as `mx.example.net`; a provider with several servers is named by the domain
     * they share. Needed for [senders]: who sent a mail is only what the provider checked.
     */
    val authserv: String? = null,
) {
    /** The port chiro connects to. */
    val portInUse: Int get() = port ?: if (security == SECURITY_STARTTLS) 143 else 993

    /** `mail:<id>`: a document's `source`, and who an audit record is by. */
    val source: String get() = "$SOURCE_PREFIX$id"

    /** The name of its password in chiro's secret lookup: `CHIRO_MAIL_<ID>_PASSWORD`. */
    val passwordVariable: String get() = passwordVariable(id)

    /** Whether [senders] lets a mail from [address] in: no list, the address itself, or its domain. */
    fun allows(address: String?): Boolean {
        if (senders.isEmpty()) return true
        val from = address?.trim()?.lowercase() ?: return false
        val at = from.lastIndexOf('@')
        if (at <= 0) return false
        return senders.any { entry ->
            val wanted = entry.trim().lowercase()
            if (wanted.startsWith("@")) from.substring(at) == wanted else from == wanted
        }
    }

    /** What is wrong with this account as a setting, each as a sentence; empty when it can be saved. */
    fun problems(): List<String> {
        val problems = mutableListOf<String>()
        if (!ID.matches(id)) {
            problems += "An id is 1 to 32 lowercase letters, digits and single hyphens, and starts with a letter."
        }
        if (name.isBlank() || name.length > 80) problems += "An account needs a name of at most 80 characters."
        if (!HOST.matches(host.trim())) {
            problems += "The server is a host name or an address, such as imap.example.org, without a scheme or a port."
        }
        if (port != null && port !in 1..65535) problems += "A port is a number from 1 to 65535."
        if (security !in SECURITIES) {
            problems += "The connection is tls or starttls: chiro does not read mail over an unencrypted one."
        }
        if (user.isBlank() || user.length > 200 || user.any { it.isISOControl() }) {
            problems += "An account needs its login name, at most 200 characters."
        }
        if (folders.isEmpty()) problems += "An account needs at least one folder to read."
        if (folders.size > MAX_FOLDERS) problems += "An account reads at most $MAX_FOLDERS folders."
        folders.forEach { problems += it.problems() }
        val names = folders.map { it.folder.trim().lowercase() }
        if (names.size != names.toSet().size) problems += "Each folder has one rule: a folder is listed twice."
        val done =
            folders
                .filter { it.after == MailFolder.AFTER_MOVE }
                .mapNotNull { it.moveTo?.trim()?.lowercase() }
        if (done.any { it in names }) {
            problems += "A folder for finished mail cannot be one chiro reads: it would take the mail again."
        }
        if (dailyLimit !in 1..MAX_DAILY_LIMIT) {
            problems += "The daily limit is a number of documents from 1 to $MAX_DAILY_LIMIT."
        }
        if (senders.size > MAX_SENDERS) problems += "A list of senders has at most $MAX_SENDERS entries."
        if (senders.any { !SENDER.matches(it) }) {
            problems +=
                "A sender is an address such as rechnung@stadtwerke.example, or a domain written @musterbank.example, in lower case."
        }
        val server = authserv?.trim()?.ifEmpty { null }
        if (server != null && !AUTHSERV.matches(server)) {
            problems += "The name your provider signs its checks with is a host name, such as mx.example.net."
        }
        if (senders.isNotEmpty() && server == null) {
            problems +=
                "A list of senders needs the name your mail provider writes in front of its " +
                "Authentication-Results header: without it, anyone could write a listed address into a mail."
        }
        return problems.distinct()
    }

    companion object {
        const val SECURITY_TLS = "tls"
        const val SECURITY_STARTTLS = "starttls"
        val SECURITIES = listOf(SECURITY_TLS, SECURITY_STARTTLS)

        const val SOURCE_PREFIX = "mail:"
        const val DAILY_LIMIT = 50
        const val MAX_DAILY_LIMIT = 10_000
        const val MAX_FOLDERS = 20
        const val MAX_SENDERS = 200

        /** `name@domain` or `@domain`, lower case, without blanks. */
        private val SENDER =
            Regex(
                """(?=.{3,254}$)[^\s@*\p{Lu}\p{Cc}]{0,64}@[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?(?:\.[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?)+""",
            )
        private val AUTHSERV =
            Regex(
                """(?=.{1,253}$)[A-Za-z0-9_](?:[A-Za-z0-9_-]{0,61}[A-Za-z0-9_])?(?:\.[A-Za-z0-9_](?:[A-Za-z0-9_-]{0,61}[A-Za-z0-9_])?)+""",
            )

        val ID = Regex("(?=.{1,32}$)[a-z][a-z0-9]*(?:-[a-z0-9]+)*")

        /** A host name, an IPv4 address or an IPv6 address in brackets or not: no scheme, path, port or blank. */
        private val HOST =
            Regex("""(?=.{1,253}$)(?:[A-Za-z0-9](?:[A-Za-z0-9-]*[A-Za-z0-9])?\.?)+|\[?[0-9A-Fa-f:.]+]?""")

        /** `CHIRO_MAIL_<ID>_PASSWORD`: the id in capitals, `-` as `_`. */
        fun passwordVariable(id: String): String = SecretNames.mailPassword(id)
    }
}

/** The `mail` part of `settings.json`: the accounts, and how often chiro looks at them. */
@Serializable
data class MailSettings(
    val accounts: List<MailAccount> = emptyList(),
    /** Minutes between two looks at every account. */
    val everyMinutes: Int = EVERY_MINUTES,
) {
    fun find(id: String): MailAccount? = accounts.firstOrNull { it.id == id }

    fun problems(): List<String> {
        val problems = mutableListOf<String>()
        if (everyMinutes !in 1..MAX_EVERY_MINUTES) {
            problems += "chiro looks for mail every 1 to $MAX_EVERY_MINUTES minutes."
        }
        if (accounts.size > MAX_ACCOUNTS) problems += "chiro reads at most $MAX_ACCOUNTS mail accounts."
        if (accounts.map { it.id }.toSet().size != accounts.size) problems += "Two accounts have the same id."
        accounts.forEach { problems += it.problems() }
        return problems.distinct()
    }

    companion object {
        const val EVERY_MINUTES = 5
        const val MAX_EVERY_MINUTES = 1440
        const val MAX_ACCOUNTS = 20
    }
}

/** Where [MailSettings] are kept: the `mail` part of `settings.json`; every other part stays as it is. */
class MailSettingsStore(
    val file: Path,
) {
    private val json =
        Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
        }

    /** The settings; none when the file has no `mail` part, or it cannot be read as one. */
    fun get(): MailSettings =
        SettingsFile
            .part(file, KEY)
            ?.let { runCatching { json.decodeFromJsonElement(MailSettings.serializer(), it) }.getOrNull() }
            ?: MailSettings()

    fun save(settings: MailSettings) {
        SettingsFile.write(file, KEY, json.encodeToJsonElement(MailSettings.serializer(), settings))
    }

    companion object {
        private const val KEY = "mail"

        /** `settings.json` in chiro's data folder, else in the vault's `.chiro/`, for a run without one. */
        fun locate(
            vault: Path,
            data: Path? = DataDir.locate(),
        ): Path = DataDir.state(vault, data).resolve(DataDir.SETTINGS)
    }
}
