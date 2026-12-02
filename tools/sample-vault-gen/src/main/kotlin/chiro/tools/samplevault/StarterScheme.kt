package chiro.tools.samplevault

import org.snakeyaml.engine.v2.api.Load
import org.snakeyaml.engine.v2.api.LoadSettings
import java.nio.file.Path
import kotlin.io.path.readText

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

/** The starter scheme (docs/vault-format/starter-scheme.yaml) in one language. */
class StarterScheme(
    val areas: List<Area>,
) {
    /** Vault-relative path of a category, e.g. "11" -> "10-19 Finanzen/11 Bank & Depot". */
    fun categoryPath(category: String): String {
        val area = areas.first { it.folder.number.take(1) == category.take(1) }
        val folder =
            area.categories.firstOrNull { it.number == category }
                ?: error("Category $category is not in the starter scheme")
        return "${area.folder.dir}/${folder.dir}"
    }

    fun idPath(id: String): String = "${categoryPath(id.substringBefore('.'))}/$id"

    companion object {
        @Suppress("UNCHECKED_CAST")
        fun load(
            path: Path,
            lang: String = "de",
        ): StarterScheme {
            val root = Load(LoadSettings.builder().build()).loadFromString(path.readText()) as Map<String, Any?>

            fun text(value: Any?): String? =
                when (value) {
                    null -> null
                    is Map<*, *> -> value[lang] as String
                    else -> value.toString()
                }

            fun folder(map: Map<String, Any?>) =
                Folder(map["number"] as String, text(map["name"])!!, map["tier"] as String?, text(map["about"]))

            val areas =
                (root["areas"] as List<Map<String, Any?>>).map { area ->
                    Area(folder(area), (area["categories"] as List<Map<String, Any?>>).map { folder(it) })
                }
            return StarterScheme(areas)
        }
    }
}
