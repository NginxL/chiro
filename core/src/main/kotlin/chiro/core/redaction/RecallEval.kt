package chiro.core.redaction

import chiro.core.knownsecrets.KnownSecrets
import chiro.core.knownsecrets.foldForMatching
import chiro.core.pii.PiiDetector
import chiro.core.pii.PresidioDetector
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.nio.file.Path
import kotlin.io.path.exists
import kotlin.io.path.readLines
import kotlin.io.path.readText

/**
 * The recall targets: a labelled entity counts as
 * caught when every letter and digit of it is covered, by the known-secrets list, by the detector,
 * or by both together. Per type, and for "own data": labels whose text is one of the list's
 * entries. Counts only: no text leaves this class.
 */
class RecallEval(
    private val secrets: KnownSecrets,
    private val detector: PiiDetector?,
) {
    /** One labelled entity: `[start, end)` in the text's chars. */
    data class Label(
        val type: String,
        val start: Int,
        val end: Int,
    )

    data class Counts(
        var gold: Int = 0,
        var list: Int = 0,
        var detector: Int = 0,
        var together: Int = 0,
    ) {
        fun recall(): Double = if (gold == 0) 1.0 else together.toDouble() / gold
    }

    class Report(
        val byType: Map<String, Counts>,
        /** Labels that are the list's own entries, and how many the list alone caught. */
        val own: Counts,
        val documents: Int,
    ) {
        val total: Counts
            get() =
                Counts(
                    byType.values.sumOf { it.gold },
                    byType.values.sumOf { it.list },
                    byType.values.sumOf { it.detector },
                    byType.values.sumOf { it.together },
                )

        /** Own data at least [own] (0.99), every type together at least [perType] (0.90). */
        fun meets(
            ownTarget: Double = 0.99,
            perType: Double = 0.90,
        ): Boolean =
            (own.gold == 0 || own.list.toDouble() / own.gold >= ownTarget) &&
                byType.values.all { it.recall() >= perType }

        fun table(): String =
            buildString {
                appendLine("type                gold   list  detector  together  recall")
                for ((type, c) in byType.toSortedMap()) {
                    appendLine(
                        "%-18s %5d  %5d  %8d  %8d  %5.1f %%".format(
                            type,
                            c.gold,
                            c.list,
                            c.detector,
                            c.together,
                            100 * c.recall(),
                        ),
                    )
                }
                val t = total
                appendLine(
                    "%-18s %5d  %5d  %8d  %8d  %5.1f %%".format(
                        "all",
                        t.gold,
                        t.list,
                        t.detector,
                        t.together,
                        100 * t.recall(),
                    ),
                )
                if (own.gold > 0) {
                    appendLine(
                        "own data (the list): %d of %d caught by the list, %.1f %%".format(
                            own.list,
                            own.gold,
                            100.0 * own.list / own.gold,
                        ),
                    )
                }
                append("$documents documents")
            }
    }

    companion object {
        /**
         * Labelled documents: `text/<doc>.txt`, and `labels/labels.jsonl`
         * with code-point offsets. `NON_PERSONAL` is neither required nor scored.
         */
        fun labelled(dir: Path): List<Pair<String, List<Label>>> {
            val file = dir.resolve("labels/labels.jsonl")
            require(file.exists()) { "$file is missing" }
            val byDoc =
                file
                    .readLines()
                    .filter { it.isNotBlank() }
                    .map { Json.parseToJsonElement(it).jsonObject }
                    .filter { it["type"]!!.jsonPrimitive.content != "NON_PERSONAL" }
                    .groupBy { it["doc"]!!.jsonPrimitive.content }
            return byDoc.mapNotNull { (doc, entries) ->
                val text = dir.resolve("text/$doc.txt").takeIf { it.exists() }?.readText() ?: return@mapNotNull null
                text to
                    entries.map {
                        Label(
                            it["type"]!!.jsonPrimitive.content,
                            PresidioDetector.chars(text, it["start"]!!.jsonPrimitive.int),
                            PresidioDetector.chars(text, it["end"]!!.jsonPrimitive.int),
                        )
                    }
            }
        }

        /** JSON Lines of `{text, entities: [{type, text}]}`: every occurrence of an entity's text is a label. */
        fun synthetic(file: Path): List<Pair<String, List<Label>>> =
            file.readLines().filter { it.isNotBlank() }.map { line ->
                val o = Json.parseToJsonElement(line).jsonObject
                val text = o["text"]!!.jsonPrimitive.content
                val labels =
                    o["entities"]!!.jsonArray.flatMap { e ->
                        val type = e.jsonObject["type"]!!.jsonPrimitive.content
                        val value = e.jsonObject["text"]!!.jsonPrimitive.content
                        Regex(
                            Regex.escape(value),
                        ).findAll(text).map { Label(type, it.range.first, it.range.last + 1) }.toList()
                    }
                text to labels
            }
    }

    fun run(documents: List<Pair<String, List<Label>>>): Report {
        val byType = sortedMapOf<String, Counts>()
        val own = Counts()
        val ownValues =
            secrets.entries
                .map { foldForMatching(it.value) }
                .filter { it.length >= 3 }
                .toSet()
        for ((text, labels) in documents) {
            val fromList = BooleanArray(text.length)
            secrets.find(text).forEach { m -> for (i in m.start until m.end) fromList[i] = true }
            val fromDetector = BooleanArray(text.length)
            detector?.analyze(text)?.detections?.forEach { d ->
                for (i in d.start until minOf(d.end, text.length)) {
                    fromDetector[i] =
                        true
                }
            }
            for (l in labels) {
                val positions = (l.start until minOf(l.end, text.length)).filter { text[it].isLetterOrDigit() }
                if (positions.isEmpty()) continue
                val c = byType.getOrPut(l.type) { Counts() }
                val list = positions.all { fromList[it] }
                val det = positions.all { fromDetector[it] }
                val both = positions.all { fromList[it] || fromDetector[it] }
                c.gold++
                if (list) c.list++
                if (det) c.detector++
                if (both) c.together++
                if (foldForMatching(text.substring(l.start, l.end)) in ownValues) {
                    own.gold++
                    if (list) own.list++
                    if (both) own.together++
                }
            }
        }
        return Report(byType, own, documents.size)
    }
}
