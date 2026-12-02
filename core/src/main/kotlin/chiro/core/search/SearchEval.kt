package chiro.core.search

import chiro.core.vault.VaultSnapshot
import org.snakeyaml.engine.v2.api.Load
import org.snakeyaml.engine.v2.api.LoadSettings
import java.nio.file.Path
import kotlin.io.path.readText

/** One question from evals/search-questions.yaml and how search did on it. */
data class EvalResult(
    val question: String,
    val kind: String,
    val expected: List<String>,
    /** `sample:` keys of the top hits, best first. */
    val found: List<String>,
    val passed: Boolean,
    /** 1-based rank of the first expected document in the top [SearchEval.DEPTH], null when absent. */
    val firstRank: Int?,
    /** Share of expected documents in the top [SearchEval.TOP]. */
    val recall: Double,
)

data class EvalReport(
    val results: List<EvalResult>,
) {
    val passed get() = results.count { it.passed }

    /** Mean reciprocal rank over questions that expect documents. */
    val mrr: Double
        get() = results.filter { it.expected.isNotEmpty() }.map { r -> r.firstRank?.let { 1.0 / it } ?: 0.0 }.average()

    fun byKind(): Map<String, Pair<Int, Int>> =
        results.groupBy { it.kind }.toSortedMap().mapValues { (_, list) -> list.count { it.passed } to list.size }
}

/**
 * Runs the search questions against an index of the sample vault. A question with expected
 * documents passes when the first of them is in the top [TOP]; a `negative` one when nothing
 * comes back; an `exclusion` one when none of its `forbid` documents comes back. Documents are
 * named by their `sample:` key, or, in a folder without one (a private eval over real
 * documents), by their vault-relative path.
 */
object SearchEval {
    const val TOP = 5
    const val DEPTH = 10

    @Suppress("UNCHECKED_CAST")
    fun run(
        questions: Path,
        index: SearchIndex,
        snapshot: VaultSnapshot,
        prefix: Boolean = false,
    ): EvalReport {
        val keyOf =
            snapshot.documents
                .mapNotNull { d ->
                    d.meta.id?.let { it to (d.meta.raw["sample"]?.toString() ?: it) }
                }.toMap()
        val root = Load(LoadSettings.builder().build()).loadFromString(questions.readText()) as Map<String, Any?>
        val results =
            (root["questions"] as List<Map<String, Any?>>).map { q ->
                val text = q["q"].toString()
                val kind = q["kind"].toString()
                val expected = (q["expect"] as? List<*>)?.map { it.toString() } ?: emptyList()
                val forbid = (q["forbid"] as? List<*>)?.map { it.toString() } ?: emptyList()
                val found = index.search(text, DEPTH, prefix = prefix).map { keyOf[it.key] ?: it.path }
                val firstRank = found.indexOfFirst { it in expected }.takeIf { it >= 0 }?.plus(1)
                val recall =
                    if (expected.isEmpty()) {
                        1.0
                    } else {
                        expected.count { it in found.take(TOP) }.toDouble() /
                            expected.size
                    }
                val passed =
                    when (kind) {
                        "negative" -> found.isEmpty()
                        "exclusion" -> found.none { it in forbid }
                        else -> firstRank != null && firstRank <= TOP
                    }
                EvalResult(text, kind, expected, found, passed, firstRank, recall)
            }
        return EvalReport(results)
    }
}
