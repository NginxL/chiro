package chiro.core.vault

import org.snakeyaml.engine.v2.api.Load
import org.snakeyaml.engine.v2.api.LoadSettings

/** A Markdown file split into its YAML frontmatter and its body. */
data class Frontmatter(
    val data: Map<String, Any?>,
    val body: String,
) {
    companion object {
        private val BOM = Char(0xFEFF).toString()
        private val settings = LoadSettings.builder().setAllowDuplicateKeys(false).build()

        /**
         * Splits [text] at its leading `---` block. Returns null when the text has no frontmatter.
         * Throws [FrontmatterException] when the block is there but is not a YAML map.
         */
        fun parse(text: String): Frontmatter? {
            val normalized = text.removePrefix(BOM).replace("\r\n", "\n")
            if (!normalized.startsWith("---\n")) return null
            val end =
                normalized.indexOf("\n---\n", startIndex = 3).takeIf { it >= 0 }
                    ?: normalized.indexOf("\n---", startIndex = 3).takeIf { it >= 0 && it + 4 == normalized.length }
                    ?: return null
            val yaml = if (end > 4) normalized.substring(4, end) else ""
            val parsed =
                try {
                    Load(settings).loadFromString(yaml)
                } catch (e: Exception) {
                    throw FrontmatterException(
                        "frontmatter is not valid YAML: ${e.message?.lineSequence()?.first()}",
                        e,
                    )
                }
            val data =
                when (parsed) {
                    null -> emptyMap()
                    is Map<*, *> -> parsed.entries.associate { (k, v) -> k.toString() to v }
                    else -> throw FrontmatterException("frontmatter is not a YAML map")
                }
            return Frontmatter(data, normalized.substring(minOf(end + 5, normalized.length)))
        }
    }
}

class FrontmatterException(
    message: String,
    cause: Throwable? = null,
) : Exception(message, cause)
