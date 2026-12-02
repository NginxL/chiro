package chiro.core.pii

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText

/**
 * What the detector found, kept per text in `.chiro/pii/<sha256 of the text>.json`:
 * analysed once at ingest, never per request. A text whose analysis is missing, or was
 * made by another [Analysis.version], has none.
 */
class PiiStore(
    private val dir: Path,
) {
    @Serializable
    private data class Stored(
        val version: String,
        val detections: List<Detection>,
    )

    fun get(
        text: String,
        version: String,
    ): List<Detection>? = read(text)?.takeIf { it.version == version }?.detections

    /** The stored analysis whatever made it, with its version; null when there is none. */
    fun any(text: String): Analysis? = read(text)?.let { Analysis(it.version, it.detections) }

    fun put(
        text: String,
        analysis: Analysis,
    ) {
        Files.createDirectories(dir)
        val file = file(text)
        val tmp = file.resolveSibling(".${file.fileName}.tmp")
        tmp.writeText(JSON.encodeToString(Stored.serializer(), Stored(analysis.version, analysis.detections)))
        Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
    }

    private fun read(text: String): Stored? {
        val file = file(text)
        if (!file.exists()) return null
        return runCatching { JSON.decodeFromString(Stored.serializer(), file.readText()) }.getOrNull()
    }

    private fun file(text: String): Path = dir.resolve(sha256(text) + ".json")

    companion object {
        private val JSON = Json { ignoreUnknownKeys = true }

        fun of(vault: Path): PiiStore = PiiStore(vault.resolve(".chiro").resolve("pii"))

        fun sha256(text: String): String =
            MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).joinToString("") { "%02x".format(it) }
    }
}
