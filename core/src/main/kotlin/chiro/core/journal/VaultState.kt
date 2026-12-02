package chiro.core.journal

import chiro.core.vault.Document
import chiro.core.vault.VaultScanner
import chiro.core.vault.VaultSnapshot
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.moveTo
import kotlin.io.path.readText
import kotlin.io.path.writeText

/** What chiro last knew about one document: enough to tell what changed since. */
@Serializable
data class DocState(
    /** `id:<ulid>`, or `path:<path>` for a document without an id yet. */
    val key: String,
    val id: String? = null,
    val path: String,
    /** "VAULT", "INBOX", "SYSTEM" or "TRASH". */
    val zone: String,
    val sha256: String? = null,
    /** Digest of the frontmatter, minus `file` and `sha256`, which move and edits change on their own. */
    val meta: String,
)

/**
 * The vault as chiro last saw it, kept in `.chiro/state.json` so changes made while chiro was
 * not running are still journalled on the next start. A cache: without it, the next scan is
 * simply the new baseline.
 */
@Serializable
data class VaultState(
    val documents: List<DocState>,
    /** Folder → digest of its folder note's frontmatter. */
    val folderNotes: Map<String, String> = emptyMap(),
    /**
     * `policies.yaml`, `mirrors.yaml` and `clients.yaml` in `00-09 System/01 …`: path → SHA-256 of
     * the file. Empty in a state saved before chiro kept them, which then journals no change.
     */
    val systemFiles: Map<String, String> = emptyMap(),
) {
    /** This state with system file [path] as it is now: chiro changed it and journalled that itself. */
    fun withSystemFile(
        path: String,
        sha256: String,
    ): VaultState = copy(systemFiles = systemFiles + (path to sha256))

    fun save(file: Path) {
        file.parent.createDirectories()
        val temp = file.resolveSibling("${file.fileName}.tmp")
        temp.writeText(json.encodeToString(serializer(), this))
        temp.moveTo(file, overwrite = true)
    }

    companion object {
        private val json = Json { ignoreUnknownKeys = true }

        fun of(snapshot: VaultSnapshot): VaultState =
            VaultState(
                documents =
                    snapshot.documents.map { d ->
                        DocState(
                            key(d),
                            d.meta.id,
                            d.path,
                            d.location.zone.name,
                            snapshot.hashes[d.path],
                            digest(
                                d.meta.raw - setOf("file", "sha256"),
                            ),
                        )
                    },
                folderNotes = snapshot.folderNotes.mapValues { (_, note) -> digest(note.raw) },
                systemFiles =
                    snapshot.systemFiles
                        .filter { isWatched(it) }
                        .mapNotNull { path ->
                            runCatching { VaultScanner.sha256(snapshot.root.resolve(path)) }.getOrNull()?.let {
                                path to
                                    it
                            }
                        }.toMap(),
            )

        /** The system files whose changes are journalled: `policy.changed`, `mirror.changed`, `client.changed`. */
        val WATCHED = listOf("policies.yaml", "mirrors.yaml", "clients.yaml")

        /** Whether [path] is one of [WATCHED], directly in `00-09 System/01 …`. */
        fun isWatched(path: String) = path.count { it == '/' } == 2 && path.substringAfterLast('/') in WATCHED

        fun load(file: Path): VaultState? =
            if (file.exists()) {
                runCatching {
                    json.decodeFromString(
                        serializer(),
                        file.readText(),
                    )
                }.getOrNull()
            } else {
                null
            }

        fun key(document: Document) = document.meta.id?.let { "id:$it" } ?: "path:${document.path}"

        private fun digest(map: Map<String, Any?>) = VaultScanner.sha256(map.toSortedMap().toString().toByteArray())
    }
}
