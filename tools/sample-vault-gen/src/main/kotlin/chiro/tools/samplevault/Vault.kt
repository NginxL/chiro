package chiro.tools.samplevault

import java.nio.file.Path
import java.text.Normalizer
import java.time.LocalTime
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlin.io.path.createDirectories
import kotlin.io.path.writeBytes

data class Stats(
    val documents: Int,
    val files: Int,
)

/** Writes a vault as docs/vault-format.md describes it. */
class VaultWriter(
    private val root: Path,
    private val scheme: StarterScheme,
) {
    private var files = 0
    private val rendered = mutableMapOf<String, ByteArray>()
    private val zone = ZoneId.of("Europe/Berlin")

    fun write(documents: List<Doc>): Stats {
        writeSystem()
        writeScheme()
        documents
            .filter { it.place == Place.FILED }
            .mapNotNull { it.id }
            .distinct()
            .forEach { writeIdFolder(it) }
        documents.forEach { write(it) }
        return Stats(documents.size, files)
    }

    private fun writeSystem() {
        val chiro = "00-09 System/01 Chiro"
        folderNote(
            chiro,
            tier = "sealed",
            text = "chiros Regeln, Mirrors, Clients und Protokolle. Immer nur auf dem Server.",
        )
        text("$chiro/policies.yaml", POLICIES.replace(RULES, rules()))
        text("$chiro/mirrors.yaml", mirrors())
        text("$chiro/clients.yaml", clients())
        text("$chiro/backup.ignore", "# Backup exclusions, gitignore syntax\n*.tmp\n")
        folderNote("00-09 System/02 Eingang", tier = null, text = "Noch nicht geprüfte Dokumente.")
        folderNote("00-09 System", tier = null, text = "chiros eigener Bereich.")
    }

    private fun writeScheme() {
        scheme.areas.filter { it.folder.number != "00-09" }.forEach { area ->
            folderNote(area.folder.dir, area.folder.tier, area.folder.about)
            area.categories.forEach { category ->
                val off = OCR_OFF[category.number]
                val metadata = SEARCH_METADATA[category.number]
                val patterns = INJECTION_PATTERNS[category.number]
                val about = listOfNotNull(category.about, off, metadata, patterns).joinToString("\n\n").ifEmpty { null }
                folderNote(
                    "${area.folder.dir}/${category.dir}",
                    category.tier,
                    about,
                    ocrOff = off != null,
                    searchMetadata = metadata != null,
                    injectionPatterns = patterns != null,
                )
            }
        }
    }

    /** The starter scheme's rules for the sample owner's answers, as `chiro init` writes them. */
    private fun rules(): String =
        buildString {
            append("rules:")
            for (rule in scheme.rules) {
                append("\n  - name: ").append(Yaml.quoted(rule.name))
                append("\n    match: { ")
                append(
                    rule.match.entries.joinToString(", ") { (key, value) ->
                        "$key: " + if (value is List<*>) Yaml.list(value.map { "$it" }) else "$value"
                    },
                )
                append(" }")
                rule.tier?.let { append("\n    tier: ").append(it) }
                rule.holdYears?.let { append("\n    hold_years: ").append(it) }
            }
        }

    private fun writeIdFolder(id: String) {
        folderNote(scheme.idPath(id), tier = null, text = ID_NOTES[id])
    }

    private fun write(doc: Doc) {
        val added = doc.added ?: defaultAdded(doc)
        val ulid = deterministicUlid(added.toInstant(), doc.key)
        val bytes = doc.sameBytesAs?.let { rendered.getValue(it) } ?: render(doc)
        rendered[doc.key] = bytes
        val folder =
            when (doc.place) {
                Place.FILED -> scheme.idPath(doc.id!!)
                Place.INBOX -> "00-09 System/02 Eingang"
                Place.TRASH -> ".trash/${doc.trashedAt!!.toLocalDate()}_$ulid"
            }
        val name = doc.fileName ?: fileName(doc)

        when (doc.kind) {
            Kind.PLAIN_MARKDOWN -> text("$folder/$name", (doc.body as Text).markdown)
            Kind.MARKDOWN ->
                text(
                    "$folder/$name",
                    frontmatter(doc, ulid, added, null, null) + (doc.body as Text).markdown,
                )
            else -> {
                bytes("$folder/$name", bytes)
                text("$folder/$name.md", frontmatter(doc, ulid, added, name, bytes) + notesBody(doc, name))
            }
        }
    }

    private fun render(doc: Doc): ByteArray =
        when (doc.kind) {
            Kind.TEXT_PDF, Kind.JS_PDF -> Pdf.letter(doc.body as Letter, doc)
            Kind.SCAN_PDF -> Pdf.scan(Pdf.letter(doc.body as Letter, doc), doc)
            Kind.SIGNED_PDF -> Signer.sign(Pdf.letter(doc.body as Letter, doc), doc.date, doc.title)
            Kind.JPEG ->
                when (val body = doc.body) {
                    is Receipt -> Images.receiptPhoto(body.lines, doc.key)
                    is IdCard -> Images.idCardJpeg(body.fields)
                    else -> error("${doc.key}: no JPEG renderer for ${body::class.simpleName}")
                }
            Kind.PNG -> (doc.body as Certificate).let { Images.certificatePng(it.heading, it.lines) }
            Kind.MARKDOWN, Kind.PLAIN_MARKDOWN -> (doc.body as Text).markdown.toByteArray()
        }

    private fun frontmatter(
        doc: Doc,
        ulid: String,
        added: OffsetDateTime,
        file: String?,
        bytes: ByteArray?,
    ): String {
        val isPdf = doc.kind.extension == "pdf"
        val entries =
            listOf(
                "chiro" to "0",
                "id" to ulid,
                "file" to file?.let { Yaml.quoted(it) },
                "sha256" to bytes?.let { sha256Hex(it) },
                "title" to Yaml.str(doc.title),
                "date" to doc.date.toString(),
                "date_source" to doc.dateSource,
                "correspondent" to doc.correspondent?.let { Yaml.str(it) },
                "type" to doc.type,
                "tags" to doc.tags.takeIf { it.isNotEmpty() }?.let { Yaml.list(it) },
                "tier" to doc.tier,
                "hold" to if (doc.hold) "true" else null,
                "added" to added.format(DateTimeFormatter.ISO_OFFSET_DATE_TIME),
                "filed" to doc.filed?.format(DateTimeFormatter.ISO_OFFSET_DATE_TIME),
                "source" to doc.source,
                "mail_from" to doc.mailFrom,
                "mail_subject" to doc.mailSubject?.let { Yaml.str(it) },
                "pages" to if (isPdf && bytes != null) Pdf.pageCount(bytes).toString() else null,
                "lang" to Yaml.list(listOf(doc.lang)),
                // An image whose text is in its notes file, as chiro's OCR leaves it.
                "ocr" to if (extractedText(doc) != null) "true" else null,
                "signed" to if (doc.kind == Kind.SIGNED_PDF) "true" else null,
                "flags" to doc.flags.takeIf { it.isNotEmpty() }?.let { Yaml.list(it) },
                "status" to if (doc.place == Place.INBOX) "inbox" else null,
            ) + doc.suggestion?.let { suggestion(it) }.orEmpty() +
                doc.trashedAt?.let { trashed(doc, it) }.orEmpty() +
                listOf("sample" to doc.key)
        return Yaml.frontmatter(entries)
    }

    /** Flat `suggested_*` keys, so Obsidian shows each as a property. */
    private fun suggestion(s: Suggestion): List<Pair<String, String?>> =
        listOf(
            "suggested_path" to Yaml.quoted(scheme.idPath(s.path)),
            "suggested_title" to Yaml.str(s.title),
            "suggested_date" to s.date.toString(),
            "suggested_correspondent" to s.correspondent?.let { Yaml.str(it) },
            "suggested_type" to s.type,
            "suggested_tags" to s.tags.takeIf { it.isNotEmpty() }?.let { Yaml.list(it) },
        )

    private fun trashed(
        doc: Doc,
        at: OffsetDateTime,
    ): List<Pair<String, String?>> =
        listOf(
            "trashed_at" to at.format(DateTimeFormatter.ISO_OFFSET_DATE_TIME),
            "trashed_from" to Yaml.quoted(scheme.idPath(doc.id!!)),
            "trashed_by" to "user",
            "trashed_plan" to deterministicUlid(at.toInstant(), "plan:${doc.key}"),
        )

    private fun notesBody(
        doc: Doc,
        file: String,
    ): String =
        buildString {
            append("![[").append(file).append("]]\n\n## Notes\n")
            doc.note?.let { append(it).append('\n') }
            extractedText(doc)?.let { append("\n## Extracted text\n").append(it.trim()).append('\n') }
        }

    /** An image's text as chiro's OCR would have put it in the notes file; none yet in the inbox. */
    private fun extractedText(doc: Doc): String? =
        when (val body = doc.body) {
            is Receipt -> body.lines.joinToString("\n")
            is Certificate -> (listOf(body.heading) + body.lines).joinToString("\n")
            is IdCard -> body.fields.joinToString("\n") { (label, value) -> "$label: $value" }
            else -> null
        }?.takeIf { doc.place != Place.INBOX }

    private fun defaultAdded(doc: Doc): OffsetDateTime =
        when (doc.source) {
            "import" -> OffsetDateTime.of(2026, 11, 25, 20, 15, 0, 0, zone.rules.getOffset(IMPORT_INSTANT))
            else ->
                doc.date
                    .plusDays(2)
                    .atTime(LocalTime.of(18, 30))
                    .atZone(zone)
                    .toOffsetDateTime()
        }

    private fun folderNote(
        path: String,
        tier: String?,
        text: String?,
        ocrOff: Boolean = false,
        searchMetadata: Boolean = false,
        injectionPatterns: Boolean = false,
    ) {
        val name = path.substringAfterLast('/')
        val frontmatter =
            Yaml.frontmatter(
                listOf(
                    "chiro" to "0",
                    "tier" to tier,
                    "ocr" to if (ocrOff) "off" else null,
                    "search" to if (searchMetadata) "metadata" else null,
                    "injection" to if (injectionPatterns) "patterns" else null,
                ),
            )
        text("$path/$name.md", frontmatter + "# $name\n" + (text?.let { "\n$it\n" } ?: ""))
    }

    private fun text(
        path: String,
        content: String,
    ) = bytes(path, Normalizer.normalize(content, Normalizer.Form.NFC).toByteArray())

    private fun bytes(
        path: String,
        content: ByteArray,
    ) {
        val target = root.resolve(Normalizer.normalize(path, Normalizer.Form.NFC))
        target.parent.createDirectories()
        target.writeBytes(content)
        files++
    }

    private fun clients(): String {
        val created = OffsetDateTime.of(2026, 12, 10, 19, 2, 0, 0, zone.rules.getOffset(IMPORT_INSTANT))
        return """
            |chiro: 0
            |clients:
            |  - id: ${deterministicUlid(created.toInstant(), "client:claude-desktop")}
            |    name: Claude Desktop (Laptop)
            |    trust: cloud
            |    tier_limit: open
            |    write_mode: none
            |    token_sha256: ${sha256Hex("sample-token-claude-desktop".toByteArray())}
            |    created: ${created.format(DateTimeFormatter.ISO_OFFSET_DATE_TIME)}
            |  - id: ${deterministicUlid(created.plusDays(3).toInstant(), "client:local-agent")}
            |    name: Lokaler Agent (Ollama)
            |    trust: local
            |    tier_limit: redacted
            |    write_mode: approve
            |    add_to_inbox: true
            |    token_sha256: ${sha256Hex("sample-token-local-agent".toByteArray())}
            |    created: ${created.plusDays(3).format(DateTimeFormatter.ISO_OFFSET_DATE_TIME)}
            |  - id: ${deterministicUlid(created.plusDays(4).toInstant(), "client:classifier")}
            |    name: Cloud classifier (Claude Haiku)
            |    kind: classifier
            |    trust: cloud
            |    model: claude-haiku-5-5
            |    active: false
            |    excerpt: true
            |    redact: ["${Persona.me.name}", "${Persona.lea.name}"]
            |    created: ${created.plusDays(4).format(DateTimeFormatter.ISO_OFFSET_DATE_TIME)}
            |  - id: ${deterministicUlid(created.plusDays(5).toInstant(), "client:chat")}
            |    name: Claude (Chat)
            |    kind: chat
            |    trust: cloud
            |    tier_limit: ask
            |    write_mode: approve
            |    provider: anthropic
            |    model: claude-opus-5-5
            |    created: ${created.plusDays(5).format(DateTimeFormatter.ISO_OFFSET_DATE_TIME)}
            |
            """.trimMargin()
    }

    private fun mirrors(): String {
        val created = OffsetDateTime.of(2026, 12, 11, 8, 30, 0, 0, zone.rules.getOffset(IMPORT_INSTANT))
        return """
            |chiro: 0
            |mirrors:
            |  - name: pcloud
            |    tier_limit: open
            |    areas: all
            |    active: true
            |    sync_tool: pcloud
            |    created: ${created.format(DateTimeFormatter.ISO_OFFSET_DATE_TIME)}
            |  - name: syncthing-laptop
            |    tier_limit: ask
            |    areas: ["10-19", "50-59", "60-69"]
            |    active: true
            |    sync_tool: syncthing
            |    created: ${created.plusMinutes(5).format(DateTimeFormatter.ISO_OFFSET_DATE_TIME)}
            |
            """.trimMargin()
    }

    companion object {
        private val IMPORT_INSTANT = java.time.Instant.parse("2026-11-25T19:15:00Z")

        /** Builds a file name as chiro does. */
        fun fileName(doc: Doc): String {
            val title = listOfNotNull(doc.correspondent?.let { "$it -" }, doc.title).joinToString(" ")
            var base = "${doc.date} $title".map { if (it in FORBIDDEN || it.code < 32) '-' else it }.joinToString("")
            base = Normalizer.normalize(base, Normalizer.Form.NFC).trim(' ', '.')
            if (base.length > 100) base = base.take(99).trimEnd(' ', '.', '-') + "…"
            return "$base.${doc.kind.extension}"
        }

        /** Not allowed on Windows, plus what breaks Obsidian links. */
        private const val FORBIDDEN = "\\/:*?\"<>|#^[]"

        /** Where [POLICIES] gets the starter scheme's rules. */
        private const val RULES = "rules: []"

        private val POLICIES =
            """
            chiro: 0
            default_tier: redacted

            tiers:
              - id: open
                name: Open
                local: full
                cloud: full
              - id: redacted
                name: Redacted
                local: full
                cloud: redacted
                reveal: none              # approve: a client may ask to see a value in clear
              - id: ask
                name: Ask
                local: approve
                cloud: approve_redacted
                reveal: none
              - id: sealed
                name: Sealed
                local: deny
                cloud: deny

            $RULES

            ask_search_metadata: minimal   # minimal: id, type, date, folder | title: and its title | full
            ask_search: text

            trash:
              retention_days: 30

            bulk_brake:
              documents: 50
              kilobytes: 2048
              reveals: 10                 # requests to see redacted values in clear

            """.trimIndent()
    }
}

object Yaml {
    private val plain = Regex("^[\\p{L}][\\p{L}\\p{N} .,()&'/+_–-]*[\\p{L}\\p{N}.)]$")
    private val reserved = setOf("true", "false", "yes", "no", "on", "off", "y", "n", "null")

    fun str(value: String): String =
        if (plain.matches(value) &&
            value.lowercase() !in reserved
        ) {
            value
        } else {
            quoted(value)
        }

    fun quoted(value: String): String = "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\""

    fun list(items: List<String>): String = items.joinToString(", ", "[", "]") { str(it) }

    fun frontmatter(entries: List<Pair<String, String?>>): String =
        buildString {
            append("---\n")
            entries.forEach { (key, value) ->
                if (value != null) append(key).append(": ").append(value).append('\n')
            }
            append("---\n")
        }
}
