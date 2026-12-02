package chiro.core.mirror

import org.snakeyaml.engine.v2.api.LoadSettings
import org.snakeyaml.engine.v2.api.lowlevel.Compose
import org.snakeyaml.engine.v2.common.FlowStyle
import org.snakeyaml.engine.v2.nodes.MappingNode
import org.snakeyaml.engine.v2.nodes.Node
import org.snakeyaml.engine.v2.nodes.NodeTuple
import org.snakeyaml.engine.v2.nodes.ScalarNode
import org.snakeyaml.engine.v2.nodes.SequenceNode
import org.snakeyaml.engine.v2.nodes.Tag

/**
 * Edits the text of `mirrors.yaml` line by line, as `clients.yaml` is edited: comments,
 * key order and keys chiro does not know stay. Each edit reads its result again and fails, changing
 * nothing, unless exactly the intended change came out.
 */
object MirrorsFile {
    /** What a vault starts with. */
    const val EMPTY = "chiro: 0\nmirrors: []\n"

    /** [mirror] appended to the list. Its name must be new: a name is never reused. */
    fun add(
        text: String,
        mirror: Mirror,
    ): String {
        val before = MirrorRegistry.parse(text).mirrors
        require(
            before.none { it.name == mirror.name },
        ) { "a mirror ${mirror.name} exists already; a name is never used twice" }
        val root = compose(text)
        val lines = text.split("\n").toMutableList()
        val tuple = mirrorsOf(root)
        val value = tuple?.valueNode
        val items = (value as? SequenceNode)?.value.orEmpty()
        when {
            tuple == null -> {
                if (lines.last().isNotEmpty()) lines += ""
                lines.addAll(lines.lastIndex, listOf("mirrors:") + entry(mirror, 2, 4))
            }
            value is SequenceNode && value.flowStyle == FlowStyle.BLOCK && items.isNotEmpty() -> {
                val dashLine =
                    lines[
                        items
                            .first()
                            .startMark
                            .get()
                            .line,
                    ]
                val dash =
                    DASH.find(dashLine)
                        ?: throw IllegalArgumentException("mirrors.yaml: cannot tell how its list is indented")
                lines.addAll(lastLine(items.last()) + 1, entry(mirror, dash.groupValues[1].length, dash.value.length))
            }
            isEmptyValue(value) -> {
                val keyLine =
                    tuple.keyNode.startMark
                        .get()
                        .line
                val start = value!!.startMark.get()
                val end = value.endMark.get()
                require(start.line == keyLine && end.line == keyLine) { "mirrors.yaml: cannot edit its empty list" }
                lines[keyLine] = cut(lines[keyLine], start.column, end.column).replace(Regex(":\\s+$"), ":")
                val keyIndent =
                    tuple.keyNode.startMark
                        .get()
                        .column
                lines.addAll(keyLine + 1, entry(mirror, keyIndent + 2, keyIndent + 4))
            }
            else -> throw IllegalArgumentException("mirrors.yaml: `mirrors` is not a list chiro can add to")
        }
        return checked(lines, before + mirror)
    }

    /**
     * [name]'s tier limit, areas, whether it is active, its sync tool and whether it writes back
     * (null: as it was), every other line as it was.
     */
    fun change(
        text: String,
        name: String,
        tierLimit: String,
        areas: List<String>?,
        active: Boolean,
        syncTool: String?,
        writeBack: Boolean? = null,
    ): String {
        val before = MirrorRegistry.parse(text).mirrors
        val old =
            before.firstOrNull { it.name == name } ?: throw IllegalArgumentException("no mirror $name in mirrors.yaml")
        require(old.revoked == null) { "mirror $name is retired" }
        var t = text
        if (old.tierLimit != tierLimit) t = setValue(t, name, "tier_limit", tierLimit)
        if (old.areas != areas) t = setValue(t, name, "areas", flowAreas(areas))
        if (old.active != active) t = setValue(t, name, "active", active.toString())
        if (old.syncTool != syncTool && syncTool != null) t = setValue(t, name, "sync_tool", quotedIfNeeded(syncTool))
        if (writeBack != null && old.writeBack != writeBack) t = setValue(t, name, "write_back", writeBack.toString())
        val expected =
            before.map {
                if (it.name ==
                    name
                ) {
                    it.copy(
                        tierLimit = tierLimit,
                        areas = areas,
                        active = active,
                        syncTool = syncTool ?: it.syncTool,
                        writeBack = writeBack ?: it.writeBack,
                    )
                } else {
                    it
                }
            }
        return checked(t.split("\n"), expected)
    }

    /** [name] retired with `revoked: <at>`: its entry stays, so the logs still name it; it syncs no more. */
    fun revoke(
        text: String,
        name: String,
        at: String,
    ): String {
        val before = MirrorRegistry.parse(text).mirrors
        require(before.firstOrNull { it.name == name }?.revoked == null) { "mirror $name is retired already" }
        val (lines, entry) = locate(text, name)
        lines.add(lastLine(entry) + 1, " ".repeat(keyIndent(entry)) + "revoked: $at")
        return checked(lines, before.map { if (it.name == name) it.copy(revoked = at) else it })
    }

    /** `all`, or `["10-19", "50-59"]`. */
    fun flowAreas(areas: List<String>?): String = areas?.joinToString(", ", "[", "]") { "\"$it\"" } ?: "all"

    /** Sets [key] of [name]'s entry to the YAML [value], on one line, or adds the key at its end. */
    private fun setValue(
        text: String,
        name: String,
        key: String,
        value: String,
    ): String {
        val (lines, entry) = locate(text, name)
        val tuple = entry.value.firstOrNull { (it.keyNode as? ScalarNode)?.value == key }
        if (tuple == null) {
            lines.add(lastLine(entry) + 1, " ".repeat(keyIndent(entry)) + "$key: $value")
            return lines.joinToString("\n")
        }
        val node = tuple.valueNode
        val keyLine =
            tuple.keyNode.startMark
                .get()
                .line
        val start = node.startMark.get()
        val end = lastLine(node)
        if (start.line == end && start.line == keyLine) {
            val endMark = node.endMark.get()
            val line = lines[start.line]
            val endColumn = if (endMark.line == start.line) endMark.column else line.codePointCount(0, line.length)
            lines[start.line] =
                line.substring(0, line.offsetByCodePoints(0, start.column)) + value +
                line.substring(line.offsetByCodePoints(0, endColumn))
        } else {
            // A block list under the key: the key's line gets the value, its lines go.
            val keyColumn =
                tuple.keyNode.startMark
                    .get()
                    .column
            val indent = lines[keyLine].substring(0, lines[keyLine].offsetByCodePoints(0, keyColumn))
            for (i in end downTo keyLine + 1) lines.removeAt(i)
            lines[keyLine] = "$indent$key: $value"
        }
        return lines.joinToString("\n")
    }

    private val DASH = Regex("^(\\s*)-\\s+")

    private val PLAIN = Regex("^[A-Za-z0-9][A-Za-z0-9 ._/-]*$")

    private fun quotedIfNeeded(value: String): String =
        if (PLAIN.matches(value) &&
            value.trim() == value
        ) {
            value
        } else {
            quoted(value)
        }

    private fun compose(text: String): MappingNode =
        Compose(LoadSettings.builder().build()).composeString(text).orElse(null) as? MappingNode
            ?: throw IllegalArgumentException("mirrors.yaml is not a YAML map")

    private fun mirrorsOf(root: MappingNode): NodeTuple? =
        root.value.firstOrNull {
            (it.keyNode as? ScalarNode)?.value ==
                "mirrors"
        }

    private fun isEmptyValue(value: Node?): Boolean =
        (value is SequenceNode && value.value.isEmpty()) || (value is ScalarNode && value.tag == Tag.NULL)

    private fun locate(
        text: String,
        name: String,
    ): Pair<MutableList<String>, MappingNode> {
        val items = (mirrorsOf(compose(text))?.valueNode as? SequenceNode)?.value.orEmpty()
        val entry =
            items.filterIsInstance<MappingNode>().firstOrNull { item ->
                item.value.any {
                    (it.keyNode as? ScalarNode)?.value == "name" &&
                        (it.valueNode as? ScalarNode)?.value == name
                }
            } ?: throw IllegalArgumentException("no mirror $name in mirrors.yaml")
        require(entry.flowStyle == FlowStyle.BLOCK) { "mirrors.yaml: mirror $name is not written as a block" }
        return text.split("\n").toMutableList() to entry
    }

    private fun keyIndent(entry: MappingNode): Int =
        entry.value
            .first()
            .keyNode.startMark
            .get()
            .column

    private fun lastLine(node: Node): Int =
        when {
            node is MappingNode && node.flowStyle == FlowStyle.BLOCK && node.value.isNotEmpty() ->
                maxOf(
                    lastLine(node.value.last().valueNode),
                    node.value
                        .last()
                        .keyNode.startMark
                        .get()
                        .line,
                )
            node is SequenceNode && node.flowStyle == FlowStyle.BLOCK && node.value.isNotEmpty() ->
                lastLine(
                    node.value.last(),
                )
            else -> {
                val start = node.startMark.get()
                val end = node.endMark.get()
                if (end.column == 0 && end.line > start.line) end.line - 1 else end.line
            }
        }

    private fun cut(
        line: String,
        from: Int,
        to: Int,
    ): String = line.substring(0, line.offsetByCodePoints(0, from)) + line.substring(line.offsetByCodePoints(0, to))

    private fun entry(
        mirror: Mirror,
        dashIndent: Int,
        keyIndent: Int,
    ): List<String> {
        val key = " ".repeat(keyIndent)
        return listOfNotNull(
            " ".repeat(dashIndent) + "-" + " ".repeat(keyIndent - dashIndent - 1) + "name: ${mirror.name}",
            "${key}tier_limit: ${mirror.tierLimit}",
            "${key}areas: ${flowAreas(mirror.areas)}",
            "${key}active: ${mirror.active}",
            mirror.syncTool?.let { "${key}sync_tool: ${quotedIfNeeded(it)}" },
            "${key}write_back: true".takeIf { mirror.writeBack },
            mirror.created?.let { "${key}created: $it" },
        )
    }

    private fun quoted(value: String): String =
        buildString {
            append('"')
            for (c in value) {
                when {
                    c == '\\' -> append("\\\\")
                    c == '"' -> append("\\\"")
                    c < ' ' -> append(' ')
                    else -> append(c)
                }
            }
            append('"')
        }

    private fun checked(
        lines: List<String>,
        expected: List<Mirror>,
    ): String {
        val text = lines.joinToString("\n")
        val after = runCatching { MirrorRegistry.parse(text).mirrors }.getOrNull()
        check(after == expected) { "mirrors.yaml: the edit did not come out as intended; nothing was changed" }
        return text
    }
}
