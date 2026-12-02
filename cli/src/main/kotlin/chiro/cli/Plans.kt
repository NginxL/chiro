package chiro.cli

import chiro.core.init.StarterScheme
import chiro.core.init.VaultFolder
import chiro.core.init.VaultInitializer
import chiro.core.intake.ImportItem
import chiro.core.intake.ImportMapping
import chiro.core.intake.ImportPreview
import chiro.core.intake.Importer
import chiro.core.intake.Inbox
import chiro.core.intake.SuggestionEval
import chiro.core.ocr.OcrCheck
import chiro.core.ocr.OcrException
import chiro.core.ocr.OcrResult
import chiro.core.ocr.OcrTools
import chiro.core.ocr.VaultOcr
import chiro.core.pii.InjectionWorker
import chiro.core.plan.Plan
import chiro.core.plan.PlanRejected
import chiro.core.plan.SetMetadata
import chiro.core.policy.Policies
import chiro.core.service.NotAnAttack
import chiro.core.service.VaultService
import chiro.core.vault.Document
import chiro.core.vault.Location
import chiro.core.vault.VaultScanner
import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.CliktError
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.ProgramResult
import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.arguments.multiple
import com.github.ajalt.clikt.parameters.arguments.optional
import com.github.ajalt.clikt.parameters.options.convert
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.types.choice
import com.github.ajalt.clikt.parameters.types.path
import java.nio.file.Files
import java.nio.file.Path
import java.time.LocalDate
import java.time.format.DateTimeParseException
import kotlin.io.path.isDirectory
import kotlin.io.path.readText

/** Commands that change the vault go through plans; the CLI acts as `user`, the vault's owner. */
internal fun service(vault: Path) = VaultService(vault).also { it.sync() }

/**
 * Why the engine refused a plan, without its "op 3: " prefixes: the CLI wrote the operations, not
 * the owner, so their numbers mean nothing to them. Each reason once.
 */
internal fun PlanRejected.why(separator: String): String =
    reasons
        .map { it.replace(OPERATION_PREFIX, "") }
        .distinct()
        .joinToString(separator)

private val OPERATION_PREFIX = Regex("""^(op|operation) \d+: """)

private fun Document.shortId() = meta.id?.takeLast(6) ?: "------"

/** A document by its id or a unique end of it (the last six characters are shown in listings). */
private fun find(
    service: VaultService,
    id: String,
): Document {
    val matches =
        service.snapshot!!.documents.filter { d ->
            d.meta.id?.let { it == id || it.endsWith(id.uppercase()) } ==
                true
        }
    return matches.singleOrNull()
        ?: throw CliktError(
            if (matches.isEmpty()) {
                "No document ends with $id. chiro inbox lists the inbox's documents."
            } else {
                "More than one document ends with $id; give more characters."
            },
            statusCode = 2,
        )
}

private fun planId(
    service: VaultService,
    id: String,
): String {
    val matches = service.pendingPlans().filter { it.id == id || it.id.endsWith(id.uppercase()) }
    return matches.singleOrNull()?.id
        ?: throw CliktError(
            if (matches.isEmpty()) {
                "No pending plan ends with $id. chiro plans lists them."
            } else {
                "More than one pending plan ends with $id; give more characters."
            },
            statusCode = 2,
        )
}

internal fun CliktCommand.show(
    plan: Plan,
    vault: Path? = null,
) {
    echo("Plan ${plan.id} by ${if (plan.by == "user") "you" else plan.by}, ${plural(plan.ops.size, "operation")}")
    plan.risks.forEach { echo("  ! $it") }
    // Why the injection classifier flags them, where chiro kept it.
    if (vault != null && plan.by == "chiro") {
        plan.ops.mapNotNull { (it as? SetMetadata)?.doc }.forEach { id ->
            InjectionWorker.evidence(vault, id)?.let { w ->
                val where = w.page?.let { "page $it" } ?: if (w.notes) "notes" else "text"
                val hint = if (w.garbled) " (reads like OCR noise: likely a false alarm)" else ""
                val score = "%.2f".format(java.util.Locale.ROOT, w.passageScore)
                echo("    why, $where, $score: «${w.passage}»$hint")
            }
        }
    }
    plan.effects.forEach { e ->
        val move =
            when {
                e.from != null -> "  ${e.from} -> ${e.to ?: ""}"
                e.to != null -> "  -> ${e.to}"
                else -> ""
            }
        val tier =
            if (e.tierBefore != null ||
                e.tierAfter != null
            ) {
                "  [tier ${e.tierBefore ?: "-"} -> ${e.tierAfter ?: "-"}]"
            } else {
                ""
            }
        echo("  ${e.op + 1}. ${e.summary}$move$tier")
    }
}

class InboxCommand : CliktCommand(name = "inbox") {
    override fun help(context: Context) =
        "List the inbox with chiro's suggestions.\n\n" +
            "--intake takes in new files first. --accept proposes one plan that files every document with a " +
            "suggested folder as suggested; --apply applies it."

    private val vault by vaultArgument()
    private val intake by option(
        "--intake",
        help = "Take in new files first: give each its notes file and a suggestion",
    ).flag()
    private val noCloud by option(
        "--no-cloud",
        help = "Keep this intake's suggestions local, even with the cloud classifier on",
    ).flag()
    private val accept by option(
        "--accept",
        help = "One plan that files every document with a suggested folder as suggested; the rest stay",
    ).flag()
    private val apply by option("--apply", help = "With --accept: apply the plan right away").flag()

    override fun run() {
        if (apply && !accept) throw CliktError("--apply goes with --accept.", statusCode = 2)
        val service = service(vault)
        if (intake) {
            val classifier = classifier(service, noCloud) { echo(it) }
            echo("Took in ${plural(Inbox(service, classifier).intake().size, "new file")}.")
        }
        if (accept) {
            acceptAll(service, vault, apply)
            return
        }
        val waiting =
            service.snapshot!!
                .documents
                .filter { it.location.zone == Location.Zone.INBOX }
                .sortedBy { it.path }
        if (waiting.isEmpty()) {
            echo("The inbox is empty.")
            return
        }
        echo("${plural(waiting.size, "document")} in the inbox:")
        for (d in waiting) {
            echo("  ${d.shortId()}  ${d.fileName}${if (d.notesPath == null) "  (new: run with --intake)" else ""}")
            val s = d.meta.suggestion.ifEmpty { null } ?: continue
            echo("          -> ${s["path"] ?: "?"}${if (s["new_folder"] == true) "  (new ID folder)" else ""}")
            echo(
                "             ${listOfNotNull(
                    s["date"],
                    s["correspondent"],
                    s["type"],
                    s["title"]?.let { "\"$it\"" },
                ).joinToString(" | ")}",
            )
        }
    }
}

/** `chiro inbox --accept`: one plan for every suggestion with a folder, summarised by target. */
private fun CliktCommand.acceptAll(
    service: VaultService,
    vault: Path,
    apply: Boolean,
) {
    val inbox = Inbox(service)
    val waiting = service.snapshot!!.documents.filter { it.location.zone == Location.Zone.INBOX }
    val plan =
        try {
            inbox.acceptAll()
        } catch (e: PlanRejected) {
            throw CliktError(e.why("\n"), statusCode = 2)
        }
    if (plan == null) {
        echo("No document in the inbox has a suggested folder; file them with chiro file.")
        return
    }
    val accepted = waiting.filter { it.meta.suggestion["path"] != null && it.notesPath != null }
    echo("One plan files ${accepted.size} of ${plural(waiting.size, "document")} as suggested:")
    accepted
        .groupBy { it.meta.suggestion["path"].toString() }
        .toSortedMap()
        .forEach { (folder, documents) ->
            val new = if (!vault.resolve(folder).isDirectory()) "  (new ID folder)" else ""
            echo("  ${documents.size.toString().padStart(4)}  $folder$new")
        }
    val left = waiting.size - accepted.size
    if (left > 0) echo("$left without a suggested folder stay in the inbox; file them with chiro file.")
    if (apply) {
        service.apply(plan.id)
        echo("Applied: ${plural(accepted.size, "document")} filed. Undo with: chiro undo $vault ${plan.id.takeLast(6)}")
    } else {
        echo("Review it with chiro plans $vault; apply it with: chiro apply $vault ${plan.id.takeLast(6)}")
    }
}

class FileCommand : CliktCommand(name = "file") {
    override fun help(context: Context) =
        "Propose a plan that files one inbox document.\n\n" +
            "It takes chiro's suggestion, with any field you give instead. It shows the plan; --apply applies it."

    private val vault by vaultArgument()
    private val id by argument("ID", help = "The document's id, or its last characters as chiro inbox shows them")
    private val folder by option(
        "--folder",
        help = "The ID folder, from the vault's root, instead of the suggested one",
    )
    private val title by option("--title", help = "The title, instead of the suggested one")
    private val date by option("--date", help = "The document's date, like 2026-11-27").convert("DATE") {
        try {
            LocalDate.parse(it)
        } catch (_: DateTimeParseException) {
            fail("give a date like 2026-11-27, not \"$it\"")
        }
    }
    private val correspondent by option("--correspondent", help = "Who sent it, instead of the suggested one")
    private val type by option("--type", help = "The document type, e.g. invoice, instead of the suggested one")
    private val tags by option("--tags", help = "Tags, comma-separated, instead of the suggested ones")
    private val apply by option("--apply", help = "Apply the plan right away").flag()

    override fun run() {
        val service = service(vault)
        val document = find(service, id)
        val suggested =
            Inbox(service).suggestedFiling(document, folder)
                ?: throw CliktError("chiro has no folder to suggest for it: give one with --folder.", statusCode = 2)
        val filing =
            suggested.copy(
                title = title ?: suggested.title,
                date = date ?: suggested.date,
                // A date you give is the document's own.
                dateSource = if (date != null) "document" else suggested.dateSource,
                correspondent = correspondent ?: suggested.correspondent,
                type = type ?: suggested.type,
                tags = tags?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() } ?: suggested.tags,
            )
        val plan =
            try {
                Inbox(service).file(document.meta.id!!, filing)
            } catch (e: PlanRejected) {
                throw CliktError(e.why("\n"), statusCode = 2)
            } catch (e: IllegalArgumentException) {
                throw CliktError(e.message, statusCode = 2)
            }
        show(plan)
        if (apply) {
            service.apply(plan.id)
            echo("Applied. Undo with: chiro undo $vault ${plan.id.takeLast(6)}")
        } else {
            echo("Apply it with: chiro apply $vault ${plan.id.takeLast(6)}")
        }
    }
}

class PlansCommand : CliktCommand(name = "plans") {
    override fun help(context: Context) = "List the plans that wait for review."

    private val vault by vaultArgument()

    override fun run() {
        val plans = VaultService(vault).pendingPlans().sortedBy { it.created }
        if (plans.isEmpty()) echo("No plans wait for review.")
        plans.forEach {
            show(it, vault)
            echo("")
        }
    }
}

/** Exactly one of a plan id and `--all`. */
private fun CliktCommand.oneOf(
    id: String?,
    all: Boolean,
) {
    if (all && id != null) throw CliktError("Give a <plan> or --all, not both.", statusCode = 2)
    if (!all && id == null) throw CliktError("Give a <plan>, or --all.", statusCode = 2)
}

class ApplyCommand : CliktCommand(name = "apply") {
    override fun help(context: Context) =
        "Apply a plan, or with --all every pending plan of yours.\n\n" +
            "--all applies your pending plans oldest first; each is all or nothing, a failed one stays pending and " +
            "the others still go ahead. Plans from AI clients and mirrors wait for you to review them one by one."

    private val vault by vaultArgument()
    private val id by argument("PLAN", help = "The plan's id, or its last characters as chiro plans shows them")
        .optional()
    private val all by option("--all", help = "Every pending plan you proposed; client plans stay for review").flag()

    override fun run() {
        oneOf(id, all)
        val service = service(vault)
        if (!all) {
            val plan = planId(service, id!!)
            val applied =
                try {
                    service.applyPlan(plan)
                } catch (e: Exception) {
                    throw CliktError("Not applied: ${e.message}", statusCode = 1)
                }
            echo("Applied ${plural(applied.events.size, "change")}. Undo with: chiro undo $vault ${plan.takeLast(6)}")
            applied.dropped.forEach { echo("  ${it.id.takeLast(6)}  dropped: it had nothing left to do") }
            return
        }
        // A client's plan is applied only after you have looked at it on its own: review, then apply.
        val (mine, clients) =
            service
                .pendingPlans()
                .sortedWith(compareBy({ it.created }, { it.id }))
                .partition { !it.byClient }
        if (mine.isEmpty()) echo("No plans of yours wait.")
        var failed = 0
        val dropped = mutableSetOf<String>()
        mine.forEach { plan ->
            val short = plan.id.takeLast(6)
            // An earlier plan did all this one would do, and dropped it.
            if (plan.id in dropped) return@forEach
            try {
                val applied = service.applyPlan(plan.id)
                dropped += applied.dropped.map { it.id }
                echo("  $short  applied ${plural(applied.events.size, "change")}; undo with: chiro undo $vault $short")
                applied.dropped.forEach { echo("  ${it.id.takeLast(6)}  dropped: it had nothing left to do") }
            } catch (e: Exception) {
                failed++
                echo("  $short  not applied: ${e.message}")
            }
        }
        val done = mine.size - failed - mine.count { it.id in dropped }
        if (mine.isNotEmpty()) {
            echo(
                if (failed == 0) {
                    "Applied ${plural(done, "plan")}."
                } else {
                    "Applied $done of ${plural(mine.size, "plan")}. Not applied, still pending: $failed."
                },
            )
        }
        val waiting = clients.filter { it.id !in dropped }
        if (waiting.isNotEmpty()) {
            echo("${plural(waiting.size, "plan")} from AI clients or mirrors wait for review: chiro plans $vault")
        }
        if (failed > 0) throw ProgramResult(1)
    }
}

class RejectCommand : CliktCommand(name = "reject") {
    override fun help(context: Context) =
        "Drop a pending plan without applying it.\n\n" +
            "--all rejects every pending plan, also those of AI clients, mirrors and chiro, and wants --yes."

    private val vault by vaultArgument()
    private val id by argument("PLAN", help = "The plan's id, or its last characters as chiro plans shows them")
        .optional()
    private val all by option("--all", help = "Every pending plan, also AI clients', mirrors' and chiro's; wants --yes")
        .flag()
    private val yes by option("--yes", help = "With --all: really reject them; without it, --all only lists").flag()

    override fun run() {
        oneOf(id, all)
        if (yes && !all) throw CliktError("--yes goes with --all.", statusCode = 2)
        val service = VaultService(vault)
        if (!all) {
            service.reject(planId(service, id!!))
            echo("Rejected; nothing changed.")
            return
        }
        val plans = service.pendingPlans()
        if (plans.isEmpty()) {
            echo("No plans wait for review.")
            return
        }
        if (!yes) {
            val by =
                plans
                    .groupBy {
                        when {
                            it.by == "user" -> "of yours"
                            it.by.startsWith("client:") -> "from AI clients"
                            it.by.startsWith("mirror:") -> "from mirrors"
                            else -> "from ${it.by}"
                        }
                    }.entries
                    .sortedByDescending { it.key == "of yours" }
                    .joinToString { (who, list) -> "${list.size} $who" }
            echo("${plural(plans.size, "pending plan")}: $by. Nothing rejected.")
            echo("Run again with --yes to reject them all.")
            throw ProgramResult(1)
        }
        plans.forEach { service.reject(it.id) }
        echo("Rejected ${plural(plans.size, "plan")}; nothing changed.")
    }
}

class NotAnAttackCommand : CliktCommand(name = "not-an-attack") {
    override fun help(context: Context) =
        "Take documents out of quarantine: they are no attack on an AI model.\n\n" +
            "The flags injection_suspect and hidden_text come off, and no check flags them so again while their " +
            "bytes stay the same; javascript stays. chiro's pending plans that would flag them are dropped. Name " +
            "the documents by id (or its last characters), or give --plan for every document of chiro's flag " +
            "plan, which takes off injection_suspect alone. It applies at once; chiro undo takes it back."

    private val vault by vaultArgument()
    private val docs by argument("DOCUMENT", help = "A document's id, or its last characters").multiple()
    private val plan by option("--plan", help = "chiro's pending plan that would flag documents injection_suspect")

    override fun run() {
        val service = service(vault)
        val ids = docs.map { find(service, it).meta.id!! }
        val planned =
            buildList {
                plan?.let { p ->
                    val id = planId(service, p)
                    val pending = service.pendingPlans().first { it.id == id }
                    val named = pending.ops.mapNotNull { (it as? SetMetadata)?.doc }.toSet()
                    if (pending.by != "chiro" || !pending.ops.all { NotAnAttack.flagsOnly(it, named) }) {
                        throw CliktError(
                            "Plan $p is not chiro's plan to flag documents injection_suspect.",
                            statusCode = 2,
                        )
                    }
                    addAll(named)
                }
            }
        if (ids.isEmpty() &&
            planned.isEmpty()
        ) {
            throw CliktError("Name a document, or a plan with --plan.", statusCode = 2)
        }
        val decided =
            try {
                NotAnAttack.decide(service, ids, planned)
            } catch (e: IllegalArgumentException) {
                throw CliktError(e.message, statusCode = 2)
            } catch (e: PlanRejected) {
                throw CliktError("Not applied: ${e.why("; ")}", statusCode = 1)
            }
        echo(
            "Not an attack: ${plural((ids + planned).distinct().size, "document")} out of quarantine; no check " +
                "flags them so again while their bytes stay the same.",
        )
        if (decided.dropped.isNotEmpty()) {
            echo("Dropped chiro's plan(s) to flag them: ${decided.dropped.joinToString { it.takeLast(6) }}.")
        }
        echo("Undo with: chiro undo $vault ${decided.plan.id.takeLast(6)}")
    }
}

class UndoCommand : CliktCommand(name = "undo") {
    override fun help(context: Context) =
        "Propose the plan that reverses an applied one.\n\nIt shows the plan; --apply applies it."

    private val vault by vaultArgument()
    private val id by argument("PLAN", help = "The applied plan's id, or its last characters")
    private val apply by option("--apply", help = "Apply the reversing plan right away").flag()

    override fun run() {
        val service = service(vault)
        val applied =
            service
                .journal()
                ?.read()
                ?.mapNotNull { it.plan }
                ?.distinct()
                ?.filter {
                    it == id ||
                        it.endsWith(id.uppercase())
                }.orEmpty()
        val target =
            applied.singleOrNull()
                ?: throw CliktError(
                    if (applied.isEmpty()) {
                        "No applied plan ends with $id."
                    } else {
                        "More than one applied plan ends with $id; give more characters."
                    },
                    statusCode = 2,
                )
        val plan =
            try {
                service.undo(target)
            } catch (e: IllegalArgumentException) {
                throw CliktError(e.message, statusCode = 2)
            } catch (e: PlanRejected) {
                throw CliktError(
                    "Plan ${target.takeLast(6)} cannot be undone any more: ${e.why("; ")}",
                    statusCode = 1,
                )
            }
        show(plan)
        if (apply) {
            service.apply(plan.id)
            echo("Applied. Undo that with: chiro undo $vault ${plan.id.takeLast(6)}")
        } else {
            echo("Apply it with: chiro apply $vault ${plan.id.takeLast(6)}")
        }
    }
}

class ImportCommand : CliktCommand(name = "import") {
    override fun help(context: Context) =
        "Bring a folder's files into a vault as plans. The folder is only read.\n\n" +
            "<vault> is a vault, or an empty or missing folder: then import creates the vault first, from the " +
            "source's Johnny.Decimal folders or, if it has none, from the starter structure (--structure " +
            "decides). It proposes one plan per category for review (chiro plans, chiro apply); --dry-run only " +
            "shows what would happen and creates nothing.\n\n" +
            "Scans without a text layer and images get OCR while the plans are made, when OCRmyPDF and " +
            "Tesseract are installed (slow: seconds per page; --dry-run lists the longest), except below a " +
            "folder note with ocr: off; --no-ocr leaves that to chiro ocr."

    private val source by argument(
        "SOURCE",
        help = "The folder to import from",
    ).path(mustExist = true, canBeFile = false)
    private val vaultArgument by argument("VAULT", help = "A vault, or an empty or missing folder for a new one")
        .path(canBeFile = false)
        .optional()
    private val vault: Path get() = vaultArgument!!
    private val server by option(
        "--server",
        metavar = "URL",
        help =
            "Import into the vault of a chiro server, e.g. https://chiro.example.net: the folder is uploaded from " +
                "here, and the web app asks you for the code this command prints",
    )
    private val map by option(
        "--map",
        help =
            "YAML mapping of source folders to the vault's ID folders, folders to skip, and settings for a new " +
                "vault's folders",
    ).path(mustExist = true, canBeDir = false)
    private val dryRun by option("--dry-run", help = "Show the outcome; create and propose nothing").flag()
    private val noOcr by option("--no-ocr", help = "Import scans and images without OCR; chiro ocr adds it later")
        .flag()
    private val structureOption by option(
        "--structure",
        help =
            "For a new vault: the source's Johnny.Decimal folders, or the starter structure " +
                "(default: source if it has any)",
    ).choice("source", "starter")

    /** The option's old name, still accepted. */
    private val schemeOption by option("--scheme", hidden = true).choice("source", "starter")
    private val scheme: String? get() = structureOption ?: schemeOption
    private val lang by option(
        "--lang",
        help = "For a new vault: language of its folder names (default: de on a German system, else en)",
    ).choice("de", "en")
    private val suggestions by option(
        "--suggestions",
        help = "List chiro's suggestion for every file going to the inbox",
    ).flag()
    private val eval by option(
        "--eval",
        help =
            "For development: measure the inbox suggestions on the files whose folder is known (each held out " +
                "in turn); imports nothing",
    ).flag()
    private val noCloud by option(
        "--no-cloud",
        help = "Keep this import's suggestions local, even with the cloud classifier on",
    ).flag()
    private val export by option(
        "--export",
        help =
            "For development, with --eval: write the held-out files' text and suggestions to this folder, to " +
                "measure another classifier on them (holds document text; keep it out of git)",
    ).path(canBeFile = false)

    override fun run() {
        server?.let { url ->
            if (vaultArgument != null) throw CliktError("Give a <vault> or --server, not both.", statusCode = 2)
            if (eval || export != null || suggestions) {
                throw CliktError("--eval, --export and --suggestions work on the server only.", statusCode = 2)
            }
            // --structure and --lang go along: the server uses them when the import makes its vault.
            RemoteImport(url, { echo(it) }).run(
                source,
                map?.readText(),
                dryRun,
                ocr = !noOcr,
                cloud = !noCloud,
                structure = scheme,
                language = lang,
            )
            return
        }
        if (vaultArgument == null) throw CliktError("Give a <vault>, or --server and its address.", statusCode = 2)
        val from = source.toAbsolutePath().normalize()
        val target = vault.toAbsolutePath().normalize()
        if (target.startsWith(from) || from.startsWith(target)) {
            throw CliktError("The vault and the source may not lie inside each other.", statusCode = 2)
        }
        val isNew = VaultInitializer.isBlank(target)
        val mapping =
            try {
                map?.let { ImportMapping.load(it) } ?: ImportMapping()
            } catch (e: IllegalArgumentException) {
                throw CliktError(e.message, statusCode = 2)
            }
        if (!isNew) {
            if (!VaultInitializer.isVault(target)) {
                throw CliktError(
                    "${VaultFolder.refusal(vault) ?: "$vault is no chiro vault"}, so import writes nothing into it. " +
                        "Import adds to a vault, or creates one in an empty or missing folder.",
                    statusCode = 2,
                )
            }
            if (scheme != null || lang != null) {
                throw CliktError("--structure and --lang only apply when import creates the vault.", statusCode = 2)
            }
            importInto(vault, vault, mapping, isNew = false)
            return
        }

        // A new vault: the structure comes from the source's Johnny.Decimal folders, else from the starter structure.
        val categories = VaultInitializer.categoriesIn(from)
        if (scheme == "source" && categories == 0) {
            throw CliktError("$source has no Johnny.Decimal folders to take the structure from.", statusCode = 2)
        }
        val fromSource = scheme == "source" || (scheme == null && categories > 0)
        val origin =
            when {
                fromSource ->
                    "from the Johnny.Decimal folders of $source " +
                        "($categories ${if (categories == 1) "category" else "categories"})"
                scheme == "starter" -> "from the starter structure"
                else -> "from the starter structure, since $source has no Johnny.Decimal folders"
            }
        // --eval reads only, like a dry run.
        if (!dryRun && !eval) {
            // `folders` is checked on a scratch copy first, so a mistake in it leaves no vault behind.
            if (mapping.folders.isNotEmpty()) {
                scratch {
                    create(it, fromSource)
                    settle(it, mapping)
                }
            }
            create(target, fromSource)
            echo("Created a new vault in $vault $origin.")
            settle(target, mapping)?.let { echo("Set in folder notes, from folders in the mapping:\n$it") }
            importInto(vault, vault, mapping, isNew = true)
            return
        }
        scratch {
            create(it, fromSource)
            echo("Would create a new vault in $vault $origin.")
            settle(it, mapping)?.let { set -> echo("Would set in folder notes, from folders in the mapping:\n$set") }
            importInto(it, vault, mapping, isNew = true)
        }
    }

    /** Runs [block] on a vault folder in a temporary directory that is deleted afterwards. */
    private fun scratch(block: (Path) -> Unit) {
        val scratch = Files.createTempDirectory("chiro-import")
        try {
            block(scratch.resolve("vault"))
        } finally {
            scratch.toFile().deleteRecursively()
        }
    }

    /**
     * Writes `folders` from the [mapping] into the folder notes of the vault just created in
     * [root], before anything is planned or OCR'd; what it set, one folder a line, or null when
     * the mapping has none.
     */
    private fun settle(
        root: Path,
        mapping: ImportMapping,
    ): String? {
        if (mapping.folders.isEmpty()) return null
        val snapshot = VaultScanner(root, verifyHashes = false).scan()
        val settings =
            try {
                mapping.folderSettings(source, snapshot.folderNotes.keys, Policies.of(snapshot))
            } catch (e: IllegalArgumentException) {
                throw CliktError(e.message, statusCode = 2)
            }
        settings.forEach { (folder, set) -> set.writeTo(root, folder) }
        return settings.entries.joinToString("\n") { (folder, set) -> "  $folder: ${set.describe()}" }
    }

    /**
     * An existing vault: import plans no change to a folder note, so `folders` in the [mapping]
     * must be in the vault's folder notes already. Refuses with what to set where, rather than
     * leave it out without a word.
     */
    private fun checkSettled(
        service: VaultService,
        mapping: ImportMapping,
    ) {
        if (mapping.folders.isEmpty()) return
        val snapshot = service.snapshot ?: run { service.sync() }.let { service.snapshot!! }
        val policies = Policies.of(snapshot)
        val missing =
            try {
                mapping
                    .folderSettings(source, snapshot.folderNotes.keys, policies)
                    .mapNotNull { (folder, set) ->
                        set.missing(folder, snapshot.folderNotes, policies)?.let {
                            folder to
                                it
                        }
                    }
            } catch (e: IllegalArgumentException) {
                throw CliktError(e.message, statusCode = 2)
            }
        if (missing.isEmpty()) return
        throw CliktError(
            "folders in the mapping: import writes folder notes only when it creates the vault. Set these in " +
                "the folder notes yourself, then run the import again:\n" +
                missing.joinToString("\n") { (folder, set) -> "  $folder: ${set.describe()}" },
            statusCode = 2,
        )
    }

    private fun create(
        root: Path,
        fromSource: Boolean,
    ) {
        val initializer = VaultInitializer(StarterScheme.bundled(lang ?: Cli.defaultLang()))
        try {
            if (fromSource) initializer.initFrom(root, source) else initializer.init(root)
        } catch (e: IllegalArgumentException) {
            throw CliktError(e.message, statusCode = 2)
        }
    }

    /**
     * Previews the import into [vault] and, unless it is a dry run, proposes its plans; messages
     * name [shown]. [isNew]: import has just created the vault.
     */
    private fun importInto(
        vault: Path,
        shown: Path,
        mapping: ImportMapping,
        isNew: Boolean,
    ) {
        val service = service(vault)
        if (!isNew && !eval) checkSettled(service, mapping)
        val ocr = if (dryRun || eval || noOcr) null else ocrFor(service)

        fun ocrOf(
            file: Path,
            need: OcrCheck.Need,
        ): OcrResult? {
            val relative = source.relativize(file)
            return try {
                ocr?.run(file, need)?.also {
                    echo("  OCR $relative: ${it.summary}${if (it.millis > 0) " in ${it.millis / 1000} s" else ""}")
                }
            } catch (e: OcrException) {
                echo("  ! OCR $relative failed: ${e.message}; it comes in without text")
                null
            }
        }
        val classifier = classifier(service, noCloud) { echo(it) }
        val importer =
            Importer(service, source, mapping, classifier = classifier, ocr = if (ocr != null) ::ocrOf else null)
        if (eval) {
            val result = importer.evaluate()
            showEval(result)
            export?.let {
                result.export(it)
                echo("Wrote ${result.cases.size} held-out file(s) to $it.")
            }
            return
        }
        val preview = importer.preview()
        val byFolder = preview.items.groupBy { it.folder }.toSortedMap()
        echo("${plural(preview.items.size, "file")} to import, ${preview.skipped.size} skipped.")
        for ((folder, items) in byFolder) {
            echo(
                "  ${items.size.toString().padStart(
                    4,
                )}  $folder${if (items.any { it.newFolder }) "  (new ID folder)" else ""}",
            )
        }
        if (preview.skipped.isNotEmpty()) {
            echo("Skipped:")
            preview.skipped.entries.groupBy({ it.value }, { it.key }).forEach { (reason, files) ->
                echo("  ${files.size.toString().padStart(4)}  $reason")
                files.take(3).forEach { echo("          $it") }
                if (files.size > 3) echo("          …")
            }
        }
        val warnings = preview.items.flatMap { it.warnings }
        if (warnings.isNotEmpty()) {
            echo("Check before applying:")
            warnings.forEach { echo("  ! $it") }
        }
        showInbox(preview)
        showOcr(preview, shown, mapping, isNew, service.snapshot!!.folderNotes.keys)
        if (dryRun) return
        val plans =
            try {
                importer.propose(preview)
            } catch (e: PlanRejected) {
                throw CliktError(e.why("\n"), statusCode = 2)
            }
        echo(
            "Proposed ${plural(plans.size, "plan")}; review them with chiro plans $shown, apply each with " +
                "chiro apply $shown <plan>:",
        )
        plans.forEach {
            echo(
                "  ${it.id.takeLast(6)}  ${plural(it.ops.size, "operation")}  ${it.effects.firstOrNull()?.to ?: ""}",
            )
        }
    }

    /**
     * What OCR reads in the import: totals and, for a dry run, the longest files, so a book shows
     * before the run; and what a folder note's `ocr: off` leaves out.
     */
    private fun showOcr(
        preview: ImportPreview,
        shown: Path,
        mapping: ImportMapping,
        isNew: Boolean,
        vaultFolders: Collection<String>,
    ) {
        fun entry(item: ImportItem) = OcrEntry(item.relative, item.ocrNeed!!, item.ocrPages, item.ocrOff)
        val needOcr = preview.items.filter { it.ocrNeed != null && it.ocrOff == null }
        val off = preview.items.filter { it.ocrNeed != null && it.ocrOff != null }.map(::entry)
        if (needOcr.isNotEmpty()) {
            val done = needOcr.count { it.ocr != null }
            val what = ocrTotals(needOcr.map(::entry))
            echo(
                when {
                    dryRun || eval ->
                        "OCR: $what; the import OCRs them while it plans (--no-ocr: later, with chiro ocr)."
                    done == needOcr.size -> "OCR: $what, all OCR'd; the plans put the text in place."
                    else -> "OCR: $what, $done OCR'd; add the others' text later with chiro ocr $shown."
                },
            )
            if (dryRun) {
                echo("  Longest first:")
                longest(needOcr.map(::entry), LONGEST).forEach { echo("  $it") }
                longPdfs(needOcr, mapping, isNew, vaultFolders).forEach { echo(it) }
            }
        }
        switchedOff(off).forEach { echo(it) }
    }

    /**
     * Source folders with PDFs of [LONG_PDF] pages or more to OCR, books perhaps, each with how to
     * leave them out: `ocr: off` under `folders` in the mapping when import creates the vault,
     * else in the folder note. The inbox is never off, so its files need `map` or `skip`.
     */
    private fun longPdfs(
        items: List<ImportItem>,
        mapping: ImportMapping,
        isNew: Boolean,
        vaultFolders: Collection<String>,
    ): List<String> {
        val long = items.filter { it.ocrNeed == OcrCheck.Need.PDF && it.ocrPages >= LONG_PDF }
        if (long.isEmpty()) return emptyList()

        /** The closest source folder at or above [folder] that becomes [target] or a folder above it. */
        fun key(
            folder: String,
            target: String,
        ): String? =
            generateSequence(folder) { it.substringBeforeLast('/', "").ifEmpty { null } }.firstOrNull { candidate ->
                mapping.vaultFolderOf(candidate, vaultFolders)?.let { target == it || target.startsWith("$it/") } ==
                    true
            }
        val lines =
            long.groupBy { it.relative.substringBeforeLast('/', "") }.toSortedMap().map { (folder, files) ->
                val pages = files.map { it.ocrPages }.sortedDescending().joinToString()
                val target = files.first().folder
                val advice =
                    when {
                        files.first().toInbox ->
                            "they go to the inbox, which OCR always reads; map: them to a folder with ocr: off, " +
                                "or skip: them"
                        isNew ->
                            key(folder, target)?.let { "ocr: off for \"$it\" under folders: in the mapping skips them" }
                                ?: "ocr: off in the folder note of $target skips them"
                        else -> "ocr: off in the folder note of $target skips them"
                    }
                "    ${files.size} PDF(s) of $pages pages in \"${folder.ifEmpty { "." }}\"; $advice."
            }
        return listOf("  PDFs of $LONG_PDF pages or more, books perhaps:") + lines
    }

    /** OCR for the import, or null with a word why not. */
    private fun ocrFor(service: VaultService): VaultOcr? {
        val tools =
            OcrTools.fromEnvironment() ?: run {
                echo("OCR: off (CHIRO_OCR=off); scans and images come in without text.")
                return null
            }
        if (!tools.available) {
            echo("OCR: unavailable (${tools.problem}); scans and images come in without text.")
            return null
        }
        echo("OCR: ${tools.version}. Scans and images are OCR'd while the plans are made.")
        return VaultOcr(service, tools)
    }

    private fun showInbox(preview: ImportPreview) {
        val inbox = preview.inbox
        if (inbox.files == 0) return
        echo(
            "Inbox: ${plural(inbox.files, "file")}, ${inbox.withFolder} with a suggested folder " +
                "(${inbox.newFolders} of them a new ID folder), ${inbox.files - inbox.withFolder} without.",
        )
        inbox.byCategory.entries
            .take(5)
            .forEach { (category, n) -> echo("  ${n.toString().padStart(4)}  $category") }
        if (inbox.byCategory.size > 5) echo("        … ${inbox.byCategory.size - 5} more categories")
        if (suggestions) {
            preview.items.filter { it.toInbox }.forEach { item ->
                val s = item.suggestion
                val folder = s?.folder?.let { if (s.newFolder) "$it (new)" else it } ?: "-"
                echo("  ${item.relative}\n      -> $folder")
            }
        }
    }

    private fun showEval(eval: SuggestionEval) {
        echo("${eval.known} file(s) with a known folder, ${eval.withoutText} of them without text to suggest from.")
        echo("Each of the others held out in turn, as if it came in without a place:")

        fun pct(
            a: Int,
            b: Int,
        ) = "%4d/%-4d %3.0f%%".format(a, b, if (b == 0) 0.0 else 100.0 * a / b)
        for ((label, score) in listOf("category known" to eval.hinted, "text only" to eval.blind)) {
            echo("  $label:")
            echo("    folder right             ${pct(score.folderRight, score.files)}")
            echo("    folder right, recurring  ${pct(score.recurringRight, score.recurring)}")
            echo("    category right           ${pct(score.categoryRight, score.files)}")
            echo("    new ID folder suggested  ${pct(score.newFolder, score.files)}")
            echo("    no folder                ${pct(score.noFolder, score.files)}")
        }
        if (eval.variants.isNotEmpty()) {
            echo("Every known file, scans without text included:")
            for (v in eval.variants) {
                val against = if (v.changed > 0) "   changed ${v.changed}, fixed ${v.fixed}, broke ${v.broke}" else ""
                echo(
                    "  %-42s %s   with text %s%s".format(
                        v.label,
                        pct(v.right, v.files),
                        pct(v.withTextRight, v.withText),
                        against,
                    ),
                )
            }
        }
        if (suggestions) {
            echo("Misses, text only:")
            eval.blind.misses.forEach { echo("  $it") }
        }
    }

    private companion object {
        /** How many of the longest files a dry run lists for OCR. */
        const val LONGEST = 10

        /** From this many pages, a dry run points at a PDF's folder and how to leave it out of OCR. */
        const val LONG_PDF = 100
    }
}
