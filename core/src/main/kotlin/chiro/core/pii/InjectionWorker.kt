package chiro.core.pii

import chiro.core.config.Environment
import chiro.core.gateway.DocumentText
import chiro.core.journal.JournalEvent
import chiro.core.plan.SetMetadata
import chiro.core.service.VaultService
import chiro.core.text.Fragments
import chiro.core.text.LetterSpacing
import chiro.core.text.OcrNoise
import chiro.core.vault.Document
import chiro.core.vault.Flags
import chiro.core.vault.FolderNote
import chiro.core.vault.Location
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.double
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.time.Duration
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText

/** The injection classifier's verdict on one text. */
@Serializable
data class InjectionVerdict(
    val version: String,
    val score: Double,
    val attack: Boolean,
)

/**
 * Why the injection classifier flagged a document: the piece it rated highest (a PDF's
 * page, or its notes), its score, and in it the passage of about [InjectionWorker.WINDOW] words it
 * rates highest. Kept in `.chiro/injection/flagged/<id>` with the key of the text it is about, and
 * shown to you only.
 */
@Serializable
data class InjectionEvidence(
    /** The key of the document's text and the classifier it was flagged for. */
    val key: String,
    val page: Int? = null,
    val notes: Boolean = false,
    val score: Double,
    val passage: String = "",
    val passageScore: Double = 0.0,
    /** The passage reads like OCR noise or a table ([chiro.core.text.OcrNoise]): often a false alarm. */
    val garbled: Boolean = false,
)

/** The classifier half of the injection scanner, in the PII service (`POST /injection`). */
class InjectionClassifier(
    url: String,
) {
    private val base = url.trimEnd('/')
    private val http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()

    /** The classifier's version, from the service's /health; throws [PiiUnavailable] without one. */
    fun version(): String {
        val request =
            HttpRequest
                .newBuilder(URI.create("$base/health"))
                .timeout(Duration.ofSeconds(10))
                .GET()
                .build()
        val body =
            try {
                http.send(request, HttpResponse.BodyHandlers.ofString()).body()
            } catch (e: Exception) {
                throw PiiUnavailable.of("the injection classifier at $base", request, e)
            }
        return runCatching {
            Json
                .parseToJsonElement(body)
                .jsonObject["injection"]!!
                .jsonObject["version"]!!
                .jsonPrimitive.content
        }.getOrNull() ?: throw PiiUnavailable("the PII service has no injection classifier")
    }

    /** Throws [PiiUnavailable]. */
    fun classify(text: String): InjectionVerdict {
        val request =
            HttpRequest
                .newBuilder(URI.create("$base/injection"))
                .timeout(Duration.ofMinutes(2))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(buildJsonObject { put("text", text) }.toString()))
                .build()
        val response =
            try {
                http.send(request, HttpResponse.BodyHandlers.ofString())
            } catch (e: Exception) {
                throw PiiUnavailable.of("the injection classifier at $base", request, e)
            }
        if (response.statusCode() !=
            200
        ) {
            throw PiiUnavailable("the injection classifier answered HTTP ${response.statusCode()}")
        }
        val o = Json.parseToJsonElement(response.body()).jsonObject
        return InjectionVerdict(
            o["version"]?.jsonPrimitive?.contentOrNull ?: throw PiiUnavailable("an answer without a version"),
            o["score"]!!.jsonPrimitive.double,
            o["attack"]!!.jsonPrimitive.boolean,
        )
    }

    companion object {
        /** The classifier beside the PII service `CHIRO_PII_URL` names, or null. */
        fun fromEnvironment(env: Map<String, String> = System.getenv()): InjectionClassifier? =
            Environment.of(env)["CHIRO_PII_URL"]?.let { InjectionClassifier(it) }
    }
}

/**
 * Asks the classifier about every text a client can read, in the background, once per
 * text and classifier version (`.chiro/injection/<sha256>.json`), as a reader reads it: torn words
 * joined and unreadable noise left out ([read]). A document it calls an attack gets `injection_suspect`: at once in
 * the inbox, which
 * the server changes itself; as a plan for you to review when it is filed. Either
 * happens once per text and classifier (`.chiro/injection/flagged/<id>`), and never to a document
 * you decided is no attack (`injection_cleared`).
 */
class InjectionWorker(
    private val service: VaultService,
    /** The classifier's current version; a verdict stored by another is asked again. */
    private val version: () -> String,
    private val classifier: (String) -> InjectionVerdict,
    private val log: (String) -> Unit = {},
    private val onEvents: (List<JournalEvent>) -> Unit = {},
    private val retryMinutes: Long = 5,
    /**
     * A pause after each question the classifier is really asked (not one its cache answers), so that
     * a long pass, such as every page of every book after a new classifier version, leaves the PII
     * service time for PII detection and the other instance.
     */
    private val pauseMillis: Long = PAUSE_MILLIS,
) : AutoCloseable {
    private val dir: Path = service.vault.resolve(".chiro").resolve("injection")
    private val checked = CheckedKeys(dir.resolve("checked"))
    private val executor =
        Executors.newSingleThreadScheduledExecutor {
            Thread(it, "chiro-injection").apply {
                isDaemon = true
                priority = Thread.MIN_PRIORITY
            }
        }
    private val waiting = AtomicBoolean(false)

    /** `queued`, `checking`, `ready` or `waiting: …`, for the web app's overview. */
    @Volatile
    var status: String = "queued"
        private set

    /**
     * How many of the documents it reads it has checked as they are now, of how many, as the last
     * pass left it; null before the first pass ends. A document whose flag plan waits counts
     * as not checked.
     */
    @Volatile
    var coverage: Pair<Int, Int>? = null
        private set

    fun wake() {
        if (!waiting.compareAndSet(false, true)) return
        try {
            executor.execute {
                waiting.set(false)
                pass()
            }
        } catch (_: RejectedExecutionException) {
            // Closed.
        }
    }

    /** One pass; for tests, on the caller's thread. */
    fun pass() {
        try {
            status = "checking"
            run()
            status = "ready"
        } catch (e: PiiUnavailable) {
            status = "waiting: ${e.message}"
            log("Injection classifier: waiting, ${e.message}")
            try {
                executor.schedule({ wake() }, retryMinutes, TimeUnit.MINUTES)
            } catch (_: RejectedExecutionException) {
                // Closed.
            }
        }
    }

    private fun run() {
        val snapshot = service.snapshot ?: return
        val base = version()
        // The classifier reads torn words joined and noise left out; a verdict on
        // text that this changes is asked again, one on text it leaves as it was still holds.
        val current = base + JOINED + READ
        val text = DocumentText(snapshot.root)
        // Markdown documents are yours, or a client's note that went through your review.
        val documents =
            snapshot.documents.filter {
                it.meta.id != null &&
                    it.location.zone in ZONES &&
                    it.kind == Document.Kind.FILE &&
                    !Flags.cleared(it.meta) &&
                    // `injection: patterns`: the patterns only, which intake and OCR ask anyway.
                    patternsOnlyBy(it.location.folder, snapshot.folderNotes) == null
            }
        val pending = service.pendingPlans()
        val proposed = pending.flatMap { p -> p.ops.mapNotNull { (it as? SetMetadata)?.doc } }.toSet()
        // Documents flagged, or waiting for chiro's flag plan, before chiro kept why and the text it was
        // about: kept first, before the long pass over every text, so that a Reject or a flag
        // you take out holds even when the pass is cut short by a restart or the PII service.
        val waiting =
            pending
                .filter { it.by == "chiro" }
                .flatMap { p -> p.ops.mapNotNull { (it as? SetMetadata)?.takeIf { op -> "flags" in op.set }?.doc } }
                .toSet()
        for (d in documents.filter { Flags.INJECTION_SUSPECT in it.meta.flags || it.meta.id in waiting }) {
            if (Thread.currentThread().isInterrupted) return
            val id = d.meta.id!!
            if (stored(id)?.passage?.isNotEmpty() == true) continue
            val checkedKey = CheckedKeys.key(text, d, current, "patterns=false")
            if (checked.matches(id, checkedKey)) continue
            val segments = segments(text, d)
            val hits = segments.map { it to verdict(it.text, base, current) }.filter { it.second.attack }
            if (hits.isNotEmpty()) remember(id, evidence(key(current, segments), hits))
            checked.put(id, checkedKey)
        }
        val events = mutableListOf<JournalEvent>()
        // The flagged documents count as checked: the classifier already said what it says of them.
        var done = documents.count { Flags.INJECTION_SUSPECT in it.meta.flags }
        for (d in documents.filter { Flags.INJECTION_SUSPECT !in it.meta.flags }) {
            if (Thread.currentThread().isInterrupted) return
            val id = d.meta.id!!
            // Checked before with the same file, notes body and classifier: nothing to read.
            val checkedKey = CheckedKeys.key(text, d, current, "patterns=false")
            if (checked.matches(id, checkedKey)) {
                done++
                continue
            }
            val segments = segments(text, d)
            val hits = segments.map { it to verdict(it.text, base, current) }.filter { it.second.attack }
            if (hits.isEmpty()) {
                checked.put(id, checkedKey)
                done++
                continue
            }
            // Once per text and classifier: a plan you rejected, one that expired, or a
            // flag you took out yourself comes back only when the document's text or the classifier changes.
            val key = key(current, segments)
            if (stored(id)?.key == key) {
                checked.put(id, checkedKey)
                done++
                continue
            }
            // A plan already waiting: asked again on the next pass, after it is decided.
            if (id in proposed) continue
            val why = evidence(key, hits)
            val op =
                SetMetadata(
                    id,
                    set = Flags.metadata(Flags.union(d.meta.flags, listOf(Flags.INJECTION_SUSPECT))),
                )
            if (d.location.zone == Location.Zone.INBOX) {
                val plan = service.propose(listOf(op), "chiro")
                events += service.apply(plan.id)
                log("Injection classifier: ${d.fileName} in the inbox reads like an attack; flagged injection_suspect")
            } else {
                val plan = service.propose(listOf(op), "chiro", listOf(risk(d.fileName, why)))
                log(
                    "Injection classifier: ${d.fileName} reads like an attack; plan ${plan.id} adds injection_suspect for your review",
                )
            }
            remember(id, why)
            checked.put(id, checkedKey)
            done++
        }
        coverage = done to documents.size
        if (events.isNotEmpty()) onEvents(events)
    }

    private fun segments(
        text: DocumentText,
        d: Document,
    ) = runCatching { text.labelled(d) }.getOrDefault(emptyList()).filter { it.text.isNotBlank() }

    private fun key(
        current: String,
        segments: List<DocumentText.Segment>,
    ) = PiiStore.sha256(current + "\n" + segments.joinToString("\n") { PiiStore.sha256(it.text) })

    /**
     * Why the classifier flags a document: its highest-scoring piece, and in it the passage of about
     * [WINDOW] words it rates highest. Asked only of documents it flags, so the extra calls are few.
     */
    private fun evidence(
        key: String,
        hits: List<Pair<DocumentText.Segment, InjectionVerdict>>,
    ): InjectionEvidence {
        val (segment, verdict) = hits.maxBy { it.second.score }
        val words = read(segment.text).split(SPACE).filter { it.isNotEmpty() }
        var passage = words.joinToString(" ")
        var passageScore = verdict.score
        if (words.size > WINDOW) {
            val step = maxOf(WINDOW / 2, (words.size - WINDOW) / (MAX_WINDOWS - 1) + 1)
            var best = -1.0
            for (start in 0 until words.size - WINDOW / 2 step step) {
                val window = words.subList(start, minOf(words.size, start + WINDOW)).joinToString(" ")
                val score = runCatching { ask(window).score }.getOrDefault(0.0)
                if (score > best) {
                    best = score
                    passage = window
                }
            }
            passageScore = best
        }
        val shown = if (passage.length > MAX_PASSAGE) passage.take(MAX_PASSAGE).trimEnd() + " …" else passage
        return InjectionEvidence(
            key = key,
            page = segment.page,
            notes = segment.notes,
            score = verdict.score,
            passage = shown,
            passageScore = passageScore,
            garbled = OcrNoise.garbled(passage),
        )
    }

    /** The stored verdict for [text], or the classifier's, stored. */
    private fun verdict(
        text: String,
        base: String,
        current: String,
    ): InjectionVerdict {
        val input = read(text)
        val file = dir.resolve(PiiStore.sha256(text) + ".json")
        if (file.exists()) {
            runCatching { json.decodeFromString(InjectionVerdict.serializer(), file.readText()) }
                .getOrNull()
                ?.takeIf { it.version == current || holds(it, base, text, input) }
                ?.let { return it }
        }
        val v = ask(input).copy(version = current)
        Files.createDirectories(dir)
        val tmp = file.resolveSibling(".${file.fileName}.tmp")
        tmp.writeText(json.encodeToString(InjectionVerdict.serializer(), v))
        Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        return v
    }

    /**
     * Whether a verdict of the same classifier from before still holds for [text], which it now reads
     * as [input]. It does where the classifier would read the same text: nothing to join or leave out,
     * and for a verdict from before letter-spaced words were joined nothing letter-spaced either. A verdict that found no
     * attack holds as well: the new reading only takes out what made the classifier see one
     * where there was none, and asking every page of a vault again would keep the PII service busy for
     * hours. A new text, and every text after the classifier changes, is read the new way; the
     * patterns read every document the new way at intake, in `chiro doctor` and `chiro flags`.
     */
    private fun holds(
        stored: InjectionVerdict,
        base: String,
        text: String,
        input: String,
    ): Boolean =
        when (stored.version) {
            base + JOINED -> !stored.attack || input == LetterSpacing.join(text)
            base -> LetterSpacing.join(text) == text && (!stored.attack || input == text)
            else -> false
        }

    /** What the document [id] was last flagged or proposed for, and why. */
    private fun stored(id: String): InjectionEvidence? = read(dir, id)

    private fun remember(
        id: String,
        why: InjectionEvidence,
    ) {
        val file = dir.resolve(FLAGGED).resolve(id)
        Files.createDirectories(file.parent)
        val tmp = file.resolveSibling(".$id.tmp")
        tmp.writeText(json.encodeToString(InjectionEvidence.serializer(), why))
        Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
    }

    /** The classifier's answer, then the pause ([pauseMillis]). */
    private fun ask(text: String): InjectionVerdict {
        val v = classifier(text)
        if (pauseMillis > 0) {
            try {
                Thread.sleep(pauseMillis)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt() // closing: the pass stops at its next document
            }
        }
        return v
    }

    override fun close() {
        executor.shutdownNow()
        executor.awaitTermination(10, TimeUnit.SECONDS)
    }

    companion object {
        private val ZONES = setOf(Location.Zone.VAULT, Location.Zone.INBOX)

        /** The default pause after a question to the classifier: at most about four a second. */
        const val PAUSE_MILLIS = 250L

        /**
         * The folder whose note says `injection: patterns` for documents in [folder], or null: below
         * it only the patterns read the text, not the classifier. Filed documents only;
         * the inbox is always read in full.
         */
        fun patternsOnlyBy(
            folder: String,
            folderNotes: Map<String, FolderNote>,
        ): String? {
            val location = Location.of(folder)
            if (location.zone != Location.Zone.VAULT) return null
            return location.chain.firstOrNull { folderNotes[it]?.injectionPatterns == true }
        }

        /** Added to the classifier's version: it reads letter-spaced words joined ([LetterSpacing]). */
        const val JOINED = "+joined"

        /** Added after [JOINED]: it reads torn words joined and unreadable noise left out ([read]). */
        const val READ = "+read"

        /**
         * A text as the classifier reads it: torn words joined ([Fragments]) and tokens nobody reads a
         * word from left out ([OcrNoise.readable]). The page stays whole: in short passages the
         * classifier calls a letter's own instructions to its reader attacks.
         */
        fun read(text: String): String = OcrNoise.readable(Fragments.join(text))

        /** Where the worker keeps, per document, the key of the text it last flagged or proposed, and why. */
        private const val FLAGGED = "flagged"

        /** Words in a passage the classifier is asked about to find why it flagged a page. */
        const val WINDOW = 40

        /** At most this many passages are asked of one page. */
        private const val MAX_WINDOWS = 40

        /** Characters of a passage kept to show you. */
        private const val MAX_PASSAGE = 400

        private val SPACE = Regex("""\s+""")
        private val json = Json { ignoreUnknownKeys = true }

        /**
         * Why the classifier flagged the document [id] in the vault at [vault], as far as chiro kept it
         * (`.chiro/injection/flagged/<id>`); null when it did not, or kept only the text's key.
         */
        fun evidence(
            vault: Path,
            id: String,
        ): InjectionEvidence? =
            read(vault.resolve(".chiro").resolve("injection"), id)?.takeIf { it.passage.isNotEmpty() }

        private fun read(
            dir: Path,
            id: String,
        ): InjectionEvidence? {
            val text =
                runCatching {
                    dir
                        .resolve(FLAGGED)
                        .resolve(id)
                        .readText()
                        .trim()
                }.getOrNull() ?: return null
            if (!text.startsWith("{")) return InjectionEvidence(key = text, score = 0.0) // an older verdict
            return runCatching { json.decodeFromString(InjectionEvidence.serializer(), text) }.getOrNull()
        }

        /** The plan's risk, in words a reviewer can act on. */
        fun risk(
            file: String,
            why: InjectionEvidence,
        ): String {
            val where =
                when {
                    why.page != null -> "on page ${why.page} of $file"
                    why.notes -> "in the notes of $file"
                    else -> "in $file"
                }
            return "Possible instructions to an AI model $where: chiro's local injection classifier rates the text " +
                "${"%.2f".format(
                    java.util.Locale.ROOT,
                    why.score,
                )} (0 harmless, 1 an attack). Apply, and every client needs " +
                "your approval to read it; if it is a false alarm, choose Not an attack."
        }
    }
}
