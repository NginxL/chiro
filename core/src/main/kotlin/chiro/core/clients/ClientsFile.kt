package chiro.core.clients

import org.snakeyaml.engine.v2.api.Load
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
 * Edits the text of `clients.yaml` line by line, so comments, key order, quoting and keys chiro
 * does not know stay as they are. Each edit reads its result again and fails, changing nothing,
 * unless exactly the intended change came out.
 */
object ClientsFile {
    /** What a vault starts with. */
    const val EMPTY = "chiro: 0\nclients: []\n"

    /**
     * [client] appended to the list, written as `chiro clients add` creates it. [extra] are further
     * keys of an entry chiro calls itself, such as a chat's `provider` and `model`, each with its
     * value as YAML.
     */
    fun add(
        text: String,
        client: ApiClient,
        extra: List<Pair<String, String>> = emptyList(),
    ): String {
        val before = ClientRegistry.parse(text).clients
        require(before.none { it.id == client.id }) { "a client ${client.id} exists already" }
        val root = compose(text)
        val lines = text.split("\n").toMutableList()
        val tuple = clientsOf(root)
        val value = tuple?.valueNode
        val items = (value as? SequenceNode)?.value.orEmpty()
        when {
            tuple == null -> {
                if (lines.last().isNotEmpty()) lines += ""
                lines.addAll(lines.lastIndex, listOf("clients:") + entry(client, 2, 4, extra))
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
                        ?: throw IllegalArgumentException("clients.yaml: cannot tell how its list is indented")
                val dashIndent = dash.groupValues[1].length
                lines.addAll(lastLine(items.last()) + 1, entry(client, dashIndent, dash.value.length, extra))
            }
            isEmptyValue(value) -> {
                val keyLine =
                    tuple.keyNode.startMark
                        .get()
                        .line
                val start = value!!.startMark.get()
                val end = value.endMark.get()
                require(start.line == keyLine && end.line == keyLine) { "clients.yaml: cannot edit its empty list" }
                lines[keyLine] = cut(lines[keyLine], start.column, end.column).replace(Regex(":\\s+$"), ":")
                val keyIndent =
                    tuple.keyNode.startMark
                        .get()
                        .column
                lines.addAll(keyLine + 1, entry(client, keyIndent + 2, keyIndent + 4, extra))
            }
            else -> throw IllegalArgumentException("clients.yaml: `clients` is not a list chiro can add to")
        }
        return checked(lines, before + client)
    }

    /** The client [id] marked `revoked: <at>`; it keeps its entry, so the logs still name it. */
    fun revoke(
        text: String,
        id: String,
        at: String,
    ): String {
        val before = ClientRegistry.parse(text).clients
        val (lines, entry) = locate(text, id)
        require(before.first { it.id == id }.revoked == null) { "client $id is revoked already" }
        lines.add(lastLine(entry) + 1, " ".repeat(keyIndent(entry)) + "revoked: $at")
        return checked(lines, before.map { if (it.id == id) it.copy(revoked = at) else it })
    }

    /** The client [id] with `tier_limit: <tier>`. */
    fun setLimit(
        text: String,
        id: String,
        tier: String,
    ): String {
        val before = ClientRegistry.parse(text).clients
        return checked(
            setScalar(text, id, "tier_limit", tier),
            before.map {
                if (it.id ==
                    id
                ) {
                    it.copy(tierLimit = tier)
                } else {
                    it
                }
            },
        )
    }

    /** Sets [id]'s `write_mode`, every other line as it was. */
    fun setWriteMode(
        text: String,
        id: String,
        mode: WriteMode,
    ): String {
        val before = ClientRegistry.parse(text).clients
        return checked(
            setScalar(text, id, "write_mode", mode.wire),
            before.map {
                if (it.id ==
                    id
                ) {
                    it.copy(writeMode = mode)
                } else {
                    it
                }
            },
        )
    }

    /** Sets [id]'s `trust`, every other line as it was. */
    fun setTrust(
        text: String,
        id: String,
        trust: Trust,
    ): String {
        val before = ClientRegistry.parse(text).clients
        return checked(
            setScalar(text, id, "trust", trust.wire),
            before.map { if (it.id == id) it.copy(trust = trust) else it },
        )
    }

    /** Sets [id]'s `add_to_inbox`, every other line as it was. */
    fun setAddToInbox(
        text: String,
        id: String,
        on: Boolean,
    ): String {
        val before = ClientRegistry.parse(text).clients
        return checked(
            setScalar(text, id, "add_to_inbox", on.toString()),
            before.map { if (it.id == id) it.copy(addToInbox = on) else it },
        )
    }

    /** Sets the cloud classifier [id]'s `active`, every other line as it was. */
    fun setActive(
        text: String,
        id: String,
        active: Boolean,
    ): String {
        val before = ClientRegistry.parse(text).clients
        val lines = setScalar(text, id, "active", active.toString())
        val written = checked(lines, before)
        check(
            chiro.core.classify.ClassifierClient
                .parse(written)
                ?.takeIf { it.id == id }
                ?.active == active,
        ) {
            "clients.yaml: the edit did not come out as intended; nothing was changed"
        }
        return written
    }

    /** Sets the cloud classifier [id]'s `provider` and `model`, every other line as it was. */
    fun setClassifierModel(
        text: String,
        id: String,
        provider: String,
        model: String,
    ): String = setModel(text, id, provider, model)

    /**
     * Sets the `provider` and `model` of [id], an entry chiro calls itself (the classifier, a
     * chat), every other line as it was.
     */
    @Suppress("UNCHECKED_CAST")
    fun setModel(
        text: String,
        id: String,
        provider: String,
        model: String,
    ): String {
        val before = ClientRegistry.parse(text).clients
        val withProvider = setScalar(text, id, "provider", provider).joinToString("\n")
        val written = checked(setScalar(withProvider, id, "model", quoted(model)), before)
        val entry =
            (
                (
                    Load(
                        LoadSettings.builder().build(),
                    ).loadFromString(written) as? Map<String, Any?>
                )?.get("clients") as? List<*>
            )?.filterIsInstance<Map<String, Any?>>()
                ?.firstOrNull { it["id"]?.toString() == id }
        check(entry?.get("provider")?.toString() == provider && entry["model"]?.toString() == model) {
            "clients.yaml: the edit did not come out as intended; nothing was changed"
        }
        return written
    }

    private fun setScalar(
        text: String,
        id: String,
        key: String,
        value: String,
    ): MutableList<String> {
        val (lines, entry) = locate(text, id)
        val tuple = entry.value.firstOrNull { (it.keyNode as? ScalarNode)?.value == key }
        if (tuple == null) {
            lines.add(lastLine(entry) + 1, " ".repeat(keyIndent(entry)) + "$key: $value")
        } else {
            val node = tuple.valueNode as? ScalarNode ?: throw IllegalArgumentException("clients.yaml: odd $key")
            val start = node.startMark.get()
            val end = node.endMark.get()
            require(start.line == end.line) { "clients.yaml: $key spans lines" }
            val line = lines[start.line]
            lines[start.line] =
                line.substring(0, line.offsetByCodePoints(0, start.column)) + value +
                line.substring(line.offsetByCodePoints(0, end.column))
        }
        return lines
    }

    private val DASH = Regex("^(\\s*)-\\s+")

    private fun compose(text: String): MappingNode =
        Compose(LoadSettings.builder().build()).composeString(text).orElse(null) as? MappingNode
            ?: throw IllegalArgumentException("clients.yaml is not a YAML map")

    private fun clientsOf(root: MappingNode): NodeTuple? =
        root.value.firstOrNull { (it.keyNode as? ScalarNode)?.value == "clients" }

    private fun isEmptyValue(value: Node?): Boolean =
        (value is SequenceNode && value.value.isEmpty()) || (value is ScalarNode && value.tag == Tag.NULL)

    /** The lines of [text] and the entry with [id], a block mapping in a block list. */
    private fun locate(
        text: String,
        id: String,
    ): Pair<MutableList<String>, MappingNode> {
        val items = (clientsOf(compose(text))?.valueNode as? SequenceNode)?.value.orEmpty()
        val entry =
            items.filterIsInstance<MappingNode>().firstOrNull { item ->
                item.value.any {
                    (it.keyNode as? ScalarNode)?.value == "id" &&
                        (it.valueNode as? ScalarNode)?.value == id
                }
            } ?: throw IllegalArgumentException("no client $id in clients.yaml")
        require(entry.flowStyle == FlowStyle.BLOCK) { "clients.yaml: client $id is not written as a block" }
        return text.split("\n").toMutableList() to entry
    }

    private fun keyIndent(entry: MappingNode): Int =
        entry.value
            .first()
            .keyNode.startMark
            .get()
            .column

    /** The last line that belongs to [node]. */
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
                lastLine(node.value.last())
            else -> {
                val start = node.startMark.get()
                val end = node.endMark.get()
                if (end.column == 0 && end.line > start.line) end.line - 1 else end.line
            }
        }

    /** [line] without the code points from [from] to [to]. */
    private fun cut(
        line: String,
        from: Int,
        to: Int,
    ): String = line.substring(0, line.offsetByCodePoints(0, from)) + line.substring(line.offsetByCodePoints(0, to))

    private fun entry(
        client: ApiClient,
        dashIndent: Int,
        keyIndent: Int,
        extra: List<Pair<String, String>> = emptyList(),
    ): List<String> {
        val key = " ".repeat(keyIndent)
        return listOfNotNull(
            " ".repeat(dashIndent) + "-" + " ".repeat(keyIndent - dashIndent - 1) + "id: ${client.id}",
            "${key}name: ${quoted(client.name)}",
            client.kind?.let { "${key}kind: $it" },
            "${key}trust: ${client.trust.wire}",
            client.tierLimit?.let { "${key}tier_limit: $it" },
            "${key}write_mode: ${client.writeMode.wire}",
            client.tokenSha256?.let { "${key}token_sha256: $it" },
        ) + extra.map { (name, value) -> "$key$name: $value" } +
            listOfNotNull(client.created?.let { "${key}created: $it" })
    }

    /** [value] as a YAML string in double quotes. */
    fun yaml(value: String): String = quoted(value)

    private fun quoted(value: String): String =
        buildString {
            append('"')
            for (c in value) {
                when {
                    c == '\\' -> append("\\\\")
                    c == '"' -> append("\\\"")
                    c == '\n' -> append("\\n")
                    c == '\t' -> append("\\t")
                    c < ' ' -> append("\\x%02x".format(c.code))
                    else -> append(c)
                }
            }
            append('"')
        }

    private fun checked(
        lines: List<String>,
        expected: List<ApiClient>,
    ): String {
        val text = lines.joinToString("\n")
        val after = runCatching { ClientRegistry.parse(text).clients }.getOrNull()
        check(after == expected) { "clients.yaml: the edit did not come out as intended; nothing was changed" }
        return text
    }
}
