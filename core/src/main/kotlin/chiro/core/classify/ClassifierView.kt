package chiro.core.classify

import chiro.core.vault.Location

/**
 * What the cloud classifier sees of the vault : every
 * area, category and ID folder outside the folders whose tier denies cloud clients everything
 * (Sealed), with a few example file names per ID folder, so it learns where things go. A sealed
 * area or category appears by its name only, marked sealed: no ID folders, no file names.
 */
class ClassifierView(
    folders: Collection<String>,
    /** Whether a folder's tier, inherited from above, denies cloud clients everything. */
    sealed: (String) -> Boolean,
    /** ID folder → file names it holds, best first; those beyond [perId] are not shown. */
    examples: Map<String, List<String>>,
    private val perId: Int = PER_ID,
) {
    private val areas: List<String>
    private val categories: List<String>

    /** ID code ("11.02") → its vault path, for every ID outside sealed folders. */
    val ids: Map<String, String>

    /** Code of a sealed area ("40-49") or category ("43") → its path: only its name is shown. */
    val sealedFolders: Map<String, String>

    /** Code of a visible category ("12") → its path. */
    val visibleCategories: Map<String, String>

    private val examples: Map<String, List<String>>

    init {
        val locations = folders.map { Location.of(it) }.filter { it.zone == Location.Zone.VAULT }
        areas =
            locations
                .filter { it.area != null }
                .map { it.chain[0] }
                .distinct()
                .sorted()
        categories =
            locations
                .filter { it.category != null }
                .map { it.chain[1] }
                .distinct()
                .sorted()
        val sealedAreas = areas.filter(sealed)
        val sealedCategories = categories.filter { c -> c.substringBefore('/') !in sealedAreas && sealed(c) }
        val hidden = sealedAreas + sealedCategories
        sealedFolders =
            (sealedAreas.associateBy { it.substringBefore(' ') } + sealedCategories.associateBy { code(it) })
        visibleCategories =
            categories.filter { c -> hidden.none { c == it || c.startsWith("$it/") } }.associateBy { code(it) }
        ids =
            locations
                .filter { it.id != null }
                .map { it.chain[2] }
                .distinct()
                .filter { id -> hidden.none { id.startsWith("$it/") } && !sealed(id) }
                .associateBy { code(it) }
        this.examples = examples.filterKeys { it in ids.values }
    }

    /** File names shown as examples. */
    val exampleCount: Int get() = ids.values.sumOf { examples[it].orEmpty().take(perId).size }

    /** Folder names shown: every area, every category outside a sealed area, every visible ID. */
    val folderCount: Int
        get() = render { it }.lines().count { it.isNotBlank() && !it.trimStart().startsWith("- ") }

    /** The archive as the model reads it, every name passed through [redact]. */
    fun render(redact: (String) -> String): String =
        buildString {
            for (area in areas) {
                val areaCode = area.substringBefore(' ')
                if (sealedFolders[areaCode] == area) {
                    appendLine("${redact(area)} (sealed)")
                    continue
                }
                appendLine(redact(area))
                for (category in categories.filter { it.startsWith("$area/") }) {
                    val name = category.substringAfter('/')
                    if (sealedFolders[code(category)] == category) {
                        appendLine("  ${redact(name)} (sealed)")
                        continue
                    }
                    appendLine("  ${redact(name)}")
                    for (id in ids.values.filter { it.startsWith("$category/") }.sorted()) {
                        appendLine("    ${redact(id.substringAfterLast('/'))}")
                        examples[id].orEmpty().take(perId).forEach { appendLine("        - ${redact(it)}") }
                    }
                }
            }
        }.trimEnd()

    companion object {
        /** Example file names shown per ID folder. */
        const val PER_ID = 20

        /** "10-19 X/12 Y" → "12"; "10-19 X/12 Y/12.03 Z" → "12.03". */
        fun code(path: String): String = path.substringAfterLast('/').substringBefore(' ')
    }
}
