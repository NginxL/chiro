package chiro.core.pii

import chiro.core.gateway.DocumentText
import chiro.core.vault.Document
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import kotlin.io.path.readText
import kotlin.io.path.writeText

/**
 * Per document, a cheap key of what a background worker's last finished check of it covered
 * (`.chiro/<worker>/checked/<id>`): the file's `sha256` from its notes, its notes
 * body, and whatever else the worker's answer depends on. While the key is the same the worker skips
 * the document without opening its file. A cache: without it the next pass reads everything once.
 */
class CheckedKeys(
    private val dir: Path,
) {
    fun matches(
        id: String,
        key: String?,
    ): Boolean = key != null && runCatching { dir.resolve(id).readText() }.getOrNull() == key

    fun put(
        id: String,
        key: String?,
    ) {
        if (key == null) return
        Files.createDirectories(dir)
        val file = dir.resolve(id)
        val tmp = dir.resolve(".$id.tmp")
        tmp.writeText(key)
        Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
    }

    companion object {
        /**
         * The key of [d] and [parts], or null when [d] has no `sha256` in its notes (a Markdown
         * document): such a document is always read, which costs little.
         */
        fun key(
            text: DocumentText,
            d: Document,
            vararg parts: String,
        ): String? {
            val sha = d.meta.sha256 ?: return null
            val notes = runCatching { text.notesBody(d) }.getOrDefault("")
            return PiiStore.sha256((listOf(sha, PiiStore.sha256(notes)) + parts).joinToString("\n"))
        }
    }
}
