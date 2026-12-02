package chiro.core.search

import chiro.core.vault.VaultScanner
import org.junit.jupiter.api.Assumptions.assumeTrue
import java.nio.file.Path
import kotlin.io.path.createTempDirectory
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Measures embedding models on the search eval against a real Ollama. Runs only with
 * `CHIRO_OLLAMA_URL` set, for example through `ssh -N -L 127.0.0.1:11435:127.0.0.1:11434 <server>`
 *
 *   CHIRO_OLLAMA_URL=http://127.0.0.1:11435 ./gradlew :core:test --tests '*SemanticSearchEvalTest*'
 *
 * `CHIRO_EVAL_MODELS` picks the models (comma-separated). Prints, per model: the eval at several
 * similarity thresholds, the cosine of the first expected document per question against the
 * best match for the question with no answer, embedding time, and whether a rebuild from
 * scratch gives identical results.
 */
class SemanticSearchEvalTest {
    private val sample = Path.of(System.getProperty("chiro.sampleVault") ?: "../sample-vault")
    private val questions = Path.of(System.getProperty("chiro.searchQuestions") ?: "../evals/search-questions.yaml")
    private val vault: Path =
        createTempDirectory("chiro-semantic-eval").resolve("vault").also {
            sample.toFile().copyRecursively(it.toFile())
            it.resolve(".chiro").toFile().deleteRecursively()
        }

    @AfterTest
    fun cleanUp() {
        vault.parent.toFile().deleteRecursively()
    }

    @Test
    fun `search eval per embedding model`() {
        val url = System.getenv("CHIRO_OLLAMA_URL")
        assumeTrue(!url.isNullOrBlank(), "needs CHIRO_OLLAMA_URL")
        val models =
            (System.getenv("CHIRO_EVAL_MODELS") ?: "bge-m3,qwen3-embedding:0.6b,embeddinggemma")
                .split(',')
                .map { it.trim() }
        val snapshot = VaultScanner(vault).scan()
        val keyOf =
            snapshot.documents
                .mapNotNull { d ->
                    d.meta.id?.let { it to d.meta.raw["sample"].toString() }
                }.toMap()

        val plain = SearchIndex(vault).also { it.rebuild(snapshot) }
        println(summary("full text", SearchEval.run(questions, plain, snapshot)))

        for (model in models) {
            vault.resolve(".chiro").toFile().deleteRecursively()
            val index = SearchIndex(vault, OllamaEmbedder(url, model))
            var started = System.nanoTime()
            index.rebuild(snapshot)
            val seconds = (System.nanoTime() - started) / 1e9
            check(index.hasVectors) { "no vectors from $model: ${index.warning}" }
            println("\n== $model: embedded in %.0f s".format(seconds))

            // Where the right answer lies, by cosine, against the best match for "no answer".
            val calibration = SearchIndex(vault, OllamaEmbedder(url, model, minSimilarity = -1f))
            val report = SearchEval.run(questions, plain, snapshot)
            val expectedCos =
                report.results.filter { it.expected.isNotEmpty() }.mapNotNull { r ->
                    calibration.similar(r.question, 60).firstOrNull { keyOf[it.key] == r.expected.first() }?.score
                }
            val negativeCos =
                report.results.filter { it.kind == "negative" }.mapNotNull { r ->
                    calibration.similar(r.question, 1).firstOrNull()?.score
                }
            println(
                "  cosine of the expected document: min %.3f, median %.3f; best match for no answer: %s".format(
                    expectedCos.minOrNull() ?: 0f,
                    expectedCos.sorted().getOrElse(expectedCos.size / 2) { 0f },
                    negativeCos.joinToString { "%.3f".format(it) },
                ),
            )

            for (threshold in listOf(0.3f, 0.4f, 0.5f, 0.6f, 0.7f)) {
                val tuned = SearchIndex(vault, OllamaEmbedder(url, model, minSimilarity = threshold))
                started = System.nanoTime()
                val result = SearchEval.run(questions, tuned, snapshot)
                val perQuery = (System.nanoTime() - started) / 1e6 / result.results.size
                println("  threshold %.1f: %s, %.0f ms per query".format(threshold, summary("", result), perQuery))
            }

            // Rebuilt from scratch: delete .chiro, rebuild, embed again: the same answers.
            val gate = SearchIndex(vault, OllamaEmbedder(url, model))
            val before = SearchEval.run(questions, gate, snapshot).results.map { it.found }
            vault.resolve(".chiro").toFile().deleteRecursively()
            gate.rebuild(snapshot)
            val identical = before == SearchEval.run(questions, gate, snapshot).results.map { it.found }
            if (!identical) gateFailures += model
            println("  rebuild: " + if (identical) "identical after a rebuild from scratch" else "DIFFERENT")
        }
        // Measure every model first, then fail on a rebuild that differs.
        assertEquals(emptyList(), gateFailures, "a rebuild gives other answers with these models")
    }

    private val gateFailures = mutableListOf<String>()

    private fun summary(
        name: String,
        report: EvalReport,
    ): String {
        val kinds = report.byKind().entries.joinToString(" ") { (kind, s) -> "$kind ${s.first}/${s.second}" }
        val fails = report.results.filterNot { it.passed }.joinToString("; ") { "[${it.kind}] ${it.question}" }
        return "$name ${report.passed}/${report.results.size}, MRR %.2f | $kinds | fails: $fails"
            .format(
                report.mrr,
            ).trim()
    }
}
