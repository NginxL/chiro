package chiro.cli

import chiro.core.BuildInfo
import chiro.core.init.StarterScheme
import chiro.core.init.VaultFolder
import chiro.core.init.VaultInitializer
import chiro.core.policy.Policies
import chiro.core.policy.TierResolver
import chiro.core.search.Embedder
import chiro.core.search.SearchIndex
import chiro.core.service.Doctor
import chiro.core.service.IdentityRepair
import chiro.core.vault.FingerprintCache
import chiro.core.vault.Location
import chiro.core.vault.Problem
import chiro.core.vault.VaultScanner
import chiro.core.vault.VaultSnapshot
import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.CliktError
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.ProgramResult
import com.github.ajalt.clikt.core.UsageError
import com.github.ajalt.clikt.core.parse
import com.github.ajalt.clikt.core.subcommands
import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.arguments.multiple
import com.github.ajalt.clikt.parameters.groups.provideDelegate
import com.github.ajalt.clikt.parameters.options.default
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.options.versionOption
import com.github.ajalt.clikt.parameters.types.choice
import com.github.ajalt.clikt.parameters.types.int
import com.github.ajalt.clikt.parameters.types.path
import java.util.Locale
import java.util.logging.Level
import java.util.logging.Logger
import java.util.logging.SimpleFormatter
import kotlin.system.exitProcess

/** The owner's CLI. It runs on the server, next to the vault; remote clients use the API instead. */
class Chiro : CliktCommand(name = "chiro") {
    init {
        versionOption("${BuildInfo.version} (${BuildInfo.commit})")
    }

    private val debug by option(
        "--debug",
        help = "Show chiro's log lines, and the whole stack trace when something fails",
    ).flag()

    override fun help(context: Context) = "The owner's commands for a chiro vault, run on the server."

    override fun helpEpilog(context: Context) =
        "Exit codes: 0 done; 1 the check found problems, or the change was refused or failed; 2 wrong usage."

    override fun aliases() = mapOf("secrets" to listOf("known-secrets"))

    override fun run() {
        Cli.debug = debug
        quietLogging(debug)
    }
}

/** What the whole run shares: the system's language, read before [main] sets the root locale, and `--debug`. */
internal object Cli {
    /** The language of the system chiro runs on, e.g. "de"; the default for new vaults' folder names. */
    var systemLanguage: String = Locale.getDefault().language

    var debug: Boolean = false

    /** de on a German system, en everywhere else. */
    fun defaultLang(): String = if (systemLanguage == "de") "de" else "en"
}

/** The help line every command that takes a vault shows. */
internal const val VAULT_HELP = "The vault's folder (in the container: /vault)"

/** "1 entry", "3 entries". */
internal fun plural(
    n: Int,
    one: String,
    many: String = "${one}s",
) = "$n ${if (n == 1) one else many}"

/**
 * Log lines from the vault service and Lucene go through java.util.logging: one line each, warnings
 * and up only, so they do not drown the output; with --debug everything from INFO.
 */
internal fun quietLogging(debug: Boolean) {
    System.setProperty("java.util.logging.SimpleFormatter.format", "%4\$s: %5\$s%6\$s%n")
    val root = Logger.getLogger("")
    root.level = if (debug) Level.INFO else Level.WARNING
    root.handlers.forEach {
        it.level = root.level
        it.formatter = SimpleFormatter()
    }
    // Lucene's hint at a JVM flag that only speeds up vector search; no news for the owner.
    LUCENE_VECTORS.level = if (debug) Level.INFO else Level.OFF
}

/** Held here: java.util.logging keeps loggers weakly, and a collected one forgets its level. */
private val LUCENE_VECTORS: Logger = Logger.getLogger("org.apache.lucene.internal.vectorization.VectorizationProvider")

class Init : CliktCommand(name = "init") {
    override fun help(context: Context) =
        "Create a new, empty vault from the starter structure.\n\n" +
            "The vault gets the starter structure's areas and categories with their folder notes, and chiro's " +
            "policies, clients and mirrors files in 00-09. --use, --form, --staff and --country choose its " +
            "folders, as the setup page asks; --dry-run shows them and creates nothing."

    private val vault by argument(
        "VAULT",
        help = "Folder to create; must not exist or be empty (chiro's .chiro/ cache aside)",
    ).path()
    private val lang by option(
        "--lang",
        help = "Language of the folder names (default: de on a German system, else en)",
    ).choice("de", "en")
    private val from by option(
        "--from",
        help = "Take areas, categories and ID folders from an existing Johnny.Decimal folder (folders only)",
    ).path(mustExist = true, canBeFile = false)
    private val dryRun by option("--dry-run", help = "Show the folders and rules; create nothing").flag()
    private val starter by StarterAnswers()

    override fun run() {
        if (from != null && starter.answers.isNotEmpty()) {
            throw CliktError(
                "--use, --form, --staff and --country choose the starter structure's folders; with --from they " +
                    "come from that folder.",
                statusCode = 2,
            )
        }
        when (VaultFolder.of(vault)) {
            VaultFolder.BLANK -> {}
            VaultFolder.VAULT -> throw CliktError(
                "$vault holds a vault already; chiro init only creates new ones.",
                statusCode = 2,
            )
            VaultFolder.FOREIGN ->
                throw CliktError(
                    "${VaultFolder.refusal(vault)}, so chiro init writes nothing into it: it makes a vault only in " +
                        "an empty or missing folder. chiro import <source> <vault> brings this folder's files into " +
                        "one and only reads them.",
                    statusCode = 2,
                )
        }
        val scheme =
            try {
                StarterScheme.bundled(lang ?: Cli.defaultLang(), starter.answers)
            } catch (e: IllegalArgumentException) {
                throw CliktError(e.message, statusCode = 2)
            }
        if (dryRun) {
            show(scheme)
            return
        }
        val result =
            try {
                VaultInitializer(scheme).let { init ->
                    from?.let { init.initFrom(vault, it) }
                        ?: init.init(vault)
                }
            } catch (e: IllegalArgumentException) {
                throw CliktError(e.message, statusCode = 2)
            }
        echo(
            "Created a vault in $vault: ${result.folders} folders with their folder notes, and chiro's policies, " +
                "clients and mirrors files.",
        )
        if (from == null) {
            echo("Its starter structure is the one for ${StarterAnswers.describe(scheme)}.")
        }
        echo("Next: start the server with this folder as its vault, then run")
        echo("    chiro passkeys enroll $vault --name <this device>")
        echo("for the link that signs your browser in.")
    }

    /** The folders and rules [scheme] would create, without creating them. */
    private fun show(scheme: StarterScheme) {
        if (from != null) {
            echo("Would create a vault in $vault with the folders of $from, the System area and these rules.")
        } else {
            val categories = scheme.areas.sumOf { it.categories.size }
            echo(
                "Would create a vault in $vault for ${StarterAnswers.describe(scheme)}: " +
                    "${plural(scheme.areas.size, "area")}, ${plural(categories, "category", "categories")}.",
            )
            for (area in scheme.areas) {
                echo(area.folder.dir + tier(area.folder.tier))
                for (category in area.categories) {
                    // chiro's own folder is Sealed in every new vault.
                    val sealed = area.folder.number == "00-09" && category.number == "01"
                    echo("  ${category.dir}${tier(if (sealed) "sealed" else category.tier)}")
                }
            }
        }
        if (scheme.rules.isNotEmpty()) echo("Rules in policies.yaml:")
        for (rule in scheme.rules) {
            val kept = rule.holdYears?.let { ", kept for ${plural(it, "year")}" } ?: ""
            echo("  ${rule.name}${tier(rule.tier)}$kept")
        }
    }

    private fun tier(tier: String?) = tier?.let { " (${it.replaceFirstChar(Char::uppercase)})" } ?: ""
}

class DoctorCommand : CliktCommand(name = "doctor") {
    override fun help(context: Context) =
        "Check a vault against the vault format. Reads only; exits with 1 on problems.\n\n" +
            "It checks folder names, file names, notes files, hashes, the schemas, tiers, the cache's " +
            "CACHEDIR.TAG, and gaps in the numbers. It also checks a folder that is no vault yet, such as one " +
            "to import, and writes nothing into it either."

    // Not vaultArgument(): the doctor only reads, so it checks a folder of someone's files too.
    private val vault by argument("VAULT", help = VAULT_HELP).path(mustExist = true, canBeFile = false)
    private val noHashes by option("--no-hashes", help = "Skip hashing (faster; misses edited files)").flag()
    private val noPdfs by option(
        "--no-pdfs",
        help = "Skip the check of every PDF for hidden text, JavaScript and hidden instructions (faster)",
    ).flag()

    override fun run() {
        // What the server's full scans found damaged, read from its cache; doctor itself writes nothing.
        val rot = FingerprintCache(vault.resolve(".chiro/fingerprints.json")).rot()
        val snapshot = VaultScanner(vault, verifyHashes = !noHashes).scan().let { it.copy(rot = rot) }
        val policies = loadPolicies(snapshot)
        val result = Doctor(vault, snapshot, policies, pdfs = !noPdfs).check()
        val problems = result.problems
        val notices = result.notices
        VaultFolder.refusal(vault)?.let {
            echo(
                "$it: checked as if it were one; chiro writes nothing into it. chiro import brings its files into a vault.",
            )
        }
        echo("${snapshot.documents.size} documents, ${snapshot.folderNotes.size} folder notes in $vault")
        if (policies == null) echo("No policies.yaml in 00-09 System/01: tiers not checked.")
        if (problems.isEmpty()) {
            echo("No problems.")
        } else {
            echo("${plural(problems.size, "problem")}:")
            list(problems)
        }
        if (notices.isNotEmpty()) {
            echo("")
            echo("${plural(notices.size, "notice")}, valid but worth a look:")
            list(notices)
        }
        if (result.repairs.isNotEmpty()) {
            echo("")
            echo("chiro repairs these itself at its next sync:")
            result.repairs.forEach { echo("  ${IdentityRepair.describe(it)}") }
        }
        if (problems.isNotEmpty()) throw ProgramResult(1)
    }

    private fun list(problems: List<Problem>) =
        problems.groupBy { it.code }.toSortedMap().forEach { (code, list) ->
            echo("")
            echo("${Doctor.label(code)} (${list.size})")
            list.sortedBy { it.path }.forEach {
                echo("  ${it.path}")
                echo("    ${it.message}")
            }
        }
}

class Tiers : CliktCommand(name = "tiers") {
    override fun help(context: Context) = "List every filed document with its effective tier."

    private val vault by vaultArgument()
    private val tier by option("--tier", help = "Only documents of this tier, e.g. ask")
    private val why by option("--why", help = "Show where each tier comes from").flag()

    override fun run() {
        val snapshot = VaultScanner(vault, verifyHashes = false).scan()
        val policies =
            loadPolicies(snapshot)
                ?: throw CliktError("The vault has no policies.yaml in 00-09 System/01.", statusCode = 2)
        tier?.let { t ->
            if (!policies.isKnown(t)) {
                throw CliktError(
                    "There is no tier \"$t\". The tiers are ${policies.tiers.joinToString { it.id }}.",
                    statusCode = 2,
                )
            }
        }
        val resolver = TierResolver(policies, snapshot.folderNotes)
        val rows =
            snapshot.documents
                .filter { it.location.zone == Location.Zone.VAULT }
                .map { it to resolver.resolve(it) }
                .filter { (_, r) -> tier == null || r.effective == tier }
                .sortedBy { (d, _) -> d.path }
        val width = policies.tiers.maxOf { it.id.length }
        for ((document, resolution) in rows) {
            val held = if (resolution.held) "held" else "    "
            echo("${resolution.effective.padEnd(width)}  $held  ${document.path}")
            if (why) {
                val parts =
                    listOfNotNull(
                        "folder ${resolution.folderTier}",
                        resolution.matchedRules
                            .takeIf {
                                it.isNotEmpty()
                            }?.let { "rules ${it.joinToString()} -> ${resolution.ruleTier ?: "-"}" },
                        resolution.ownTier?.let { "own $it" },
                    )
                echo("${" ".repeat(width + 8)}${parts.joinToString(" | ")}")
            }
        }
        echo("")
        echo(
            policies.tiers.joinToString("  ") { t -> "${t.id} ${rows.count { it.second.effective == t.id }}" } +
                "  | held ${rows.count { it.second.held }}",
        )
    }
}

/** policies.yaml from `00-09 System/01 …`, whatever the folders are called; null when there is none. */
internal fun loadPolicies(snapshot: VaultSnapshot): Policies? {
    val file = snapshot.systemFiles.firstOrNull { it.endsWith("/policies.yaml") } ?: return null
    return try {
        Policies.load(snapshot.root.resolve(file))
    } catch (e: IllegalArgumentException) {
        throw CliktError("$file: ${e.message}", statusCode = 2)
    }
}

class Reindex : CliktCommand(name = "reindex") {
    override fun help(context: Context) =
        "Rebuild the search index in .chiro/ from the vault.\n\n" +
            "Safe at any time. With CHIRO_OLLAMA_URL set, it also embeds the documents for semantic search " +
            "(CHIRO_EMBED_MODEL, default ${Embedder.DEFAULT_MODEL})."

    private val vault by vaultArgument()

    override fun run() {
        val embedder = Embedder.fromEnvironment()
        val index = SearchIndex(vault, embedder)
        echo(rebuild(index, embedder, vault) { echo(it) })
        if (index.metadataOnly > 0) {
            echo("  ${index.metadataOnly} of them by their metadata only, below folder notes with search: metadata.")
        }
    }
}

/** Rebuilds [index] from [vault], telling [progress] how far embedding is, in tenths; what it did, as a line. */
private fun rebuild(
    index: SearchIndex,
    embedder: Embedder?,
    vault: java.nio.file.Path,
    progress: (String) -> Unit,
): String {
    val started = System.nanoTime()
    var shown = -1
    val count =
        index.rebuild(VaultScanner(vault, verifyHashes = false).scan()) { done, total ->
            val tenth = done * 10 / total
            if (tenth != shown) {
                shown = tenth
                progress("  embedded $done of $total chunks")
            }
        }
    val how =
        when {
            index.hasVectors -> "full text and vectors from ${embedder!!.model}"
            else -> index.warning ?: "full text only"
        }
    return "Indexed $count filed documents in ${(System.nanoTime() - started) / 1_000_000} ms: $how."
}

class Search : CliktCommand(name = "search") {
    override fun help(context: Context) =
        "Search the filed documents, as the owner sees them.\n\n" +
            "Full text, plus vectors when the index has them. Without an index, it builds one first."

    private val vault by vaultArgument()
    private val query by argument("QUERY", help = "Words to search for").multiple(required = true)
    private val limit by option("-n", "--limit", help = "How many results (default 10)").int().default(10)

    override fun run() {
        val embedder = Embedder.fromEnvironment()
        val index = SearchIndex(vault, embedder)
        if (!index.exists) {
            echo("No search index yet; building it …", err = true)
            echo(rebuild(index, embedder, vault) { echo(it, err = true) }, err = true)
        }
        val hits = index.search(query.joinToString(" "), limit)
        index.warning?.let { echo(it, err = true) }
        if (hits.isEmpty()) echo("Nothing found.")
        hits.forEachIndexed { i, hit ->
            echo("%2d. %-50s %6.3f".format(Locale.ROOT, i + 1, hit.title.take(50), hit.score))
            echo("    ${hit.path}")
        }
    }
}

fun chiro() =
    Chiro().subcommands(
        Init(),
        DoctorCommand(),
        Tiers(),
        Reindex(),
        Search(),
        InboxCommand(),
        FileCommand(),
        PlansCommand(),
        ApplyCommand(),
        RejectCommand(),
        UndoCommand(),
        ImportCommand(),
        OcrCommand(),
        FlagsCommand(),
        NotAnAttackCommand(),
        TrashCommand(),
        clientsCommand(),
        knownSecretsCommand(),
        Keygen(),
        approvalsCommand(),
        passkeysCommand(),
        EvalRedactionCommand(),
    )

fun main(args: Array<String>) {
    // Text for machines and logs reads the same on every host; the system's language only picks
    // the default for new vaults' folder names.
    Cli.systemLanguage = Locale.getDefault().language
    Locale.setDefault(Locale.ROOT)
    quietLogging(debug = false)
    exitProcess(run(chiro(), args.toList()))
}

/**
 * Runs [command] as [main] does, and returns the exit code: 2 for wrong usage (Clikt says 1), and
 * one line instead of a stack trace for what nobody expected, the trace only with --debug.
 */
internal fun run(
    command: Chiro,
    args: List<String>,
): Int =
    try {
        command.parse(args)
        0
    } catch (e: CliktError) {
        // chiro's own refusals read like Clikt's usage errors: "Error: " and a sentence.
        if (e.javaClass == CliktError::class.java && e.printError) {
            System.err.println("Error: ${e.message}")
        } else {
            command.echoFormattedHelp(e)
        }
        if (e is UsageError) 2 else e.statusCode
    } catch (e: Exception) {
        if (Cli.debug) e.printStackTrace()
        System.err.println(
            "Error: ${e.message ?: e.javaClass.simpleName}. This was not expected: run the command again " +
                "with chiro --debug for the details, and please report it.",
        )
        70
    }
