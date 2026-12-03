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

/**
 * A question the setup may ask. Its answer only chooses folders, their names and the starter
 * rules; chiro keeps it nowhere.
 */
data class SchemeQuestion(
    val id: String,
    val kind: Kind,
    /** The answers it takes; empty for a yes-or-no question. */
    val options: List<String>,
    /** A set of options for [Kind.ANY], an option for [Kind.ONE], a boolean for [Kind.YES_OR_NO]. */
    val default: Any,
) {
    enum class Kind { ANY, ONE, YES_OR_NO }

    /** [given] checked against this question, in the form [default] has. */
    fun answer(given: Any?): Any =
        when (kind) {
            Kind.ANY -> {
                val values =
                    (given as? Collection<*>)?.map { it.toString() }
                        ?: throw IllegalArgumentException("\"$id\" takes a list of $options")
                values.firstOrNull { it !in options }?.let {
                    throw IllegalArgumentException("\"$id\" has no answer \"$it\"; it takes $options")
                }
                values.toSet()
            }
            Kind.ONE -> {
                val value = given as? String ?: throw IllegalArgumentException("\"$id\" takes one of $options")
                require(value in options) { "\"$id\" has no answer \"$value\"; it takes one of $options" }
                value
            }
            Kind.YES_OR_NO -> given as? Boolean ?: throw IllegalArgumentException("\"$id\" takes true or false")
        }
}

/**
 * docs/vault-format/starter-scheme.yaml, read in one language for one set of answers to its
 * questions. Areas, categories, rules and texts may have a `when`: the answers they need.
 */
data class StarterScheme(
    val areas: List<SchemeArea>,
    val rules: List<SchemeRule>,
    val languages: List<String>,
    val questions: List<SchemeQuestion> = emptyList(),
    /** Every question's answer, the defaults filled in. */
    val answers: Map<String, Any> = emptyMap(),
) {
    companion object {
        private const val RESOURCE = "/chiro/starter-scheme.yaml"

        /**
         * Every category number the bundled scheme may create, for any answers. Free, such a
         * number is kept for a later answer rather than a gap.
         */
        val categoryNumbers: Set<Int> by lazy {
            val text = StarterScheme::class.java.getResource(RESOURCE)?.readText() ?: return@lazy emptySet()

            @Suppress("UNCHECKED_CAST")
            val root = Load(LoadSettings.builder().build()).loadFromString(text) as Map<String, Any?>
            (root["areas"] as? List<Map<String, Any?>>)
                .orEmpty()
                .flatMap { area -> (area["categories"] as? List<Map<String, Any?>>).orEmpty() }
                .mapNotNull { it["number"]?.toString()?.toIntOrNull() }
                .toSet()
        }

        /** The scheme bundled with chiro, for [answers] (a question left out takes its default). */
        fun bundled(
            lang: String,
            answers: Map<String, Any?> = emptyMap(),
        ): StarterScheme {
            val text =
                StarterScheme::class.java.getResource(RESOURCE)?.readText()
                    ?: error("starter scheme missing from the classpath ($RESOURCE)")
            return parse(text, lang, answers)
        }

        /**
         * Reads [yaml] in [lang] for [answers]. A wrong answer is an [IllegalArgumentException];
         * a fault of the scheme itself (an unknown question in a `when`, a number used twice, a
         * text missing in [lang]) is an [IllegalStateException].
         */
        @Suppress("UNCHECKED_CAST")
        fun parse(
            yaml: String,
            lang: String,
            answers: Map<String, Any?> = emptyMap(),
        ): StarterScheme {
            val root = Load(LoadSettings.builder().build()).loadFromString(yaml) as Map<String, Any?>
            val languages = (root["languages"] as? List<*>)?.map { it.toString() } ?: emptyList()
            require(lang in languages) { "the starter scheme has no \"$lang\"; it has $languages" }

            val questions = questions(root["questions"] as Map<String, Any?>?)
            val byId = questions.associateBy { it.id }
            answers.keys.firstOrNull { it !in byId }?.let {
                throw IllegalArgumentException("the starter scheme asks no \"$it\"; it asks ${byId.keys}")
            }
            val given = questions.associate { q -> q.id to (answers[q.id]?.let { q.answer(it) } ?: q.default) }
            val holds = Conditions(byId, given)

            /** One text in [lang]: `{de, en}`, a plain string for every language, or alternatives. */
            fun text(value: Any?): String? =
                when (value) {
                    null -> null
                    is List<*> -> {
                        val chosen =
                            value.firstOrNull { alternative ->
                                val map = alternative as? Map<String, Any?> ?: error("a text alternative is not a map")
                                holds(map["when"])
                            }
                        (chosen as Map<String, Any?>?)?.let {
                            it[lang]?.toString() ?: error("a text alternative has no \"$lang\": $it")
                        }
                    }
                    is Map<*, *> -> value[lang]?.toString() ?: error("a text has no \"$lang\": $value")
                    else -> value.toString()
                }

            // Every condition is checked, also those the answers leave out, so a typo never waits
            // for the one combination that reaches it.
            fun validate(map: Map<String, Any?>) {
                holds.validate(map["when"])
                for (key in listOf("name", "about", "ids")) {
                    (map[key] as? List<*>)?.forEach { holds.validate((it as? Map<String, Any?>)?.get("when")) }
                }
            }

            fun folder(map: Map<String, Any?>) =
                SchemeFolder(
                    number = map["number"].toString(),
                    name = text(map["name"]) ?: error("folder ${map["number"]} has no name for these answers"),
                    tier = map["tier"] as String?,
                    about = text(map["about"]),
                    ids = text(map["ids"]),
                )

            val areaMaps = root["areas"] as List<Map<String, Any?>>
            val areas =
                areaMaps
                    .mapNotNull { area ->
                        val categoryMaps = area["categories"] as List<Map<String, Any?>>
                        validate(area)
                        categoryMaps.forEach { validate(it) }
                        if (!holds(area["when"])) return@mapNotNull null
                        val categories = categoryMaps.filter { holds(it["when"]) }.map { folder(it) }
                        if (categories.isEmpty()) null else SchemeArea(folder(area), categories)
                    }.sortedBy { it.folder.number }
            checkNumbers(areas)
            if (areaMaps.any { it["number"] == "00-09" && it["when"] != null }) {
                error("the System area 00-09 is in every vault and has no \"when\"")
            }

            // One match for every language, or one per language: `{ de: { tags: … }, en: { tags: … } }`.
            fun match(value: Any?): Map<String, Any?> {
                val match = value as Map<String, Any?>
                if (match.isEmpty() || !match.keys.all { it in languages }) return match
                return match[lang] as? Map<String, Any?> ?: error("a starter rule's match has no \"$lang\"")
            }
            val rules =
                (root["rules"] as? List<Map<String, Any?>> ?: emptyList())
                    .onEach { holds.validate(it["when"]) }
                    .filter { holds(it["when"]) }
                    .map {
                        SchemeRule(
                            name = text(it["name"]) ?: error("a starter rule has no name"),
                            match = match(it["match"]),
                            tier = it["tier"] as String?,
                            holdYears = (it["hold_years"] as? Number)?.toInt(),
                        )
                    }
            return StarterScheme(areas, rules, languages, questions, given)
        }

        @Suppress("UNCHECKED_CAST")
        private fun questions(map: Map<String, Any?>?): List<SchemeQuestion> =
            map.orEmpty().map { (id, value) ->
                val q = value as? Map<String, Any?> ?: error("question \"$id\" is not a map")
                val question =
                    when {
                        q["any"] != null -> {
                            val options = (q["any"] as List<*>).map { it.toString() }
                            SchemeQuestion(id, SchemeQuestion.Kind.ANY, options, emptySet<String>())
                        }
                        q["one"] != null -> {
                            val options = (q["one"] as List<*>).map { it.toString() }
                            SchemeQuestion(id, SchemeQuestion.Kind.ONE, options, options.first())
                        }
                        q["yes_or_no"] == true -> SchemeQuestion(id, SchemeQuestion.Kind.YES_OR_NO, emptyList(), false)
                        else -> error("question \"$id\" has no \"any\", \"one\" or \"yes_or_no\"")
                    }
                val default =
                    q["default"]?.let {
                        try {
                            question.answer(it)
                        } catch (e: IllegalArgumentException) {
                            error("question \"$id\": its default is no answer it takes (${e.message})")
                        }
                    } ?: question.default
                question.copy(default = default)
            }

        /** No number twice in one vault, and every category inside its area's range. */
        private fun checkNumbers(areas: List<SchemeArea>) {
            val seen = mutableSetOf<String>()
            for (area in areas) {
                check(
                    seen.add(area.folder.number),
                ) { "the area ${area.folder.number} is there twice for these answers" }
                for (category in area.categories) {
                    check(
                        seen.add(category.number),
                    ) { "the category ${category.number} is there twice for these answers" }
                    check(category.number.first() == area.folder.number.first()) {
                        "the category ${category.number} is outside its area ${area.folder.number}"
                    }
                }
            }
        }
    }
}

/**
 * The `when` of a scheme entry against the answers: every key must hold. For a question that takes
 * several answers a value means it is chosen, a list any of them, `has` all of them and `lacks`
 * none of them; for the others a value means that answer, a list any of them.
 */
private class Conditions(
    private val questions: Map<String, SchemeQuestion>,
    private val answers: Map<String, Any>,
) {
    operator fun invoke(condition: Any?): Boolean {
        val map = condition as? Map<*, *> ?: return true
        return map.all { (key, wanted) ->
            val answer = answers.getValue(key.toString())
            when (questions.getValue(key.toString()).kind) {
                SchemeQuestion.Kind.ANY -> {
                    val chosen = answer as Set<*>
                    when (wanted) {
                        is Map<*, *> ->
                            list(wanted["has"]).all { it in chosen } && list(wanted["lacks"]).none { it in chosen }
                        is List<*> -> wanted.any { it.toString() in chosen }
                        else -> wanted.toString() in chosen
                    }
                }
                SchemeQuestion.Kind.ONE ->
                    if (wanted is List<*>) {
                        answer in wanted.map { it.toString() }
                    } else {
                        answer ==
                            wanted
                    }
                SchemeQuestion.Kind.YES_OR_NO -> answer == wanted
            }
        }
    }

    /** Fails on a `when` that names a question or an answer the scheme does not have. */
    fun validate(condition: Any?) {
        if (condition == null) return
        val map = condition as? Map<*, *> ?: error("a \"when\" is not a map: $condition")
        for ((key, wanted) in map) {
            val question =
                questions[key.toString()] ?: error("a \"when\" names \"$key\", which the scheme does not ask")
            val values =
                when {
                    question.kind == SchemeQuestion.Kind.YES_OR_NO -> {
                        check(wanted is Boolean) { "a \"when\" gives \"$key\" $wanted; it takes true or false" }
                        emptyList()
                    }
                    wanted is Map<*, *> && question.kind == SchemeQuestion.Kind.ANY -> {
                        check(wanted.keys.all { it == "has" || it == "lacks" }) {
                            "a \"when\" gives \"$key\" ${wanted.keys}; it takes has and lacks"
                        }
                        list(wanted["has"]) + list(wanted["lacks"])
                    }
                    else -> list(wanted)
                }
            values.firstOrNull { it !in question.options }?.let {
                error("a \"when\" gives \"$key\" the answer \"$it\", which it does not take")
            }
        }
    }

    private fun list(value: Any?): List<String> =
        when (value) {
            null -> emptyList()
            is List<*> -> value.map { it.toString() }
            else -> listOf(value.toString())
        }
}
