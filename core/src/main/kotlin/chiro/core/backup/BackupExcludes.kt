package chiro.core.backup

import chiro.core.vault.CacheDir
import chiro.core.vault.Location
import chiro.core.vault.VaultSnapshot
import java.nio.file.Files
import java.nio.file.Path

/**
 * What a backup leaves out, compiled into restic's exclude file
 * before every run: chiro's cache `.chiro/`, every folder whose folder note, or an ancestor's,
 * says `backup: exclude`, and the patterns of `01 Chiro/backup.ignore` (gitignore syntax).
 */
data class BackupExcludes(
    /** Vault-relative folders left out by a folder note, topmost only. */
    val folders: List<String>,
    /** The lines of `backup.ignore` that count, as written there. */
    val patterns: List<String>,
    /** Documents (with their notes files) the folders leave out; the patterns' are not counted. */
    val documents: Int,
    /** restic's exclude file, one pattern per line, for the vault at the path restic is given. */
    val lines: List<String>,
) {
    companion object {
        /** The patterns file in `00-09 System/01 Chiro`. */
        const val IGNORE_FILE = "backup.ignore"

        fun of(
            snapshot: VaultSnapshot,
            root: Path = snapshot.root,
        ): BackupExcludes {
            val base =
                root
                    .toAbsolutePath()
                    .normalize()
                    .toString()
                    .trimEnd('/')
            // Exclude wins: below an excluded folder, `backup: include` takes nothing back.
            val folders =
                snapshot.folderNotes.values
                    .filter { it.backupExcluded }
                    .map { it.folder }
                    .sorted()
                    .fold(mutableListOf<String>()) { kept, folder ->
                        if (kept.none { folder == it || folder.startsWith("$it/") }) kept += folder
                        kept
                    }
            val documents =
                snapshot.documents.count { doc ->
                    doc.location.zone == Location.Zone.VAULT && folders.any { doc.path.startsWith("$it/") }
                }
            val ignore =
                snapshot.systemFiles
                    .firstOrNull { it.substringAfterLast('/') == IGNORE_FILE }
                    ?.let { snapshot.root.resolve(it) }
                    ?.takeIf { Files.isRegularFile(it) }
                    ?.let { runCatching { Files.readAllLines(it) }.getOrNull() }
                    .orEmpty()
            val patterns = ignore.map { it.trimEnd() }.filter { it.isNotBlank() && !it.startsWith("#") }
            val lines =
                listOf("$base/${CacheDir.NAME}".let(::escape)) +
                    folders.map { escape("$base/$it") } +
                    patterns.mapNotNull { gitignore(it, base) }
            return BackupExcludes(folders, patterns, documents, lines)
        }

        /**
         * One `backup.ignore` line as a restic pattern: a leading `/` or a `/` inside anchors it at
         * the vault's root, as in git; without, it matches at any depth; `!` takes back what an
         * earlier line left out; a trailing `/` is dropped (restic cannot tell folders apart).
         */
        internal fun gitignore(
            line: String,
            base: String,
        ): String? {
            var pattern = line.trimEnd()
            // `\#` and `\!` stay as they are: restic reads them as a literal # and !, as git does.
            val negated = line.startsWith("!")
            if (negated) pattern = pattern.substring(1)
            pattern = pattern.trimEnd('/')
            if (pattern.isEmpty()) return null
            val anchored = pattern.startsWith("/") || pattern.contains('/')
            val body =
                if (anchored) {
                    "${escape(
                        base,
                    )}/${pattern.trimStart('/').replace("$", "$$")}"
                } else {
                    pattern.replace("$", "$$")
                }
            return (if (negated) "!" else "") + body
        }

        /** A path as a restic pattern that matches only itself: wildcards and `$` taken literally. */
        internal fun escape(path: String): String =
            buildString {
                for (c in path) {
                    when (c) {
                        '*', '?', '[', ']', '\\' -> append('\\').append(c)
                        '$' -> append("$$")
                        else -> append(c)
                    }
                }
            }
    }
}
