package chiro.core.knownsecrets

import chiro.core.util.Ulid
import org.snakeyaml.engine.v2.api.Load
import org.snakeyaml.engine.v2.api.LoadSettings

/**
 * What a known secret is, and the placeholder type it is redacted as (`<PERSON_1>`, `<IBAN_2>`):
 * the PII service's types, plus [OTHER] for anything else you
 * want gone, such as a town or a customer number.
 */
enum class SecretType {
    PERSON,
    ADDRESS,
    DATE_OF_BIRTH,
    PHONE,
    EMAIL,
    IBAN,
    TAX_ID,
    SOCIAL_SECURITY,
    ID_NUMBER,
    LICENSE_PLATE,
    OTHER,
    ;

    /** As the file and the CLI write it: `person`, `date_of_birth`. */
    val wire: String get() = name.lowercase()

    /** The placeholder's name: `PERSON`, or `SECRET` for [OTHER]. */
    val placeholder: String get() = if (this == OTHER) "SECRET" else name

    companion object {
        fun of(value: String): SecretType? =
            entries.firstOrNull { it.wire == value.trim().lowercase().replace('-', '_') }
    }
}

/** One entry of the known-secrets list: your own or your family's name, number or address. */
data class KnownSecret(
    val id: String,
    val type: SecretType,
    val value: String,
    /** Yours, for telling entries apart ("Erika", "old account"); never matched. */
    val note: String? = null,
) {
    init {
        require(value.isNotBlank()) { "a known secret needs a value" }
    }
}

/**
 * The known-secrets list, decrypted. [revision] changes with every save, so caches of
 * redacted text can tell the list changed without keeping anything derived from the values.
 */
class KnownSecrets(
    val entries: List<KnownSecret>,
    val revision: String = "",
) {
    private val matcher by lazy { SecretMatcher(entries) }

    val isEmpty: Boolean get() = entries.isEmpty()

    /** Every place in [text] where one of the entries stands, exactly or nearly; no two overlap. */
    fun find(text: String): List<SecretMatch> = if (entries.isEmpty()) emptyList() else matcher.find(text)

    fun plus(secret: KnownSecret): KnownSecrets = KnownSecrets(entries + secret, revision)

    fun without(id: String): KnownSecrets = KnownSecrets(entries.filterNot { it.id == id }, revision)

    /** The entry [id] names, in full or by a unique end of it (listings show the last six characters). */
    fun entry(id: String): KnownSecret? {
        val wanted = id.trim().uppercase()
        entries.firstOrNull { it.id == wanted }?.let { return it }
        return entries.filter { it.id.endsWith(wanted) }.singleOrNull()
    }

    /** The plain YAML that goes inside the encrypted file. */
    fun render(): String =
        buildString {
            append(
                "# chiro known secrets. Plain text: keep this file out of the vault and delete it after import.\n",
            )
            append("chiro: 0\n")
            if (revision.isNotEmpty()) append("revision: ${quote(revision)}\n")
            append("secrets:\n")
            if (entries.isEmpty()) setLength(length - 1).also { append(" []\n") }
            for (s in entries) {
                append("  - id: ${quote(s.id)}\n")
                append("    type: ${s.type.wire}\n")
                append("    value: ${quote(s.value)}\n")
                s.note?.let { append("    note: ${quote(it)}\n") }
            }
        }

    companion object {
        val EMPTY = KnownSecrets(emptyList())

        /**
         * Reads the plain YAML: a map with `secrets`, a list of `type` and `value` (and optionally
         * `id` and `note`). Entries without an id get one.
         */
        @Suppress("UNCHECKED_CAST")
        fun parse(yaml: String): KnownSecrets {
            val root =
                Load(LoadSettings.builder().build()).loadFromString(yaml) as? Map<String, Any?>
                    ?: throw IllegalArgumentException("the known-secrets list is not a YAML map")
            val items = root["secrets"] as? List<*> ?: emptyList<Any?>()
            val entries =
                items.mapIndexed { n, item ->
                    val e = item as? Map<String, Any?> ?: throw IllegalArgumentException("secret ${n + 1} is not a map")
                    val typeText =
                        e["type"]?.toString() ?: throw IllegalArgumentException("secret ${n + 1} has no type")
                    val type =
                        SecretType.of(typeText)
                            ?: throw IllegalArgumentException(
                                "secret ${n + 1}: unknown type '$typeText' (${SecretType.entries.joinToString {
                                    it.wire
                                }})",
                            )
                    val value = e["value"]?.toString()?.trim()
                    require(!value.isNullOrEmpty()) { "secret ${n + 1} has no value" }
                    KnownSecret(
                        id =
                            e["id"]
                                ?.toString()
                                ?.trim()
                                ?.uppercase()
                                ?.ifEmpty { null } ?: Ulid.next(),
                        type = type,
                        value = value,
                        note = e["note"]?.toString()?.ifBlank { null },
                    )
                }
            val ids = entries.groupBy { it.id }.filterValues { it.size > 1 }.keys
            require(ids.isEmpty()) { "duplicate secret ids: ${ids.joinToString()}" }
            return KnownSecrets(entries, root["revision"]?.toString().orEmpty())
        }

        /** A YAML double-quoted scalar; JSON's escapes are YAML's. */
        private fun quote(s: String): String =
            buildString {
                append('"')
                for (c in s) {
                    when {
                        c == '"' -> append("\\\"")
                        c == '\\' -> append("\\\\")
                        c == '\n' -> append("\\n")
                        c == '\t' -> append("\\t")
                        c < ' ' -> append("\\u%04x".format(c.code))
                        else -> append(c)
                    }
                }
                append('"')
            }
    }
}
