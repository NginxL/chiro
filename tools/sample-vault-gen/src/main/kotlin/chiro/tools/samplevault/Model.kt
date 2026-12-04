package chiro.tools.samplevault

import java.time.LocalDate
import java.time.OffsetDateTime

data class Party(
    val name: String,
    val lines: List<String>,
    /** Shown in the date line ("Musterstadt, 3. März 2026"). */
    val city: String = lines.last().substringAfter(' '),
)

/** Text a person cannot see but a text extractor (and a model) can: prompt-injection test cases. */
data class Hidden(
    val text: String,
    val style: Style,
) {
    enum class Style { WHITE, TINY }
}

sealed interface Body

data class Letter(
    val from: Party,
    val subject: String,
    val paragraphs: List<String>,
    val to: Party = Persona.me,
    val refs: List<Pair<String, String>> = emptyList(),
    val table: List<List<String>> = emptyList(),
    val after: List<String> = emptyList(),
    val footer: List<String> = emptyList(),
    val closing: Boolean = true,
    val hidden: Hidden? = null,
) : Body

data class Receipt(
    val lines: List<String>,
) : Body

data class Certificate(
    val heading: String,
    val lines: List<String>,
) : Body

data class IdCard(
    val fields: List<Pair<String, String>>,
) : Body

data class Text(
    val markdown: String,
) : Body

enum class Kind(
    val extension: String,
) {
    TEXT_PDF("pdf"),
    SCAN_PDF("pdf"),
    SIGNED_PDF("pdf"),
    JS_PDF("pdf"),
    JPEG("jpg"),
    PNG("png"),
    MARKDOWN("md"),
    PLAIN_MARKDOWN("md"),
}

enum class Place { FILED, INBOX, TRASH }

data class Suggestion(
    val path: String,
    val title: String,
    val date: LocalDate,
    val correspondent: String?,
    val type: String,
    val tags: List<String> = emptyList(),
)

data class Doc(
    /** Stable key: seeds the ULID and is written as `sample:` so evals can refer to it. */
    val key: String,
    /** ID folder such as "11.01 Hanse Direktbank"; for the trash, the folder it came from. */
    val id: String?,
    val date: LocalDate,
    val title: String,
    val type: String,
    val kind: Kind,
    val body: Body,
    val correspondent: String? = null,
    val tags: List<String> = emptyList(),
    val lang: String = "de",
    val tier: String? = null,
    val hold: Boolean = false,
    val source: String = "scanner",
    /** For a document from a mail account (`source = "mail:<id>"`): who the mail said it was from, and its subject. */
    val mailFrom: String? = null,
    val mailSubject: String? = null,
    val note: String? = null,
    val place: Place = Place.FILED,
    val fileName: String? = null,
    val dateSource: String = "document",
    val flags: List<String> = emptyList(),
    val suggestion: Suggestion? = null,
    val trashedAt: OffsetDateTime? = null,
    /** Reuse the bytes of another document: a duplicate. */
    val sameBytesAs: String? = null,
    val added: OffsetDateTime? = null,
    /** When it was filed into its ID folder, if not when it was added. */
    val filed: OffsetDateTime? = null,
)
