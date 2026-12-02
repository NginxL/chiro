package chiro.cli

import chiro.core.ocr.OcrCheck
import chiro.core.ocr.OcrException
import chiro.core.ocr.OcrTools
import chiro.core.ocr.VaultOcr
import chiro.core.plan.PlanRejected
import chiro.core.vault.Location
import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.CliktError
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.ProgramResult
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.types.int
import com.github.ajalt.clikt.parameters.types.path

class OcrCommand : CliktCommand(name = "ocr") {
    override fun help(context: Context) =
        "OCR scans and images that have no text, one plan per document.\n\n" +
            "It reads scans without a text layer and images without OCR text, filed and in the inbox, and " +
            "proposes one plan per document for review (chiro plans, chiro apply): a scan's OCR'd PDF/A replaces " +
            "it and the scan goes to the trash; an image keeps its file and gets its text in the notes file. " +
            "Signed PDFs and PDFs with text are never touched, and nothing below a folder note with ocr: off. " +
            "Slow: seconds per page; --dry-run lists the documents longest first."

    private val vault by vaultArgument()
    private val dryRun by option("--dry-run", help = "List what needs OCR with its pages, longest first; run nothing")
        .flag()
    private val inbox by option("--inbox", help = "Only the inbox").flag()
    private val apply by option("--apply", help = "Apply each plan as soon as it is made").flag()
    private val limit by option("-n", "--limit", help = "At most this many documents").int()
    private val jobs by option("--jobs", help = "Pages at a time (default CHIRO_OCR_JOBS, else 1)").int()

    override fun run() {
        val configured =
            OcrTools.fromEnvironment()
                ?: throw CliktError(
                    "OCR is off for this chiro (CHIRO_OCR=off). For one run: CHIRO_OCR=on chiro ocr $vault",
                    statusCode = 2,
                )
        val tools = jobs?.let { OcrTools(configured.languages, it.coerceAtLeast(1)) } ?: configured
        val service = service(vault)
        val ocr = VaultOcr(service, tools)
        val zones = if (inbox) setOf(Location.Zone.INBOX) else setOf(Location.Zone.VAULT, Location.Zone.INBOX)
        val todo = ocr.candidates(zones).let { all -> limit?.let { all.take(it) } ?: all }
        val off = ocr.switchedOff(zones).map { OcrEntry(it.document.path, it.need, it.pages, it.offBy) }
        if (todo.isEmpty()) {
            echo("Nothing needs OCR.")
            switchedOff(off).forEach { echo(it) }
            return
        }
        val entries = todo.map { OcrEntry(it.document.path, it.need, it.pages) }
        echo("${plural(todo.size, "document")} need${if (todo.size == 1) "s" else ""} OCR: ${ocrTotals(entries)}.")
        if (dryRun) {
            echo("Longest first:")
            longest(entries).forEach { echo(it) }
            switchedOff(off).forEach { echo(it) }
            return
        }
        switchedOff(off).forEach { echo(it) }
        if (!tools.available) throw CliktError("OCR is unavailable: ${tools.problem}.", statusCode = 2)
        echo("${tools.version}, ${tools.jobs} page(s) at a time.")
        ocr.clean()

        var proposed = 0
        var failed = 0
        val started = System.nanoTime()
        todo.forEachIndexed { i, (document, need, pages) ->
            echo("[${i + 1}/${todo.size}] ${document.path}${if (pages > 1) " ($pages pages)" else ""}")
            try {
                val (plan, result) = ocr.propose(document, need) ?: return@forEachIndexed
                val what = result.summary
                val time = if (result.millis > 0) " in %.1f s".format(result.millis / 1000.0) else " (done before)"
                if (apply) {
                    service.apply(plan.id)
                    echo("    $what$time; applied, undo with: chiro undo $vault ${plan.id.takeLast(6)}")
                } else {
                    echo("    $what$time; plan ${plan.id.takeLast(6)}")
                }
                proposed++
            } catch (e: OcrException) {
                failed++
                echo("    failed: ${e.message}")
            } catch (e: PlanRejected) {
                failed++
                echo("    not proposed: ${e.why("; ")}")
            }
        }
        val minutes = (System.nanoTime() - started) / 60_000_000_000.0
        echo(
            "%s %s in %.1f min%s.".format(
                if (apply) "Applied" else "Proposed",
                plural(proposed, "plan"),
                minutes,
                if (failed > 0) ", $failed failed" else "",
            ),
        )
        if (!apply && proposed > 0) {
            echo(
                "Review them with chiro plans $vault, apply them with chiro apply $vault --all (that applies every " +
                    "pending plan of yours).",
            )
        }
        if (failed > 0) throw ProgramResult(1)
    }
}

/** A file OCR would read, for a preview: where it is, what it needs, its pages, and the folder saying `ocr: off`. */
internal data class OcrEntry(
    val path: String,
    val need: OcrCheck.Need,
    val pages: Int,
    val offBy: String? = null,
)

private fun pages(n: Int) = if (n == 1) "1 page" else "$n pages"

/** "7 scan(s) without a text layer, 2 image(s), 23 pages in all" */
internal fun ocrTotals(entries: List<OcrEntry>): String =
    "${entries.count { it.need == OcrCheck.Need.PDF }} scan(s) without a text layer, " +
        "${entries.count { it.need == OcrCheck.Need.IMAGE }} image(s), ${pages(entries.sumOf { it.pages })} in all"

/**
 * The files OCR would read, longest first, so a book shows before the run starts; the first
 * [limit] of them, and a line for the rest.
 */
internal fun longest(
    entries: List<OcrEntry>,
    limit: Int = Int.MAX_VALUE,
): List<String> {
    val sorted = entries.sortedWith(compareByDescending<OcrEntry> { it.pages }.thenBy { it.path })
    val shown = sorted.take(limit)
    val width = shown.maxOfOrNull { it.pages.toString().length } ?: 1
    val lines =
        shown.map {
            "  ${it.pages.toString().padStart(width)} ${if (it.pages == 1) "page " else "pages"}  " +
                "${if (it.need == OcrCheck.Need.PDF) "scan " else "image"}  ${it.path}"
        }
    val rest = sorted.drop(shown.size)
    return if (rest.isEmpty()) lines else lines + "  … ${rest.size} more, ${pages(rest.sumOf { it.pages })}"
}

/** What a folder note's `ocr: off` leaves out, by folder; nothing when it leaves out nothing. */
internal fun switchedOff(entries: List<OcrEntry>): List<String> {
    if (entries.isEmpty()) return emptyList()
    val byFolder = entries.groupBy { it.offBy ?: "" }.toSortedMap()
    return listOf(
        "Left out, ocr: off in their folder: ${entries.size} document(s), ${pages(entries.sumOf { it.pages })}.",
    ) +
        byFolder.map { (folder, files) ->
            "  ${files.size.toString().padStart(4)} document(s), ${pages(files.sumOf { it.pages })}  $folder"
        }
}
