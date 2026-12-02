package chiro.core.mirror

/**
 * The names sync tools give a file's second version when two devices changed it at once: a conflict
 * copy. chiro never imports one as a new document; in a mirror that writes back, one of a
 * notes file or a Markdown document becomes a conflict plan, and any other is set aside in `Changed/`.
 */
object ConflictNames {
    /** A conflict copy: the name of the file it is a copy of, and which tool's pattern it has. */
    data class Copy(
        val original: String,
        val tool: String,
    )

    private val IGNORE = setOf(RegexOption.IGNORE_CASE)

    /** The words in brackets that say "conflict copy", in English and in German. */
    private const val MARKERS = "conflicted copy|in Konflikt stehende Kopie|Konfliktkopie|Konflikt-Kopie"

    /** Each tool's pattern: group 1 the name before the marker, group 2 the extension after it. */
    private val PATTERNS: List<Pair<String, Regex>> =
        listOf(
            // name.sync-conflict-20261201-101112-ABCDEFG.ext: the date, the time and the device that changed it.
            "Syncthing" to Regex("""^(.+?)\.sync-conflict-\d{8}-\d{6}(?:-[A-Z0-9]{7})?(\.[^.]+)?$"""),
            // name (conflicted copy 2026-12-01 101112).ext, since 3.x with the user's name before the date; Dropbox:
            // name (Erika's conflicted copy 2026-12-01).ext, in German "in Konflikt stehende Kopie".
            "Nextcloud, ownCloud or Dropbox" to
                Regex("""^(.+?) \([^()]*(?:$MARKERS)[^()]*\)(\.[^.]+)?$""", IGNORE),
            // Before Nextcloud's and ownCloud's 2.5 clients: name_conflict-20261201-101112.ext.
            "Nextcloud or ownCloud" to Regex("""^(.+?)_conflict-\d{8}-\d{6}(\.[^.]+)?$"""),
            // pCloud adds "conflicted": name [conflicted].ext, name (conflicted).ext or name.conflicted.ext.
            "pCloud" to Regex("""^(.+?)(?: \[conflicted]| \(conflicted\)|\.conflicted)(\.[^.]+)?$""", IGNORE),
            // name.Conflict.ext, and name.Conflict.Conflict.ext after another.
            "Resilio Sync" to Regex("""^(.+?)(?:\.Conflict)+(\.[^.]+)?$"""),
        )

    /** What [name] is a conflict copy of; null when it is none. */
    fun of(name: String): Copy? {
        for ((tool, pattern) in PATTERNS) {
            val match = pattern.matchEntire(name) ?: continue
            val original = match.groupValues[1] + match.groupValues[2]
            if (original.isBlank() || original == name) continue
            return Copy(original, tool)
        }
        return null
    }
}
