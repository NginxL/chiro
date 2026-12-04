package chiro.core.ocr

import chiro.core.classify.ClassifierStep
import chiro.core.classify.CloudClassifier
import chiro.core.intake.Inbox
import chiro.core.intake.Suggester
import chiro.core.journal.JournalEvent
import chiro.core.plan.Ocr
import chiro.core.plan.Op
import chiro.core.plan.Plan
import chiro.core.plan.PlanEngine
import chiro.core.plan.SetMetadata
import chiro.core.service.VaultService
import chiro.core.text.InjectionScanner
import chiro.core.text.PdfInspector
import chiro.core.text.TextExtractor
import chiro.core.vault.Document
import chiro.core.vault.Flags
import chiro.core.vault.Location
import chiro.core.vault.NotesMeta
import chiro.core.vault.VaultScanner
import chiro.core.vault.VaultSnapshot
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.time.Duration
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import kotlin.io.path.createDirectories
import kotlin.io.path.deleteIfExists
import kotlin.io.path.exists
import kotlin.io.path.getLastModifiedTime
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.readText
import kotlin.io.path.writeText

/** OCR on one file, done and waiting for a plan to put it in place. */
data class OcrResult(
    /** SHA-256 of the bytes OCR read. */
    val input: String,
    val need: OcrCheck.Need,
    /**
     * The OCR'd PDF/A in `.chiro/ocr/`, vault-relative; null for an image, when OCR found no
     * text, or when OCRmyPDF failed and the scan stays as it is ([kept]).
     */
    val pdf: String?,
    /** The text OCR found, cleaned for a notes file; "" when it found none. */
    val text: String,
    /** How long OCR took; 0 when the result was there from an earlier run. */
    val millis: Long,
    /**
     * Why OCRmyPDF's PDF is not used, when it failed on a scan after it had read the text (a
     * damaged JPEG in the scan, say): the scan stays as it is, byte for byte, and its text goes
     * into the notes file, as an image's does. Null when OCR went as it should.
     */
    val kept: String? = null,
    /** The flags the check of the OCR'd PDF calls for; its OCR layer is not hidden text. */
    val flags: List<String> = emptyList(),
) {
    val found: Boolean get() = text.isNotBlank()

    /** For logs: "2291 characters", "no text", or that the original was kept. */
    val summary: String
        get() =
            when {
                !found -> "no text"
                kept != null ->
                    "${text.length} characters; OCRmyPDF failed ($kept), kept the original; text in the notes file"
                else -> "${text.length} characters"
            }

    /**
     * The operation that puts this result in place for document [doc]. Text that goes into the
     * notes file goes there as the characters it is ([OcrText.inert]); [text] stays as OCR read
     * it, for the checks and the suggestion.
     */
    fun op(doc: String) =
        Ocr(doc, input, pdf = pdf, text = if (pdf == null && found) OcrText.inert(text) else null, flags = flags)
}

/**
 * The OCR page's two lists at once: what needs OCR, what a folder note's `ocr: off` leaves out, and
 * how many files were not checked yet within the time given.
 */
data class OcrSurvey(
    val candidates: List<OcrCandidate>,
    val off: List<OcrCandidate>,
    val unchecked: Int,
)

/** A document that needs OCR: what it needs, and how many pages OCR reads in it (an image is one). */
data class OcrCandidate(
    val document: Document,
    val need: OcrCheck.Need,
    val pages: Int,
    /** The folder whose note says `ocr: off` above it; null when OCR runs. */
    val offBy: String? = null,
)

/**
 * OCR for the documents of one vault. The slow part, running
 * OCRmyPDF or Tesseract, happens outside the vault's lock, on a copy of the file, and its result
 * waits in `.chiro/ocr/`, named by the hash of the bytes it read; a plan then puts it in place.
 * A result is reused while it waits, so a rejected plan or a second run costs no second OCR.
 */
class VaultOcr(
    private val service: VaultService,
    val tools: OcrTools,
    /** The cloud classifier, as for intake: it reviews an inbox scan's new suggestion. */
    private val classifier: () -> CloudClassifier? = { null },
) {
    private val vault = service.vault
    private val staging = vault.resolve(PlanEngine.OCR_STAGING)

    /** What each file needs, by hash, kept in `.chiro/`: a PDF is opened once, not on every visit. */
    private val needs = OcrNeeds.of(vault)

    /** The text chiro read from each PDF: one with text has a text layer, no need to open it. */
    private val texts = vault.resolve(".chiro/text")

    /** Files OCR failed on, by hash, with why: not tried again by this process. */
    val failed = ConcurrentHashMap<String, String>()

    /**
     * OCR for [file], or the result an earlier run left; null when the file needs none. Throws
     * [OcrException] when OCR fails. When OCRmyPDF fails on a scan but has read its text, the
     * result keeps the scan and carries the text alone ([OcrResult.kept]): an output PDF that
     * OCRmyPDF calls invalid never takes the scan's place.
     */
    fun run(
        file: Path,
        need: OcrCheck.Need? = OcrCheck.need(file),
    ): OcrResult? {
        need ?: return null
        staging.createDirectories()
        // A copy, so the bytes OCR reads are the bytes the hash names, even if the file changes meanwhile.
        val copy = Files.createTempFile(staging, "input-", "." + file.fileName.toString().substringAfterLast('.'))
        try {
            Files.copy(file, copy, StandardCopyOption.REPLACE_EXISTING)
            val hash = VaultScanner.sha256(copy)
            cached(hash, need)?.let { return it }
            val started = System.nanoTime()
            val (text, kept) =
                when (need) {
                    OcrCheck.Need.PDF -> scan(copy, hash)
                    OcrCheck.Need.IMAGE -> OcrText.clean(tools.image(copy)) to null
                }
            val part = staging.resolve("$hash.txt.part")
            part.writeText(text)
            Files.move(part, staging.resolve("$hash.txt"), StandardCopyOption.REPLACE_EXISTING)
            return result(hash, need, text, (System.nanoTime() - started) / 1_000_000, kept)
        } finally {
            copy.deleteIfExists()
        }
    }

    /** OCRmyPDF on the scan [copy]: its text, and why the scan stays as it is, if it does. */
    private fun scan(
        copy: Path,
        hash: String,
    ): Pair<String, String?> {
        val pdf = staging.resolve("$hash.pdf.part")
        val sidecar = staging.resolve("$hash.txt.part")
        try {
            try {
                tools.pdf(copy, pdf, sidecar)
            } catch (e: OcrException) {
                // OCRmyPDF writes the text before it optimizes and checks the PDF; a damaged
                // JPEG fails it there. The text is good, the PDF is not: keep the scan.
                val text = if (e.exit != null && sidecar.exists()) sidecarText(sidecar) else ""
                if (text.isBlank()) throw e
                val kept = "exit ${e.exit}: ${lastLine(e.message)}"
                staging.resolve("$hash.kept").writeText(kept)
                return text to kept
            }
            val text = sidecarText(sidecar)
            staging.resolve("$hash.kept").deleteIfExists()
            if (text.isNotBlank()) Files.move(pdf, staging.resolve("$hash.pdf"), StandardCopyOption.REPLACE_EXISTING)
            return text to null
        } finally {
            pdf.deleteIfExists()
            sidecar.deleteIfExists()
        }
    }

    private fun sidecarText(sidecar: Path) =
        OcrText.clean(
            sidecar
                .readText()
                .lines()
                .filterNot { SKIPPED.matches(it) }
                .joinToString("\n"),
        )

    /** The last line of an OCRmyPDF error: the exception it ended with. */
    private fun lastLine(message: String?) =
        (message ?: "")
            .lines()
            .lastOrNull { it.isNotBlank() }
            ?.trim()
            ?.replace(Regex("""^ocrmypdf exited with \d+:\s*"""), "")
            ?.take(200)
            ?: "no message"

    private fun cached(
        hash: String,
        need: OcrCheck.Need,
    ): OcrResult? {
        val txt = staging.resolve("$hash.txt")
        if (!txt.exists()) return null
        val text = txt.readText()
        val kept = staging.resolve("$hash.kept").takeIf { need == OcrCheck.Need.PDF && it.exists() }?.readText()
        // The PDF went into the vault with an earlier plan; this is the same scan again.
        if (need == OcrCheck.Need.PDF &&
            text.isNotBlank() &&
            kept == null &&
            !staging.resolve("$hash.pdf").exists()
        ) {
            return null
        }
        return result(hash, need, text, 0, kept)
    }

    private fun result(
        hash: String,
        need: OcrCheck.Need,
        text: String,
        millis: Long,
        kept: String?,
    ): OcrResult {
        val replaces = need == OcrCheck.Need.PDF && text.isNotBlank() && kept == null
        // The PDF/A that takes the scan's place is a file of its own: it gets checked like any other.
        // Text that goes into the notes file alone (an image, a scan kept as it is) is read by
        // clients all the same: it is asked whether it aims at a model.
        val flags =
            when {
                replaces -> PdfInspector.inspect(staging.resolve("$hash.pdf"))?.flags.orEmpty()
                InjectionScanner.scan(text).isNotEmpty() -> listOf(Flags.INJECTION_SUSPECT)
                else -> emptyList()
            }
        return OcrResult(
            hash,
            need,
            if (replaces) "${PlanEngine.OCR_STAGING}/$hash.pdf" else null,
            text,
            millis,
            kept,
            flags,
        )
    }

    /**
     * Filed and inbox documents that need OCR, with what they need; none with an OCR plan
     * waiting, and none below a folder note with `ocr: off`.
     */
    fun candidates(zones: Set<Location.Zone> = setOf(Location.Zone.VAULT, Location.Zone.INBOX)): List<OcrCandidate> =
        survey(zones).candidates

    /** Filed documents that would need OCR, but a folder note above them says `ocr: off`. */
    fun switchedOff(zones: Set<Location.Zone> = setOf(Location.Zone.VAULT, Location.Zone.INBOX)): List<OcrCandidate> =
        survey(zones).off

    /**
     * Both lists of the OCR page. A file checked before is answered from `.chiro/ocr-needs.json`;
     * the others are checked now, those where OCR runs first, until [within] has passed, and the
     * rest is counted as [OcrSurvey.unchecked] for a later survey without a limit.
     */
    fun survey(
        zones: Set<Location.Zone> = setOf(Location.Zone.VAULT, Location.Zone.INBOX),
        within: Duration? = null,
    ): OcrSurvey {
        val deadline = within?.let { System.nanoTime() + it.toNanos() }
        val snapshot = service.snapshot ?: run { service.sync() }.let { service.snapshot!! }
        val waiting =
            service
                .pendingPlans()
                .flatMap { plan -> plan.ops.filterIsInstance<Ocr>().map { it.doc } }
                .toSet()
        val (off, on) =
            snapshot.documents
                .filter {
                    it.kind == Document.Kind.FILE &&
                        it.notesPath != null &&
                        it.location.zone in zones &&
                        it.meta.id != null &&
                        it.meta.id !in waiting &&
                        it.meta.ocr == null &&
                        !it.meta.signed &&
                        hashOf(snapshot, it).let { hash -> hash == null || !failed.containsKey(hash) }
                }.sortedBy { it.path }
                .map { it to OcrCheck.offBy(it.location.folder, snapshot.folderNotes) }
                .partition { (_, by) -> by != null }
        var unchecked = 0

        fun found(list: List<Pair<Document, String?>>): List<OcrCandidate> =
            list.mapNotNull { (document, by) ->
                val known = known(snapshot, document)
                val job =
                    when {
                        known != null -> known.job
                        deadline != null && System.nanoTime() > deadline -> {
                            unchecked++
                            null
                        }
                        else -> job(snapshot, document)
                    }
                job?.let { OcrCandidate(document, it.need, it.pages, by) }
            }
        val survey = OcrSurvey(found(on), found(off), unchecked)
        // Bytes no file has any more are forgotten. A cache that cannot be written is checked again next time.
        val keep =
            snapshot.hashes.values
                .toSet()
                .takeIf { it.isNotEmpty() }
        runCatching { needs.save(keep) }
        return survey
    }

    /** The bytes of [document] as the last scan read them, else as its notes say. */
    private fun hashOf(
        snapshot: VaultSnapshot,
        document: Document,
    ): String? = snapshot.hashes[document.path] ?: document.meta.sha256

    /** What [document] needs, when its bytes were checked before. */
    private fun known(
        snapshot: VaultSnapshot,
        document: Document,
    ): OcrNeeds.Entry? = hashOf(snapshot, document)?.let { needs.get(it) }

    /** What [document] needs, wherever it is; null when it needs nothing. */
    private fun job(document: Document): OcrCheck.Job? {
        val snapshot = service.snapshot ?: run { service.sync() }.let { service.snapshot!! }
        return job(snapshot, document)
    }

    private fun job(
        snapshot: VaultSnapshot,
        document: Document,
    ): OcrCheck.Job? {
        if (document.meta.ocr != null || document.meta.signed) return null
        val file = vault.resolve(document.path)
        val hash = hashOf(snapshot, document) ?: return OcrCheck.job(file, document.meta)
        needs.get(hash)?.let { return it.job }
        // A PDF whose text chiro has read has a text layer: no need to open it.
        val job =
            if (OcrCheck.isPdf(document.fileName) && TextExtractor.cached(texts, hash)?.isNotBlank() == true) {
                null
            } else {
                OcrCheck.job(file)
            }
        needs.put(hash, job)
        return job
    }

    /** What [document] needs; null when it needs nothing or a folder note says `ocr: off`. */
    private fun need(document: Document): OcrCheck.Need? {
        val snapshot = service.snapshot ?: run { service.sync() }.let { service.snapshot!! }
        if (OcrCheck.offBy(document.location.folder, snapshot.folderNotes) != null) return null
        return job(document)?.need
    }

    /**
     * OCR for [document] as a plan of its own, by [by], for review; null when it needs none. An
     * inbox document's suggestion is made again from the text OCR found.
     */
    fun propose(
        document: Document,
        need: OcrCheck.Need? = need(document),
        by: String = "user",
    ): Pair<Plan, OcrResult>? {
        val result = run(vault.resolve(document.path), need) ?: return null
        return service.propose(ops(document, result), by) to result
    }

    private var suggester: Suggester? = null

    /** The operation that puts [result] in place, and for an inbox document a suggestion from its text. */
    private fun ops(
        document: Document,
        result: OcrResult,
    ): List<Op> {
        val id = document.meta.id!!
        val ops = mutableListOf<Op>(result.op(id))
        if (result.found && document.meta.status == "inbox") {
            val snapshot = service.snapshot!!
            val chain =
                suggester
                    ?: Suggester(Suggester.folders(snapshot), service.examples.of(snapshot)).also { suggester = it }
            val rules = chain.suggest(result.text, document.fileName)
            val case = ClassifierStep.Case(document.path, document.fileName, result.text, rules, doc = id)
            val s = Inbox(service, classifier()).review(snapshot, chain, listOf(case))[document.path] ?: rules
            // A suggestion from the text, unless it knows less than the one from the name.
            if (s.folder != null || document.meta.suggestion["path"] == null) {
                val set = Inbox.toMetadata(s)
                ops += SetMetadata(id, set = set, unset = NotesMeta.SUGGESTION_KEYS.filter { it !in set })
            }
        }
        return ops
    }

    /**
     * The inbox's scans and images, one at a time: OCR, then a plan by chiro that adds the text
     * and refreshes the suggestion from it, applied at once, as intake is (the
     * inbox is chiro's until you file a document; the undo log can take it back). A document that
     * fails is logged and left until the next start. Stops early when the thread is interrupted.
     */
    fun inbox(log: (String) -> Unit = {}): List<JournalEvent> {
        val events = mutableListOf<JournalEvent>()
        suggester = null
        for ((document, need) in candidates(setOf(Location.Zone.INBOX))) {
            if (Thread.currentThread().isInterrupted) break
            try {
                val result = run(vault.resolve(document.path), need) ?: continue
                val plan = service.propose(ops(document, result), by = "chiro")
                try {
                    events += service.apply(plan.id)
                } catch (e: Exception) {
                    service.reject(plan.id)
                    throw e
                }
                log(
                    "OCR ${document.fileName}: ${result.summary}" +
                        if (result.millis > 0) " in ${result.millis / 1000} s" else "",
                )
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                break
            } catch (e: Exception) {
                document.meta.sha256?.let { failed[it] = e.message ?: e.toString() }
                log("OCR ${document.fileName} failed: ${e.message}")
            }
        }
        return events
    }

    /**
     * Removes results in `.chiro/ocr/` that no plan waits for and are older than [maxAge], and
     * leftovers of runs that were cut short.
     */
    fun clean(maxAge: Duration = Duration.ofDays(7)) {
        if (!staging.exists()) return
        val waiting =
            service
                .pendingPlans()
                .flatMap { plan -> plan.ops.filterIsInstance<Ocr>().mapNotNull { it.pdf } }
                .map { it.substringAfterLast('/').substringBefore('.') }
                .toSet()
        val now = Instant.now()
        for (file in staging.listDirectoryEntries()) {
            val age = Duration.between(file.getLastModifiedTime().toInstant(), now)
            val hash = file.fileName.toString().substringBefore('.')
            val stale =
                when {
                    file.fileName.toString().startsWith("input-") || file.fileName.toString().endsWith(".part") ->
                        age > Duration.ofDays(1)
                    else -> age > maxAge && hash !in waiting
                }
            if (stale) file.deleteIfExists()
        }
    }

    private companion object {
        /** What OCRmyPDF writes into the sidecar for a page it did not OCR. */
        val SKIPPED = Regex("""^\s*\[OCR skipped on page.*]\s*$""")
    }
}
