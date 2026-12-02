package chiro.core.init

import org.snakeyaml.engine.v2.api.Load
import org.snakeyaml.engine.v2.api.LoadSettings

data class SchemeFolder(
    val number: String,
    val name: String,
    val tier: String? = null,
    val about: String? = null,
    val ids: String? = null,
) {
    val dir get() = "$number $name"
}

data class SchemeArea(
    val folder: SchemeFolder,
    val categories: List<SchemeFolder>,
)

data class SchemeRule(
    val name: String,
    val match: Map<String, Any?>,
    val tier: String?,
    val holdYears: Int?,
)

/** docs/vault-format/starter-scheme.yaml, read in one language. */
data class StarterScheme(
    val areas: List<SchemeArea>,
    val rules: List<SchemeRule>,
    val languages: List<String>,
) {
    companion object {
        private const val RESOURCE = "/chiro/starter-scheme.yaml"

        /** The scheme bundled with chiro. */
        fun bundled(lang: String): StarterScheme {
            val text =
                StarterScheme::class.java.getResource(RESOURCE)?.readText()
                    ?: error("starter scheme missing from the classpath ($RESOURCE)")
            return parse(text, lang)
        }

        @Suppress("UNCHECKED_CAST")
        fun parse(
            yaml: String,
            lang: String,
        ): StarterScheme {
            val root = Load(LoadSettings.builder().build()).loadFromString(yaml) as Map<String, Any?>
            val languages = (root["languages"] as? List<*>)?.map { it.toString() } ?: emptyList()
            require(lang in languages) { "the starter scheme has no \"$lang\"; it has $languages" }

            fun text(value: Any?): String? =
                when (value) {
                    null -> null
                    is Map<*, *> -> value[lang]?.toString()
                    else -> value.toString()
                }

            fun folder(map: Map<String, Any?>) =
                SchemeFolder(
                    number = map["number"].toString(),
                    name = text(map["name"]) ?: error("folder ${map["number"]} has no name"),
                    tier = map["tier"] as String?,
                    about = text(map["about"]),
                    ids = text(map["ids"]),
                )

            val areas =
                (root["areas"] as List<Map<String, Any?>>).map { area ->
                    SchemeArea(folder(area), (area["categories"] as List<Map<String, Any?>>).map { folder(it) })
                }

            // One match for every language, or one per language: `{ de: { tags: … }, en: { tags: … } }`.
            fun match(value: Any?): Map<String, Any?> {
                val match = value as Map<String, Any?>
                if (match.isEmpty() || !match.keys.all { it in languages }) return match
                return match[lang] as? Map<String, Any?> ?: error("a starter rule's match has no \"$lang\"")
            }
            val rules =
                (root["rules"] as? List<Map<String, Any?>> ?: emptyList()).map {
                    SchemeRule(
                        name = text(it["name"]) ?: "rule",
                        match = match(it["match"]),
                        tier = it["tier"] as String?,
                        holdYears = (it["hold_years"] as? Number)?.toInt(),
                    )
                }
            return StarterScheme(areas, rules, languages)
        }
    }
}
