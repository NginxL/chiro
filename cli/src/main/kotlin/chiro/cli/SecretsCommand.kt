package chiro.cli

import chiro.core.knownsecrets.Age
import chiro.core.knownsecrets.KnownSecret
import chiro.core.knownsecrets.KnownSecrets
import chiro.core.knownsecrets.KnownSecretsStore
import chiro.core.knownsecrets.KnownSecretsUnavailable
import chiro.core.knownsecrets.SecretType
import chiro.core.util.Ulid
import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.CliktError
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.subcommands
import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.arguments.optional
import com.github.ajalt.clikt.parameters.groups.OptionGroup
import com.github.ajalt.clikt.parameters.groups.provideDelegate
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.options.required
import com.github.ajalt.clikt.parameters.types.choice
import com.github.ajalt.clikt.parameters.types.path
import java.time.LocalDate
import kotlin.io.path.Path
import kotlin.io.path.isRegularFile
import kotlin.io.path.readText

/**
 * `chiro known-secrets` (once `chiro secrets`, still an alias): your own names, numbers and
 * addresses, redacted before anything else.
 */
class KnownSecretsCommand : CliktCommand(name = "known-secrets") {
    override fun help(context: Context) =
        "The known-secrets list: your own names and numbers, redacted first.\n\n" +
            "Your own and your family's names, address, IBANs and ID numbers, kept encrypted outside the vault " +
            "and redacted before any other detection. The key is chiro's master key, CHIRO_SECRETS_KEY or " +
            "CHIRO_SECRETS_KEY_FILE (chiro keygen makes one), the list from CHIRO_SECRETS (default ${KnownSecretsStore.DEFAULT_FILE})."

    override fun run() = Unit
}

fun knownSecretsCommand() =
    KnownSecretsCommand().subcommands(
        SecretsKeygen(),
        SecretsList(),
        SecretsAdd(),
        SecretsRemove(),
        SecretsImport(),
        SecretsExport(),
        SecretsTest(),
    )

/** `--file` and `--key-file`, over the environment's settings. */
class StoreOptions : OptionGroup() {
    val file by option(
        "--file",
        help = "The encrypted list (default CHIRO_SECRETS, else ${KnownSecretsStore.DEFAULT_FILE})",
    ).path()
    val keyFile by option(
        "--key-file",
        help = "An age key file (default CHIRO_SECRETS_KEY or CHIRO_SECRETS_KEY_FILE)",
    ).path(mustExist = true)

    fun store(): KnownSecretsStore =
        try {
            KnownSecretsStore.fromEnvironment(file = file, keyFile = keyFile)
                ?: throw CliktError(
                    "No master key: set CHIRO_SECRETS_KEY (see chiro keygen) or pass --key-file.",
                    statusCode = 2,
                )
        } catch (e: KnownSecretsUnavailable) {
            throw CliktError(e.message, statusCode = 2)
        }

    fun load(): Pair<KnownSecretsStore, KnownSecrets> {
        val store = store()
        return try {
            store to store.load()
        } catch (e: KnownSecretsUnavailable) {
            throw CliktError(e.message, statusCode = 2)
        }
    }
}

/** What a listing shows of a value: its first letter per word and the last two characters of a number. */
internal fun masked(value: String): String =
    if (value.count { it.isDigit() } * 2 >= value.count { it.isLetterOrDigit() }) {
        value.dropLast(2).map { if (it.isLetterOrDigit()) '•' else it }.joinToString("") + value.takeLast(2)
    } else {
        value.split(' ').joinToString(" ") { w -> w.take(1) + "•".repeat((w.length - 1).coerceAtLeast(0)) }
    }

/** Prints a new master key as the line for `.env`, with a comment that says what it is. */
private fun CliktCommand.printMasterKey() {
    val identity = Age.generateIdentity()
    // A line of its own when appended to a file that does not end with one; on a terminal, no gap.
    if (System.console() == null) echo("")
    echo(
        "# chiro's master key, made ${LocalDate.now()}: it encrypts the keys and passwords set in the web app " +
            "and the known-secrets list. Keep a copy offline. Public key ${Age.recipientOf(identity)}",
    )
    echo("CHIRO_SECRETS_KEY=$identity")
}

/** `chiro keygen`: chiro's master key, the one secret in its environment. */
class Keygen : CliktCommand(name = "keygen") {
    override fun help(context: Context) =
        "Print a new master key for chiro's .env.\n\n" +
            "It is the line CHIRO_SECRETS_KEY=AGE-SECRET-KEY-1…, the one secret chiro's environment needs: it " +
            "encrypts the keys and passwords set in the web app and the known-secrets list. Append it without " +
            "showing it: docker compose exec -T chiro chiro keygen >> .env, then docker compose up -d. Keep a " +
            "copy offline: without it, what is set in the web app cannot be read. A key that is in use already " +
            "stays: a new one cannot open what the old one encrypted."

    override fun run() = printMasterKey()
}

class SecretsKeygen : CliktCommand(name = "keygen") {
    override fun help(context: Context) =
        "Print a new master key (the same as chiro keygen).\n\n" +
            "It is the line CHIRO_SECRETS_KEY=AGE-SECRET-KEY-1… for chiro's .env file. Append it without showing " +
            "it: chiro known-secrets keygen >> .env. Keep a copy offline."

    override fun run() = printMasterKey()
}

class SecretsList : CliktCommand(name = "list") {
    override fun help(context: Context) = "List the entries, their values masked unless --show."

    private val options by StoreOptions()
    private val show by option("--show", help = "Show the values in full").flag()

    override fun run() {
        val (store, secrets) = options.load()
        if (secrets.isEmpty) {
            echo("No known secrets in ${store.file}. Add one with chiro known-secrets add.")
            return
        }
        for (s in secrets.entries) {
            val value = if (show) s.value else masked(s.value)
            echo("${s.id.takeLast(6)}  %-16s %s%s".format(s.type.wire, value, s.note?.let { "  ($it)" }.orEmpty()))
        }
        echo("${plural(secrets.entries.size, "entry", "entries")} in ${store.file}.")
    }
}

class SecretsAdd : CliktCommand(name = "add") {
    override fun help(context: Context) =
        "Add an entry.\n\nLeave <value> out to type it at the prompt, so it stays out of your shell history."

    private val options by StoreOptions()
    private val type by option("--type", help = "What it is")
        .choice(*SecretType.entries.map { it.wire }.toTypedArray())
        .required()
    private val note by option("--note", help = "Yours, to tell entries apart; never matched")
    private val value by argument("VALUE", help = "The name or number; leave it out to type it at a prompt").optional()

    override fun run() {
        val (store, secrets) = options.load()
        val text =
            (
                value ?: run {
                    System.err.print("Value: ")
                    System.err.flush()
                    readlnOrNull()
                }
            )?.trim()
        if (text.isNullOrEmpty()) throw CliktError("No value given.", statusCode = 2)
        val entry = KnownSecret(Ulid.next(), SecretType.of(type)!!, text, note?.ifBlank { null })
        store.save(secrets.plus(entry))
        echo(
            "Added ${entry.id.takeLast(
                6,
            )} (${entry.type.wire}, ${masked(entry.value)}); ${plural(secrets.entries.size + 1, "entry", "entries")}.",
        )
    }
}

class SecretsRemove : CliktCommand(name = "remove") {
    override fun help(context: Context) = "Remove an entry."

    private val options by StoreOptions()
    private val id by argument(
        "ID",
        help = "The entry's id, or its last characters as chiro known-secrets list shows them",
    )

    override fun run() {
        val (store, secrets) = options.load()
        val entry =
            secrets.entry(id) ?: throw CliktError("No entry ends with $id, or more than one does.", statusCode = 2)
        store.save(secrets.without(entry.id))
        echo(
            "Removed ${entry.id.takeLast(
                6,
            )} (${entry.type.wire}); ${plural(secrets.entries.size - 1, "entry", "entries")}.",
        )
    }
}

class SecretsImport : CliktCommand(name = "import") {
    override fun help(context: Context) =
        "Add the entries of a plain YAML list.\n\n" +
            "The list as chiro known-secrets export writes it. --replace drops the current entries first. " +
            "Delete the plain file afterwards."

    private val options by StoreOptions()
    private val source by argument("FILE", help = "The YAML file, or - for standard input")
    private val replace by option("--replace", help = "Replace the list instead of adding to it").flag()

    override fun run() {
        val (store, secrets) = options.load()
        val text = readInput(source)
        val incoming =
            try {
                KnownSecrets.parse(text)
            } catch (e: IllegalArgumentException) {
                throw CliktError(e.message, statusCode = 2)
            }
        val base = if (replace) emptyList() else secrets.entries
        val ids = base.map { it.id }.toSet()
        val added = incoming.entries.filterNot { it.id in ids }
        store.save(KnownSecrets(base + added))
        echo(
            "Imported ${plural(added.size, "entry", "entries")}; ${base.size + added.size} in ${store.file}. " +
                "Delete the plain file now.",
        )
    }
}

class SecretsExport : CliktCommand(name = "export") {
    override fun help(context: Context) =
        "Print the list as plain YAML.\n\nEdit it and import it again with --replace. It is in clear text: never " +
            "put it into the vault."

    private val options by StoreOptions()

    override fun run() {
        val (_, secrets) = options.load()
        echo(secrets.render(), trailingNewline = false)
    }
}

class SecretsTest : CliktCommand(name = "test") {
    override fun help(context: Context) =
        "Print a text with every known secret replaced, to check what the list finds.\n\n" +
            "Each known secret it finds becomes <TYPE>; near matches count too."

    private val options by StoreOptions()
    private val source by argument("FILE", help = "A text file, or - for standard input")

    override fun run() {
        val (_, secrets) = options.load()
        val text = readInput(source)
        val sb = StringBuilder(text)
        val found = secrets.find(text)
        for (m in found.sortedByDescending { it.start }) sb.replace(m.start, m.end, "<${m.type.placeholder}>")
        echo(sb.toString())
        val near = found.count { it.edits > 0 }
        System.err.println(
            "${plural(found.size, "known secret")} found" +
                when {
                    near == 0 -> "."
                    found.size == 1 -> " (a near match)."
                    near == 1 -> " (one of them a near match)."
                    else -> " ($near of them near matches)."
                },
        )
    }
}

/** The text of [source], a file, or standard input for `-`. */
private fun readInput(source: String): String {
    if (source == "-") return generateSequence(::readlnOrNull).joinToString("\n")
    val file = Path(source)
    if (!file.isRegularFile()) throw CliktError("There is no file \"$source\".", statusCode = 2)
    return file.readText()
}
