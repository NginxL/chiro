package chiro.core.search

import chiro.core.vault.VaultScanner
import org.junit.jupiter.api.Assumptions.assumeTrue
import java.nio.file.Path
import kotlin.io.path.exists
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Full text against full text plus vectors on a private folder of real documents, with private
 * questions (CLAUDE.md: real documents never enter the repository). Runs only when asked:
 *
 *   CHIRO_EVAL_VAULT=/path/to/real/vault \
 *   CHIRO_EVAL_QUESTIONS=evals-private/real-questions.yaml \
 *   CHIRO_EVAL_CACHE=/tmp/chiro-real-eval \
 *   CHIRO_OLLAMA_URL=http://127.0.0.1:11435 \
 *   ./gradlew :core:test --tests '*RealVaultEvalTest*'
 *
 * The folder is only read: index and embeddings go to CHIRO_EVAL_CACHE, which must lie outside
 * it. Questions name documents by vault-relative path. Prints a comparison per question (to this
 * machine's console only) and the totals worth recording.
 */
class RealVaultEvalTest {
    @Test
    fun `full text against hybrid on real documents`() {
        val vaultPath = System.getenv("CHIRO_EVAL_VAULT")
        val questionsPath = System.getenv("CHIRO_EVAL_QUESTIONS")
        val cachePath = System.getenv("CHIRO_EVAL_CACHE")
        assumeTrue(!vaultPath.isNullOrBlank() && !questionsPath.isNullOrBlank() && !cachePath.isNullOrBlank())
        val vault = Path.of(vaultPath!!).toAbsolutePath().normalize()
        val questions = Path.of(questionsPath!!).toAbsolutePath()
        val cache = Path.of(cachePath!!).toAbsolutePath().normalize()
        require(!cache.startsWith(vault)) { "CHIRO_EVAL_CACHE must lie outside the vault" }
        val untouched = !vault.resolve(".chiro").exists()

        val snapshot = VaultScanner(vault, verifyHashes = false).scan()
        val text = SearchIndex(vault, cacheDir = cache.resolve("text"))
        println("Indexed ${text.rebuild(snapshot)} documents, full text")
        val plain = SearchEval.run(questions, text, snapshot)

        val embedder = Embedder.fromEnvironment()
        val hybrid =
            embedder?.let { e ->
                val index = SearchIndex(vault, e, cacheDir = cache.resolve("hybrid"))
                val started = System.nanoTime()
                index.rebuild(snapshot)
                check(index.hasVectors) { "no vectors: ${index.warning}" }
                println("Embedded with ${e.model} in %.0f s".format((System.nanoTime() - started) / 1e9))
                SearchEval.run(questions, index, snapshot)
            }

        println("\n%-13s %4s %4s  question".format("kind", "text", "hyb"))
        val both = plain.results.zip(hybrid?.results ?: plain.results)
        for ((a, b) in both) {
            val cells =
                if (a.expected.isEmpty()) {
                    listOf("${a.found.size}", "${b.found.size}")
                } else {
                    listOf(a.firstRank?.toString() ?: "-", b.firstRank?.toString() ?: "-")
                }
            val mark =
                when {
                    a.passed == b.passed && a.firstRank == b.firstRank -> ""
                    b.passed && !a.passed -> "  BETTER"
                    a.passed && !b.passed -> "  WORSE"
                    reciprocal(b.firstRank) > reciprocal(a.firstRank) -> "  better"
                    else -> "  worse"
                }
            println("%-13s %4s %4s  %s%s".format(a.kind, cells[0], cells[1], a.question, mark))
        }

        println("\n" + totals("full text", plain))
        if (hybrid != null) {
            println(totals("hybrid", hybrid))
            val scored = both.filter { it.first.expected.isNotEmpty() }
            val deltas = scored.map { (a, b) -> reciprocal(b.firstRank) - reciprocal(a.firstRank) }
            val random = Random(1)
            val boot =
                List(10_000) { List(deltas.size) { deltas[random.nextInt(deltas.size)] }.average() }.sorted()
            println(
                "MRR delta %+.3f, 95%% bootstrap interval [%+.3f, %+.3f]; better %d, worse %d, same %d".format(
                    deltas.average(),
                    boot[250],
                    boot[9750],
                    deltas.count { it > 0 },
                    deltas.count { it < 0 },
                    deltas.count { it == 0.0 },
                ),
            )
        }
        if (untouched) assertEquals(false, vault.resolve(".chiro").exists(), "something wrote into the vault")
    }

    private fun reciprocal(rank: Int?) = rank?.let { 1.0 / it } ?: 0.0

    private fun totals(
        name: String,
        report: EvalReport,
    ): String {
        val kinds = report.byKind().entries.joinToString(" ") { (kind, s) -> "$kind ${s.first}/${s.second}" }
        return "%-9s %d/%d passed, MRR %.3f | %s".format(name, report.passed, report.results.size, report.mrr, kinds)
    }
}
