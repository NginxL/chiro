package chiro.core.ocr

import chiro.core.vault.CacheDir
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.concurrent.ConcurrentHashMap
import kotlin.io.path.exists
import kotlin.io.path.readText

/**
 * What each file needs for OCR, by the sha256 of its bytes, kept in `.chiro/ocr-needs.json`.
 * Whether a PDF has a text layer is known once it has been opened; the OCR page asks
 * for every filed document on every visit, and opening hundreds of PDFs behind a slow disk took
 * minutes. A cache like the rest of `.chiro/`: deleting it costs opening each PDF once more.
 */
class OcrNeeds private constructor(
    private val file: Path,
) {
    /** What a file needs; [need] null for nothing. */
    @Serializable
    data class Entry(
        val need: OcrCheck.Need? = null,
        val pages: Int = 0,
    ) {
        val job: OcrCheck.Job? get() = need?.let { OcrCheck.Job(it, pages) }
    }

    @Serializable
    private data class Stored(
        val version: Int,
        val files: Map<String, Entry> = emptyMap(),
    )

    private val entries: MutableMap<String, Entry> = load()
    private var changed = false

    private fun load(): MutableMap<String, Entry> =
        runCatching { json.decodeFromString(Stored.serializer(), file.readText()) }
            .getOrNull()
            ?.takeIf { it.version == VERSION }
            ?.files
            ?.toMutableMap()
            ?: mutableMapOf()

    /** What the file with these bytes needs; null when it has not been checked. */
    @Synchronized
    fun get(hash: String): Entry? = entries[hash]

    @Synchronized
    fun put(
        hash: String,
        job: OcrCheck.Job?,
    ) {
        val entry = Entry(job?.need, job?.pages ?: 0)
        if (entries.put(hash, entry) != entry) changed = true
    }

    /** Writes what changed, keeping only the bytes some file still has ([keep]), when given. */
    @Synchronized
    fun save(keep: Set<String>? = null) {
        if (keep != null && entries.keys.retainAll(keep)) changed = true
        if (!changed && file.exists()) return
        CacheDir.ensure(file.parent)
        val temp = Files.createTempFile(file.parent, file.fileName.toString(), ".tmp")
        Files.writeString(temp, json.encodeToString(Stored.serializer(), Stored(VERSION, entries.toSortedMap())))
        Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        changed = false
    }

    companion object {
        /** Raise it when [OcrCheck] decides differently: the cache is then read afresh. */
        const val VERSION = 1

        private val json = Json { ignoreUnknownKeys = true }
        private val open = ConcurrentHashMap<Path, OcrNeeds>()

        /** The one cache of [vault] in this process, shared by every [VaultOcr] on it. */
        fun of(vault: Path): OcrNeeds =
            open.computeIfAbsent(vault.toAbsolutePath().normalize()) { OcrNeeds(it.resolve(".chiro/ocr-needs.json")) }
    }
}
