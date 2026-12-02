package chiro.core.redaction

import chiro.core.knownsecrets.KnownSecrets
import chiro.core.knownsecrets.foldForMatching
import chiro.core.pii.Detection
import java.time.Clock
import java.time.Duration
import java.time.Instant

/**
 * Placeholders for one client and window (stable within a grant window): the same
 * person, IBAN or address gets the same `<PERSON_1>` in every text the client reads meanwhile, so
 * a model can still tell who paid whom, and never learns more than that it is the same.
 */
class Placeholders {
    private val byKey = HashMap<String, String>()
    private val counts = HashMap<String, Int>()

    /**
     * What each placeholder replaced in each document, in answers that reached the client: per
     * document, per placeholder, the texts as they stood there. Only these may be revealed.
     */
    private val given = HashMap<String, HashMap<String, LinkedHashSet<String>>>()

    /** The placeholder of [key] as a [type]: `<PERSON_1>`, the next number for a new key. */
    @Synchronized
    fun of(
        type: String,
        key: String,
    ): String = byKey.getOrPut("$type|$key") { "<${type}_${counts.merge(type, 1, Int::plus)}>" }

    @get:Synchronized
    val size: Int get() = byKey.size

    /** The client was given [placeholder] in an answer about [doc], where it replaced [values]. */
    @Synchronized
    fun give(
        doc: String,
        placeholder: String,
        values: Collection<String>,
    ) {
        given.getOrPut(doc) { HashMap() }.getOrPut(placeholder) { LinkedHashSet() }.addAll(values)
    }

    /** What [placeholder] replaced in answers about [doc] the client was given; null when it got none. */
    @Synchronized
    fun given(
        doc: String,
        placeholder: String,
    ): Set<String>? = given[doc]?.get(placeholder)?.toSet()
}

/**
 * What the redaction of one answer replaced, per document: placeholder and the text it stood for.
 * The gateway keeps in the client's [Placeholders] only what then left in the answer.
 */
class Replaced {
    private val byDoc = HashMap<String, HashMap<String, LinkedHashSet<String>>>()

    /** Records into [doc]'s part; the callback the redaction calls for each span it replaces. */
    fun into(doc: String?): ((String, String) -> Unit)? =
        doc?.let { d ->
            { placeholder, original ->
                synchronized(this) {
                    byDoc.getOrPut(d) { HashMap() }.getOrPut(placeholder) { LinkedHashSet() }.add(original)
                }
            }
        }

    /** Every document with replacements, and per placeholder what it replaced there. */
    @Synchronized
    fun all(): Map<String, Map<String, Set<String>>> = byDoc.mapValues { (_, m) -> m.mapValues { it.value.toSet() } }
}

/**
 * Each client's [Placeholders], kept while it keeps asking and forgotten after [idle] without a
 * request: then a new window starts and numbering begins again. In memory only, so a restart
 * starts new windows too (MCP 2026-07-28 has no sessions; the window is keyed to the client's
 * credential).
 */
class PlaceholderWindows(
    private val idle: Duration = Duration.ofHours(1),
    private val clock: Clock = Clock.systemUTC(),
) {
    private class Window(
        val placeholders: Placeholders,
        var last: Instant,
    )

    private val windows = HashMap<String, Window>()

    @Synchronized
    fun of(client: String): Placeholders {
        val now = clock.instant()
        windows.entries.removeIf { Duration.between(it.value.last, now) > idle }
        val w = windows.getOrPut(client) { Window(Placeholders(), now) }
        w.last = now
        return w.placeholders
    }
}

/** A text with its personal data replaced, and how much was replaced. */
data class Redacted(
    val text: String,
    /** Spans replaced from the known-secrets list. */
    val known: Int,
    /** Spans replaced from the detector's findings. */
    val detected: Int,
)

/**
 * Replaces personal data in a text with placeholders: the
 * known-secrets list first, then what the detector found where the list found nothing. Where
 * the two overlap the list wins, and what the detector found beyond it stays a span of its own;
 * overlapping findings of the detector become one span. Text, never originals.
 */
class RedactionEngine(
    private val secrets: KnownSecrets,
) {
    private data class Span(
        val start: Int,
        val end: Int,
        val type: String,
        val key: String,
    )

    /**
     * [detections] are the detector's findings in exactly this [text]. With [keepLines], no span
     * runs over a line break: for metadata fields joined by `\n`, so that each line stays one field.
     */
    fun redact(
        text: String,
        detections: List<Detection>,
        placeholders: Placeholders,
        keepLines: Boolean = false,
        /** Told of each placeholder put in and the text it replaced. */
        replaced: ((String, String) -> Unit)? = null,
    ): Redacted {
        val known =
            secrets
                .find(text)
                .flatMap { m ->
                    split(text, m.start, m.end, keepLines).map { (s, e) ->
                        Span(s, e, m.type.placeholder, "known:${m.secret.id}")
                    }
                }
        val covered = known.map { it.start until it.end }
        // The detector's findings outside the list's, each piece trimmed to its letters and digits.
        val pieces =
            detections
                .filter { it.start < it.end && it.start >= 0 && it.end <= text.length }
                .flatMap { d ->
                    subtract(d.start, d.end, covered)
                        .flatMap { (s, e) -> split(text, s, e, keepLines) }
                        .mapNotNull { (s, e) -> trim(text, s, e)?.let { (ts, te) -> Triple(ts, te, d) } }
                }.sortedBy { it.first }
        val detected = ArrayList<Span>()
        var i = 0
        while (i < pieces.size) {
            var (start, end, best) = pieces[i]
            var j = i + 1
            while (j < pieces.size && pieces[j].first < end) {
                val (s, e, d) = pieces[j]
                if (e - s > best.end - best.start || (e - s == best.end - best.start && d.score > best.score)) best = d
                end = maxOf(end, e)
                if (s < start) start = s
                j++
            }
            detected += Span(start, end, best.type, "pii:" + foldForMatching(text.substring(start, end)))
            i = j
        }
        val spans = (known + detected).sortedBy { it.start }
        val out = StringBuilder(text.length)
        var pos = 0
        for (s in spans) {
            if (s.start < pos) continue
            val placeholder = placeholders.of(s.type, s.key)
            out.append(text, pos, s.start).append(placeholder)
            replaced?.invoke(placeholder, text.substring(s.start, s.end))
            pos = s.end
        }
        out.append(text, pos, text.length)
        return Redacted(out.toString(), known.size, detected.size)
    }

    private fun subtract(
        start: Int,
        end: Int,
        covered: List<IntRange>,
    ): List<Pair<Int, Int>> {
        var parts = listOf(start to end)
        for (c in covered) {
            parts =
                parts.flatMap { (s, e) ->
                    if (c.last < s || c.first >= e) {
                        listOf(s to e)
                    } else {
                        listOfNotNull(
                            (s to c.first).takeIf { c.first > s },
                            (c.last + 1 to e).takeIf { c.last + 1 < e },
                        )
                    }
                }
        }
        return parts
    }

    private fun split(
        text: String,
        start: Int,
        end: Int,
        keepLines: Boolean,
    ): List<Pair<Int, Int>> {
        if (!keepLines) return listOf(start to end)
        val out = ArrayList<Pair<Int, Int>>()
        var s = start
        for (k in start until end) {
            if (text[k] == '\n') {
                if (k > s) out += s to k
                s = k + 1
            }
        }
        if (end > s) out += s to end
        return out
    }

    /** [start, end) without separators at either end; null when nothing but separators. */
    private fun trim(
        text: String,
        start: Int,
        end: Int,
    ): Pair<Int, Int>? {
        var s = start
        var e = end
        while (s < e && !text[s].isLetterOrDigit()) s++
        while (e > s && !text[e - 1].isLetterOrDigit()) e--
        return if (s < e) s to e else null
    }
}
