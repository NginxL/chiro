package chiro.core.text

import org.junit.jupiter.api.Assumptions.assumeTrue
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.extension
import kotlin.io.path.isRegularFile
import kotlin.test.Test

/**
 * False positives of the hidden-text check on a folder of real PDFs, read only.
 * Runs only when asked; prints counts, never names or text (CLAUDE.md):
 *
 *   CHIRO_HIDDEN_SCAN=/path/to/folder ./gradlew :core:test --tests '*HiddenTextMeasureTest*'
 */
class HiddenTextMeasureTest {
    @Test
    fun `hidden text check over a folder of PDFs`() {
        val folder = System.getenv("CHIRO_HIDDEN_SCAN")
        assumeTrue(!folder.isNullOrBlank())
        val root = Path.of(folder!!)
        val pdfs =
            Files.walk(root).use { paths ->
                paths
                    .filter { it.isRegularFile() && it.extension.equals("pdf", ignoreCase = true) }
                    .filter { path -> root.relativize(path).none { it.toString().startsWith(".") } }
                    .toList()
            }
        var unreadable = 0
        val flagged = sortedMapOf<String, Int>()
        val kinds = sortedMapOf<String, Int>()
        val rows = mutableListOf<String>()
        var slowest = 0L
        val started = System.nanoTime()
        for (pdf in pdfs) {
            val t = System.nanoTime()
            val inspection = PdfInspector.inspect(pdf)
            val ms = (System.nanoTime() - t) / 1_000_000
            slowest = maxOf(slowest, ms)
            if (inspection == null) {
                unreadable++
                continue
            }
            inspection.flags.forEach { flagged.merge(it, 1, Int::plus) }
            inspection.hidden.keys.forEach { kinds.merge(it.name, 1, Int::plus) }
            if (inspection.hiddenCharacters > 0 || inspection.flags.isNotEmpty()) {
                rows +=
                    "  #${rows.size + 1}: ${inspection.hidden} on ${inspection.hiddenPages.size} page(s), " +
                    "flags ${inspection.flags}, js ${inspection.javascript}, metadata ${inspection.metadataInstructions}"
            }
        }
        val seconds = (System.nanoTime() - started) / 1e9
        println("PDFs: ${pdfs.size}, unreadable: $unreadable, in %.1f s (slowest %d ms)".format(seconds, slowest))
        println("Flagged: $flagged")
        println("PDFs with hidden glyphs, by kind: $kinds")
        rows.forEach { println(it) }
    }
}
