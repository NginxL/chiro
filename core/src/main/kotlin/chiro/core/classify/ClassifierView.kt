package chiro.core.classify

import chiro.core.intake.Suggester
import chiro.core.vault.Document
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
    /** The lists the classifier answers a document's type, tags and correspondent from; empty lists ask for none. */
    val vocabulary: Vocabulary = Vocabulary.NONE,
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

/**
 * The closed lists the classifier answers from besides folders: document types, tags and
 * correspondents, each taken only from documents it may know of, outside Sealed. What the
 * [Redactor] would change is neither sent nor accepted; the classifier drops it before a call.
 */
data class Vocabulary(
    /** The types chiro's rules know, then the vault's own, most used first. */
    val types: List<String>,
    /** The vault's tags, most used first, at most [MAX_TAGS]. */
    val tags: List<String>,
    /** The vault's correspondents, most used first, at most [MAX_CORRESPONDENTS]. */
    val correspondents: List<String>,
) {
    /** Only what [redact] leaves as it is: a tag or name holding personal data is not sent at all. */
    fun unchangedBy(redact: (String) -> String): Vocabulary =
        Vocabulary(
            types.filter { redact(it) == it },
            tags.filter { redact(it) == it },
            correspondents.filter { redact(it) == it },
        )

    companion object {
        val NONE = Vocabulary(emptyList(), emptyList(), emptyList())

        /** Tags offered, the most used: about 1,000 tokens of prompt. */
        const val MAX_TAGS = 200

        /** Correspondents offered, the most used. */
        const val MAX_CORRESPONDENTS = 200

        /** Types offered beyond the known ones. */
        const val MAX_TYPES = 100

        /** Types that say nothing about a document. */
        private val NO_TYPE = setOf("unknown")

        /** The types the rules' keywords name: always offered, whatever the vault holds. */
        val KNOWN_TYPES: List<String> = Suggester.TYPE_RULES.map { it.second }.distinct()

        /**
         * The lists from [documents], which must be only those the classifier may know of: the
         * caller leaves out every document whose tier denies cloud clients.
         */
        fun of(documents: Collection<Document>): Vocabulary {
            fun byUse(values: List<String>): List<String> =
                values
                    .map { it.trim() }
                    .filter { it.isNotEmpty() }
                    .groupingBy { it }
                    .eachCount()
                    .entries
                    .sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value }.thenBy { it.key })
                    .map { it.key }
            val vaultTypes =
                byUse(
                    documents.mapNotNull { it.meta.type },
                ).filter { it !in KNOWN_TYPES && it !in NO_TYPE }
            return Vocabulary(
                types = KNOWN_TYPES + vaultTypes.take(MAX_TYPES),
                tags = byUse(documents.flatMap { it.meta.tags }).take(MAX_TAGS),
                correspondents = byUse(documents.mapNotNull { it.meta.correspondent }).take(MAX_CORRESPONDENTS),
            )
        }
    }
}
