package chiro.tools.samplevault

import chiro.core.init.SchemeFolder
import chiro.core.init.SchemeRule
import java.nio.file.Path
import kotlin.io.path.readText
import chiro.core.init.StarterScheme as Scheme

data class Folder(
    val number: String,
    val name: String,
    val tier: String?,
    val about: String?,
) {
    val dir get() = "$number $name"
}

data class Area(
    val folder: Folder,
    val categories: List<Folder>,
)

/** The starter scheme (docs/vault-format/starter-scheme.yaml) in one language, for the sample owner's answers. */
class StarterScheme(
    val areas: List<Area>,
    val rules: List<SchemeRule>,
) {
    /** Vault-relative path of a category, e.g. "11" -> "10-19 Finanzen/11 Bank & Depot". */
    fun categoryPath(category: String): String {
        val area = areas.first { it.folder.number.take(1) == category.take(1) }
        val folder =
            area.categories.firstOrNull { it.number == category }
                ?: error("Category $category is not in the starter scheme for the sample's answers")
        return "${area.folder.dir}/${folder.dir}"
    }

    fun idPath(id: String): String = "${categoryPath(id.substringBefore('.'))}/$id"

    companion object {
        /**
         * The sample owner: private papers, a job, and web development on the side as a small
         * business without VAT (Kleinunternehmer), in Germany.
         */
        val ANSWERS =
            mapOf(
                "use" to listOf("private", "employee", "business"),
                "form" to "small",
                "staff" to false,
                "country" to "de",
            )

        fun load(
            path: Path,
            lang: String = "de",
            answers: Map<String, Any?> = ANSWERS,
        ): StarterScheme {
            val scheme = Scheme.parse(path.readText(), lang, answers)

            fun folder(f: SchemeFolder) = Folder(f.number, f.name, f.tier, f.about)
            return StarterScheme(
                scheme.areas.map { a -> Area(folder(a.folder), a.categories.map { folder(it) }) },
                scheme.rules,
            )
        }
    }
}
