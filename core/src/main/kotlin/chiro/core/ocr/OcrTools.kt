package chiro.core.ocr

import java.awt.Color
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.TimeUnit
import javax.imageio.ImageIO
import kotlin.io.path.deleteIfExists
import kotlin.io.path.readText
import kotlin.math.ceil
import kotlin.math.max

class OcrException(
    message: String,
    /** The OCR program's exit code, when it ran to its end and failed; null for a timeout or a missing tool. */
    val exit: Int? = null,
) : Exception(message)

/**
 * The OCR programs: OCRmyPDF for scans, Tesseract for images, in the
 * [languages] given. They run at low priority (`nice`), [jobs] pages at a time, with Tesseract on
 * one thread per page, and are stopped after [timeout] or when the calling thread is interrupted.
 */
class OcrTools(
    val languages: String = DEFAULT_LANGUAGES,
    val jobs: Int = 1,
    private val timeout: Duration = Duration.ofMinutes(30),
    private val ocrmypdf: String = "ocrmypdf",
    private val tesseract: String = "tesseract",
) {
    private class Probe(
        val problem: String?,
        val version: String,
        val rotate: Boolean,
    )

    private val probe: Probe by lazy { probe() }

    /** Why OCR cannot run here, or null when it can. Checked once, on first use. */
    val problem: String? get() = probe.problem
    val available: Boolean get() = probe.problem == null

    /** For logs: "OCRmyPDF 16.10.0, Tesseract 5.5.1, deu+eng". */
    val version: String get() = probe.version

    /**
     * Writes [input]'s OCR'd PDF/A to [output] and the text it found to [sidecar]. Pages that
     * have text already are left alone; chiro only sends scans without any. Throws [OcrException]
     * with the exit code when OCRmyPDF fails; [sidecar] may hold the text even then, since
     * OCRmyPDF writes it before it optimizes and checks the PDF (a damaged JPEG in the scan fails
     * there), but [output] is never to be used.
     */
    fun pdf(
        input: Path,
        output: Path,
        sidecar: Path,
    ) {
        val result =
            run(
                listOf(ocrmypdf, "--language", languages, "--output-type", "pdfa", "--skip-text") +
                    (if (probe.rotate) listOf("--rotate-pages") else emptyList()) +
                    listOf("--jobs", jobs.toString(), "--sidecar", sidecar.toString(), "--quiet") +
                    listOf(input.toString(), output.toString()),
            )
        when (result.exit) {
            0 -> Unit
            // The PDF/A conversion failed, but the output is a valid PDF with its text layer.
            PDFA_FAILED -> Unit
            ENCRYPTED -> throw OcrException("${input.fileName} is encrypted", result.exit)
            else -> throw OcrException("ocrmypdf exited with ${result.exit}: ${tail(result.err)}", result.exit)
        }
    }

    /** The text Tesseract reads in the image [input]; a small image is enlarged first. */
    fun image(input: Path): String {
        val enlarged = enlarged(input)
        try {
            val result = run(listOf(tesseract, (enlarged ?: input).toString(), "stdout", "-l", languages))
            if (result.exit != 0) throw OcrException("tesseract exited with ${result.exit}: ${tail(result.err)}")
            return result.out
        } finally {
            enlarged?.deleteIfExists()
        }
    }

    /**
     * Tesseract misses small print: a receipt photographed at 780 pixels gave it two words, the
     * same photo at twice the size every line. An image shorter than [MIN_LONG_SIDE] on its long
     * side goes to Tesseract enlarged, as a PNG; null when it is large enough, or when Java cannot
     * read it (WebP), and Tesseract gets the file as it is.
     */
    private fun enlarged(input: Path): Path? {
        val image = runCatching { ImageIO.read(input.toFile()) }.getOrNull() ?: return null
        val long = max(image.width, image.height)
        if (long >= MIN_LONG_SIDE) return null
        val factor = ceil(MIN_LONG_SIDE.toDouble() / long).toInt().coerceAtMost(MAX_ENLARGE)
        val scaled = BufferedImage(image.width * factor, image.height * factor, BufferedImage.TYPE_INT_RGB)
        scaled.createGraphics().apply {
            color = Color.WHITE
            fillRect(0, 0, scaled.width, scaled.height)
            setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC)
            drawImage(image, 0, 0, scaled.width, scaled.height, null)
            dispose()
        }
        return Files.createTempFile("chiro-ocr", ".png").also { ImageIO.write(scaled, "png", it.toFile()) }
    }

    private class Result(
        val exit: Int,
        val out: String,
        val err: String,
    )

    private fun run(
        command: List<String>,
        limit: Duration = timeout,
    ): Result {
        val out = Files.createTempFile("chiro-ocr", ".out")
        val err = Files.createTempFile("chiro-ocr", ".err")
        try {
            val process =
                ProcessBuilder((NICE?.let { listOf(it, "-n", "10") } ?: emptyList()) + command)
                    .redirectInput(ProcessBuilder.Redirect.from(NULL_FILE))
                    .redirectOutput(out.toFile())
                    .redirectError(err.toFile())
                    .apply {
                        // One thread per Tesseract run: parallelism comes from --jobs, never more than asked for.
                        environment().putIfAbsent("OMP_THREAD_LIMIT", "1")
                    }.start()
            try {
                if (!process.waitFor(limit.toMillis(), TimeUnit.MILLISECONDS)) {
                    stop(process)
                    throw OcrException("${command.first()} took longer than ${limit.toMinutes()} minutes")
                }
            } catch (e: InterruptedException) {
                stop(process)
                throw e
            }
            return Result(process.exitValue(), out.readText(), err.readText())
        } finally {
            out.deleteIfExists()
            err.deleteIfExists()
        }
    }

    private fun tail(text: String) = text.trim().takeLast(400)

    private fun stop(process: Process) {
        process.descendants().forEach { it.destroyForcibly() }
        process.destroyForcibly()
    }

    private fun probe(): Probe {
        fun version(command: String): String? =
            try {
                run(listOf(command, "--version"), Duration.ofSeconds(30))
                    .takeIf { it.exit == 0 }
                    ?.let { (it.out + it.err).lineSequence().firstOrNull { line -> line.isNotBlank() }?.trim() }
            } catch (e: IOException) {
                null
            }
        val ocrVersion =
            version(ocrmypdf)
                ?: return Probe("OCRmyPDF is not installed ($ocrmypdf is not on the PATH)", "none", false)
        val tesseractVersion =
            version(tesseract)
                ?: return Probe("Tesseract is not installed ($tesseract is not on the PATH)", "none", false)
        val installed =
            try {
                run(listOf(tesseract, "--list-langs"), Duration.ofSeconds(30))
                    .let { it.out + "\n" + it.err }
                    .lines()
                    .map { it.trim() }
                    .toSet()
            } catch (e: IOException) {
                emptySet()
            }
        val missing = languages.split('+').filter { it !in installed }
        val described =
            "OCRmyPDF ${ocrVersion.removePrefix("ocrmypdf").trim()}, " +
                "Tesseract ${tesseractVersion.removePrefix("tesseract").trim()}, $languages"
        return Probe(
            missing.takeIf { it.isNotEmpty() }?.let { "Tesseract has no data for ${it.joinToString()}" },
            described,
            rotate = "osd" in installed,
        )
    }

    companion object {
        const val DEFAULT_LANGUAGES = "deu+eng"

        /** Images smaller than this on their long side are enlarged for Tesseract, at most [MAX_ENLARGE] times. */
        private const val MIN_LONG_SIDE = 1500
        private const val MAX_ENLARGE = 4

        /** OCRmyPDF's exit codes that are not plain failures. */
        private const val ENCRYPTED = 8
        private const val PDFA_FAILED = 10

        private val NICE = listOf("/usr/bin/nice", "/bin/nice").firstOrNull { Files.isExecutable(Path.of(it)) }
        private val NULL_FILE =
            java.io.File(if (System.getProperty("os.name").startsWith("Windows")) "NUL" else "/dev/null")

        private val OFF = setOf("off", "false", "no", "0")

        /**
         * The tools as the environment configures them: `CHIRO_OCR=off` turns OCR off (null),
         * `CHIRO_OCR_LANGUAGES` (default deu+eng) and `CHIRO_OCR_JOBS` (pages at a time, default 1).
         */
        fun fromEnvironment(env: Map<String, String> = System.getenv()): OcrTools? =
            if (env["CHIRO_OCR"]?.trim()?.lowercase() in OFF) {
                null
            } else {
                OcrTools(
                    languages = env["CHIRO_OCR_LANGUAGES"]?.trim()?.ifBlank { null } ?: DEFAULT_LANGUAGES,
                    jobs = env["CHIRO_OCR_JOBS"]?.trim()?.toIntOrNull()?.coerceAtLeast(1) ?: 1,
                )
            }
    }
}
