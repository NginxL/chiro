package chiro.server.web

import chiro.core.policy.Policies
import chiro.core.policy.Release
import chiro.core.policy.Rule
import chiro.core.policy.Tier
import kotlinx.serialization.Serializable
import org.snakeyaml.engine.v2.api.Dump
import org.snakeyaml.engine.v2.api.DumpSettings
import org.snakeyaml.engine.v2.api.Load
import org.snakeyaml.engine.v2.api.LoadSettings
import org.snakeyaml.engine.v2.api.lowlevel.Compose
import org.snakeyaml.engine.v2.api.lowlevel.Parse
import org.snakeyaml.engine.v2.comments.CommentType
import org.snakeyaml.engine.v2.common.FlowStyle
import org.snakeyaml.engine.v2.events.CommentEvent
import org.snakeyaml.engine.v2.nodes.CollectionNode
import org.snakeyaml.engine.v2.nodes.MappingNode
import org.snakeyaml.engine.v2.nodes.Node
import org.snakeyaml.engine.v2.nodes.NodeTuple
import org.snakeyaml.engine.v2.nodes.ScalarNode
import org.snakeyaml.engine.v2.nodes.SequenceNode
import org.snakeyaml.engine.v2.nodes.Tag
import org.snakeyaml.engine.v2.schema.CoreSchema

/** One rule as the form edits it: the conditions of its `match` as lists. */
@Serializable
data class RuleForm(
    val name: String,
    val tags: List<String> = emptyList(),
    val types: List<String> = emptyList(),
    val correspondents: List<String> = emptyList(),
    val paths: List<String> = emptyList(),
    /** At least this tier; null leaves the tier alone. */
    val tier: String? = null,
    /** Kept from deletion for this many years from the document's date; null for none. */
    val holdYears: Int? = null,
)

/**
 * The whole Policies page in one request. A part that is null, or the same as the file
 * says, is not written: its lines stay as they are.
 */
@Serializable
data class PolicyFormRequest(
    val sha256: String,
    val settings: PolicySettings? = null,
    val tiers: List<TierView>? = null,
    val rules: List<RuleForm>? = null,
    val confirm: Boolean = false,
)

/** What the form cannot write back of a policies.yaml without losing something, and what it drops. */
internal data class FormShape(
    /** [PolicyForm.TIERS] or [PolicyForm.RULES] to why that part is edited as text. */
    val limits: Map<String, String>,
    /** Comments inside the `rules:` block: a change of the rules writes the block anew, without them. */
    val rulesComments: Int,
)

/** The policies.yaml a form request makes, or why it makes none. */
internal data class FormResult(
    val text: String?,
    val errors: List<String>,
)

/**
 * The Policies page as a form: it writes policies.yaml from the form's values and keeps
 * what it can of the file. Settings and tiers change line by line, so comments stay; the `rules:`
 * block is written anew when a rule changes. What the form cannot write back faithfully it leaves
 * to the text editor.
 */
internal object PolicyForm {
    const val TIERS = "tiers"
    const val RULES = "rules"

    private val TIER_KEYS = setOf("id", "name", "local", "cloud", "reveal")
    private val RULE_KEYS = setOf("name", "match", "tier", "hold_years")
    private val MATCH_KEYS = setOf("tags", "type", "correspondent", "path")
    private val REDACTING = setOf(Release.REDACTED, Release.APPROVE_REDACTED)
    private val RELEASES = Release.entries.associateBy { it.name.lowercase() }

    /** Line breaks other than `\n` and `\r` that YAML readers may count as one. */
    private val ODD_BREAKS = setOf('\u0085', '\u2028', '\u2029')

    /**
     * Block style, two spaces, and scalars quoted only where YAML needs it. The core schema quotes
     * what other YAML readers take for null, a boolean or a number (`~`, `True`, `1e3`).
     */
    private val dumpSettings =
        DumpSettings
            .builder()
            .setSchema(CoreSchema())
            .setDefaultFlowStyle(FlowStyle.BLOCK)
            .setIndent(2)
            .setIndicatorIndent(2)
            .setIndentWithIndicator(true)
            .setSplitLines(false)
            .setWidth(100_000)
            .setDereferenceAliases(true)
            .build()

    /** A new one each time: a [Dump]'s representer keeps state, so two requests must not share one. */
    private fun dump() = Dump(dumpSettings)

    /** What the form can write back of [text], per part. */
    fun shape(text: String): FormShape {
        fun both(reason: String) = FormShape(mapOf(TIERS to reason, RULES to reason), 0)
        if (text.any { it in ODD_BREAKS }) return both("the file has line breaks the form does not write")
        val root = compose(text) ?: return both("the file is not one YAML document")
        if (root !is MappingNode || root.flowStyle != FlowStyle.BLOCK || root.startMark.get().column != 0) {
            return both("the file is not written as a plain list of keys")
        }
        val lines = text.lines()
        val limits = linkedMapOf<String, String>()
        tiersLimit(lines, root)?.let { limits[TIERS] = it }
        rulesLimit(text, root)?.let { limits[RULES] = it }
        val comments = if (RULES in limits) 0 else rulesComments(text, lines, root)
        return FormShape(limits, comments)
    }

    /**
     * The new text of [text] with the form's values. Checks what the form writes: what the whole
     * file must be (tier ids, the last tier, the schema) is [impactOf]'s to check afterwards.
     */
    fun build(
        text: String,
        current: Policies,
        r: PolicyFormRequest,
    ): FormResult {
        val errors = mutableListOf<String>()
        val shape = shape(text)
        val settings = r.settings?.also { checkSettings(it, current, errors) }
        val tiers = r.tiers?.let { tierChanges(it, current, shape.limits[TIERS], errors) }
        val rules = r.rules?.let { ruleChanges(it, current, shape.limits[RULES], errors) }
        if (errors.isNotEmpty()) return FormResult(null, errors)

        var next = text
        try {
            settings?.let { next = applySettings(next, current, it) }
            tiers?.let { next = editTiers(next, current.tiers, it) }
            rules?.let { next = replaceRules(next, it) }
        } catch (e: ApiException) {
            return FormResult(null, listOf(e.message))
        } catch (e: RuntimeException) {
            return FormResult(null, listOf("the form could not write policies.yaml (${e.message}); edit it as text"))
        }

        // What was written must read back as the form said, or nothing is saved.
        val parsed = runCatching { Policies.parse(next) }.getOrNull() ?: return FormResult(next, emptyList())
        val tiersWrong = tiers != null && parsed.tiers != tiers
        val rulesWrong = rules != null && parsed.rules != rules
        if (tiersWrong) errors += "the tiers could not be written as given; edit them as text"
        if (rulesWrong) errors += "the rules could not be written as given; edit them as text"
        return if (errors.isEmpty()) FormResult(next, emptyList()) else FormResult(null, errors)
    }

    // --- Settings --------------------------------------------------------------------------------

    private fun checkSettings(
        s: PolicySettings,
        current: Policies,
        errors: MutableList<String>,
    ) {
        if (!current.isKnown(s.defaultTier)) errors += "the default tier names no tier: ${s.defaultTier}"
        if (s.askSearch !in setOf("text", "none")) errors += "ask_search is text or none"
        if (s.askSearchMetadata !in
            setOf("minimal", "title", "full")
        ) {
            errors += "ask_search_metadata is minimal, title or full"
        }
        if (s.searchModel !in setOf("keep", "idle")) errors += "search_model is keep or idle"
        if (s.trashRetentionDays !in 1..36500) errors += "days in the trash: 1 to 36500"
        if (s.bulkBrakeDocuments < 1) errors += "documents per hour: at least 1"
        if (s.bulkBrakeKilobytes < 1) errors += "kilobytes per hour: at least 1"
        if (s.bulkBrakeReveals < 0) errors += "requests for values in clear per hour: 0 or more"
    }

    /** Only the settings that differ from [current], each on its own line (comments stay). */
    private fun applySettings(
        text: String,
        current: Policies,
        s: PolicySettings,
    ): String {
        var edited = text
        if (s.defaultTier != current.defaultTier) edited = YamlLines.setTop(edited, "default_tier", s.defaultTier)
        if ((s.askSearch == "text") !=
            current.askSearchText
        ) {
            edited = YamlLines.setTop(edited, "ask_search", s.askSearch)
        }
        if (s.askSearchMetadata != current.askSearchMetadata.wire) {
            edited = YamlLines.setTop(edited, "ask_search_metadata", s.askSearchMetadata)
        }
        if ((s.searchModel == "keep") !=
            current.searchModelKeep
        ) {
            edited = YamlLines.setTop(edited, "search_model", s.searchModel)
        }
        if (s.trashRetentionDays != current.trashRetentionDays) {
            edited = YamlLines.setNested(edited, "trash", "retention_days", s.trashRetentionDays.toString())
        }
        val brake = current.bulkBrake
        if (s.bulkBrakeDocuments != brake.documents) {
            edited = YamlLines.setNested(edited, "bulk_brake", "documents", s.bulkBrakeDocuments.toString())
        }
        if (s.bulkBrakeKilobytes != brake.kilobytes) {
            edited = YamlLines.setNested(edited, "bulk_brake", "kilobytes", s.bulkBrakeKilobytes.toString())
        }
        if (s.bulkBrakeReveals != brake.reveals) {
            edited = YamlLines.setNested(edited, "bulk_brake", "reveals", s.bulkBrakeReveals.toString())
        }
        return edited
    }

    // --- Tiers -----------------------------------------------------------------------------------

    /** The tiers the form asks for, or null when they are as the file has them. */
    private fun tierChanges(
        form: List<TierView>,
        current: Policies,
        limit: String?,
        errors: MutableList<String>,
    ): List<Tier>? {
        if (form.map { it.id } != current.tiers.map { it.id }) {
            errors += "the tiers' ids and order stay as they are (${current.tiers.joinToString { it.id }})"
            return null
        }
        val next =
            form.map { t ->
                val local = RELEASES[t.local]
                val cloud = RELEASES[t.cloud]
                if (local == null || cloud == null) {
                    errors += "tier ${t.id}: what a client gets is one of ${RELEASES.keys.joinToString()}"
                    return null
                }
                Tier(t.id, t.name.trim(), local, cloud, t.reveal)
            }
        val changed = next.indices.filter { next[it] != current.tiers[it] }
        if (changed.isEmpty()) return null
        if (limit != null) {
            errors += "the tiers are edited as text: $limit"
            return null
        }
        changed.forEach { i ->
            val t = next[i]
            if (i == next.lastIndex) {
                errors += "the last tier, ${t.id}, never leaves the server; the form does not change it"
                return@forEach
            }
            if (t.name.isEmpty()) errors += "tier ${t.id} needs a name"
            if (!plain(t.name)) errors += "tier ${t.id}: its name has a line break"
            if (t.reveal && t.local !in REDACTING && t.cloud !in REDACTING) {
                errors += "tier ${t.id}: no client gets its text redacted, so there are no values to ask for"
            }
        }
        return next
    }

    /** Why the form cannot edit the tiers line by line, or null when it can. */
    private fun tiersLimit(
        lines: List<String>,
        root: MappingNode,
    ): String? {
        val node = root.tuple(TIERS)?.valueNode ?: return "the file has no tiers"
        if (node !is SequenceNode || node.flowStyle != FlowStyle.BLOCK) return "the tiers are not written one per item"
        node.value.forEachIndexed { i, item ->
            val name = "tier ${i + 1}"
            if (item !is MappingNode || item.flowStyle != FlowStyle.BLOCK) return "$name is not one key per line"
            item.value.forEach { t ->
                val key = (t.keyNode as? ScalarNode)?.value
                if (key !in TIER_KEYS) return "$name has a key the form does not know: $key"
                val v = t.valueNode
                val line = t.keyNode.startLine()
                if (v !is ScalarNode || v.anchor.isPresent) return "$name's $key is not a plain value"
                if (v.startLine() != line || v.endLine() != line) {
                    return "$name's $key does not stand on one line with its key"
                }
                if (raw(lines, v).startsWith("!")) return "$name's $key has a YAML tag"
            }
        }
        return null
    }

    /** [text] with [next]'s names and releases in each tier's own lines: comments on them stay. */
    private fun editTiers(
        text: String,
        current: List<Tier>,
        next: List<Tier>,
    ): String {
        val lines = text.lines().toMutableList()
        val items = ((compose(text) as MappingNode).tuple(TIERS)!!.valueNode as SequenceNode).value
        for (i in next.indices.reversed()) {
            val a = current[i]
            val b = next[i]
            if (a == b) continue
            val item = items[i] as MappingNode
            val fields =
                listOf(
                    Triple("name", a.name != b.name, b.name),
                    Triple("local", a.local != b.local, b.local.name.lowercase()),
                    Triple("cloud", a.cloud != b.cloud, b.cloud.name.lowercase()),
                    Triple("reveal", a.reveal != b.reveal, if (b.reveal) "approve" else "none"),
                ).filter { it.second }
            // A key the item lacks goes below its last line, indented like its first key.
            val missing = fields.filter { item.tuple(it.first) == null && !(it.first == "reveal" && !b.reveal) }
            if (missing.isNotEmpty()) {
                val lastValue = item.value.last().valueNode
                val firstKey = item.value.first().keyNode
                val indent = " ".repeat(firstKey.startColumn())
                lines.addAll(lastValue.endLine() + 1, missing.map { "$indent${it.first}: ${scalar(it.third)}" })
            }
            fields.forEach { (key, _, value) -> item.tuple(key)?.let { replaceScalar(lines, it.valueNode, value) } }
        }
        return lines.joinToString(newline(text))
    }

    // --- Rules -----------------------------------------------------------------------------------

    /** The rules the form asks for, cleaned, or null when they are as the file has them. */
    private fun ruleChanges(
        form: List<RuleForm>,
        current: Policies,
        limit: String?,
        errors: MutableList<String>,
    ): List<Rule>? {
        val next =
            form.map {
                Rule(
                    name = it.name.trim(),
                    tags = clean(it.tags),
                    types = clean(it.types),
                    correspondents = clean(it.correspondents),
                    paths = clean(it.paths),
                    tier = it.tier?.trim()?.takeIf { t -> t.isNotEmpty() },
                    holdYears = it.holdYears,
                )
            }
        if (next == current.rules) return null
        if (limit != null) {
            errors += "the rules are edited as text: $limit"
            return null
        }
        next.forEachIndexed { i, r ->
            val name = if (r.name.isEmpty()) "rule ${i + 1}" else "rule \"${r.name}\""
            if (r.name.isEmpty()) errors += "rule ${i + 1} needs a name"
            if (!plain(r.name) || (r.tags + r.types + r.correspondents + r.paths).any { !plain(it) }) {
                errors += "$name: no line breaks in its name or what it applies to"
            }
            if (r.tags.isEmpty() && r.types.isEmpty() && r.correspondents.isEmpty() && r.paths.isEmpty()) {
                errors += "$name applies to nothing: give it a tag, type, correspondent or path"
            }
            r.holdYears?.let { if (it !in 1..100) errors += "$name: keep for 1 to 100 years" }
            r.tier?.let { if (!current.isKnown(it)) errors += "$name names no tier: $it" }
            if (r.tier == null && r.holdYears == null) {
                errors += "$name does nothing: give it a tier or years to keep its documents"
            }
        }
        next
            .filter { it.name.isNotEmpty() }
            .groupBy { it.name.lowercase() }
            .filterValues { it.size > 1 }
            .forEach { (_, same) -> errors += "two rules are called \"${same.first().name}\"; give each its own name" }
        return next
    }

    /**
     * Why the form cannot write the rules back as they are, or null when it can: every key it
     * reads is one the form shows, and the rules written anew read back the same.
     */
    private fun rulesLimit(
        text: String,
        root: MappingNode,
    ): String? {
        val node = root.tuple(RULES)?.valueNode ?: return null
        if (node is ScalarNode && node.tag != Tag.NULL) return "rules is not a list"
        if (node is MappingNode) return "rules is not a list"

        @Suppress("UNCHECKED_CAST")
        val raw = (Load(LoadSettings.builder().build()).loadFromString(text) as Map<String, Any?>)[RULES]
        (raw as? List<*> ?: emptyList<Any?>()).forEachIndexed { i, item ->
            val rule = item as? Map<*, *> ?: return "rule ${i + 1} is not a list of keys"
            val name = (rule["name"] as? String)?.let { "rule \"$it\"" } ?: "rule ${i + 1}"
            (rule.keys - RULE_KEYS).firstOrNull()?.let { return "$name has a key the form does not know: $it" }
            val match = rule["match"] as? Map<*, *> ?: return "$name has no match"
            (match.keys - MATCH_KEYS).firstOrNull()?.let { return "$name tests something the form does not know: $it" }
            match.forEach { (key, value) ->
                val fine = value is String || (value is List<*> && value.isNotEmpty() && value.all { it is String })
                if (!fine) return "$name's $key is not a text or a list of texts"
            }
            rule["hold_years"]?.let { if (it !is Int && it !is Long) return "$name's hold_years is not a whole number" }
            rule["tier"]?.let { if (it !is String) return "$name's tier is not a tier's id" }
        }
        val rules = runCatching { Policies.parse(text).rules }.getOrNull() ?: return "the file does not read"
        val back = runCatching { Policies.parse(replaceRules(text, rules)).rules }.getOrNull()
        return if (back == rules) null else "the form cannot write them back unchanged"
    }

    /** Comments in the `rules:` block that writing it anew drops; the one on the `rules:` line stays. */
    private fun rulesComments(
        text: String,
        lines: List<String>,
        root: MappingNode,
    ): Int {
        val tuple = root.tuple(RULES) ?: return 0
        val block = rulesBlock(lines, tuple)
        val first = if (block.keepsKeyLine) block.first + 1 else block.first
        val range = first until block.end
        val parse = Parse(LoadSettings.builder().setParseComments(true).build())
        val events = runCatching { parse.parseString(text).toList() }.getOrNull()
        if (events == null) return range.count { lines[it].trimStart().startsWith("#") }
        val comments = events.filterIsInstance<CommentEvent>().filter { it.commentType != CommentType.BLANK_LINE }
        return comments.count { it.startMark.get().line in range }
    }

    /** The lines of the `rules:` key and its value: [first] to [end], exclusive. */
    private data class Block(
        val first: Int,
        val end: Int,
        /** `rules:` stands alone on its line, perhaps with a comment, which a rewrite keeps. */
        val keepsKeyLine: Boolean,
    )

    private fun rulesBlock(
        lines: List<String>,
        tuple: NodeTuple,
    ): Block {
        val first = tuple.keyNode.startLine()
        val value = tuple.valueNode
        val endMark = value.endMark.get()
        val block = value is CollectionNode<*> && value.flowStyle == FlowStyle.BLOCK
        var end = (if (block && endMark.column == 0) endMark.line else endMark.line + 1).coerceAtMost(lines.size)
        // Blank lines and comments at the left margin after the last rule belong to what follows.
        if (block) {
            while (end > first + 1 && (lines[end - 1].isBlank() || lines[end - 1].startsWith("#"))) end--
        }
        val keeps = !(value is CollectionNode<*> && value.flowStyle == FlowStyle.FLOW) && KEY_LINE.matches(lines[first])
        return Block(first, end, keeps)
    }

    private val KEY_LINE = Regex("^rules:\\s*(#.*)?$")

    /** [text] with its `rules:` block written anew from [rules], or added at the end. */
    private fun replaceRules(
        text: String,
        rules: List<Rule>,
    ): String {
        val nl = newline(text)
        val lines = text.lines()
        val written = rulesYaml(rules)
        val tuple = (compose(text) as MappingNode).tuple(RULES)
        if (tuple == null) {
            if (rules.isEmpty()) return text
            return text.trimEnd('\r', '\n') + nl + nl + written.joinToString(nl) + nl
        }
        val block = rulesBlock(lines, tuple)
        val comment =
            if (block.keepsKeyLine) {
                Regex("\\s*#.*$").find(lines[block.first].removePrefix("rules:"))?.value.orEmpty()
            } else {
                ""
            }
        val out =
            lines.subList(0, block.first) + (written.first() + comment) + written.drop(1) +
                lines.subList(block.end, lines.size)
        return out.joinToString(nl)
    }

    /** `rules:` and its items in block style; one value of a condition as a text, more as a list. */
    private fun rulesYaml(rules: List<Rule>): List<String> {
        val items =
            rules.map { r ->
                val match = LinkedHashMap<String, Any>()

                fun put(
                    key: String,
                    values: List<String>,
                ) {
                    when (values.size) {
                        0 -> {}
                        1 -> match[key] = values.single()
                        else -> match[key] = ArrayList(values)
                    }
                }
                put("tags", r.tags)
                put("type", r.types)
                put("correspondent", r.correspondents)
                put("path", r.paths)
                val item = LinkedHashMap<String, Any>()
                item["name"] = r.name
                item["match"] = match
                r.tier?.let { item["tier"] = it }
                r.holdYears?.let { item["hold_years"] = it }
                item
            }
        return dump().dumpToString(linkedMapOf(RULES to items)).trimEnd('\n').lines()
    }

    // --- YAML helpers ----------------------------------------------------------------------------

    private fun compose(text: String): Node? =
        runCatching { Compose(LoadSettings.builder().build()).composeString(text).orElse(null) }.getOrNull()

    private fun Node.startLine() = startMark.get().line

    private fun Node.endLine() = endMark.get().line

    private fun Node.startColumn() = startMark.get().column

    private fun MappingNode.tuple(key: String): NodeTuple? = value.firstOrNull { it.keyNode.text() == key }

    private fun Node.text(): String? = (this as? ScalarNode)?.value

    /** One value as YAML writes it: plain where it can be, quoted where it must. */
    private fun scalar(value: String): String = dump().dumpToString(value).trimEnd('\n')

    /** The source text of a one-line [node]. */
    private fun raw(
        lines: List<String>,
        node: Node,
    ): String {
        val start = node.startMark.get()
        val line = lines[start.line]
        return line.substring(
            line.offsetByCodePoints(0, start.column),
            line.offsetByCodePoints(0, node.endMark.get().column),
        )
    }

    /** `  name: Old   # why` → `  name: New   # why`: only the value's own characters change. */
    private fun replaceScalar(
        lines: MutableList<String>,
        node: Node,
        value: String,
    ) {
        val start = node.startMark.get()
        val line = lines[start.line]
        val from = line.offsetByCodePoints(0, start.column)
        val to = line.offsetByCodePoints(0, node.endMark.get().column)
        val gap = if (from == to && from > 0 && !line[from - 1].isWhitespace()) " " else ""
        lines[start.line] = line.substring(0, from) + gap + scalar(value) + line.substring(to)
    }

    private fun newline(text: String) = if ("\r\n" in text) "\r\n" else "\n"

    private fun clean(values: List<String>) = values.map { it.trim() }.filter { it.isNotEmpty() }.distinct()

    /** No line break or other control character: a value that stays on its line. */
    private fun plain(value: String) = value.none { it.isISOControl() || it in ODD_BREAKS }
}
