package chiro.core.vault

import io.github.optimumcode.json.schema.FormatBehavior
import io.github.optimumcode.json.schema.JsonSchema
import io.github.optimumcode.json.schema.JsonSchemaLoader
import io.github.optimumcode.json.schema.SchemaOption
import io.github.optimumcode.json.schema.ValidationError
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.snakeyaml.engine.v2.api.Load
import org.snakeyaml.engine.v2.api.LoadSettings
import kotlin.io.path.readText

/**
 * Checks what the vault says against the JSON schemas in `docs/vault-format/schemas/`,
 * bundled with chiro: the frontmatter of every notes file and of every Markdown document that
 * carries chiro's (`chiro:`), every folder note, and `policies.yaml`, `mirrors.yaml` and
 * `clients.yaml`. Formats (`date`, `date-time`) are checked too. Unknown keys pass, as the format
 * wants.
 */
class SchemaCheck {
    enum class Schema(
        val file: String,
    ) {
        NOTES("notes-file.schema.json"),
        FOLDER_NOTE("folder-note.schema.json"),
        POLICIES("policies.schema.json"),
        MIRRORS("mirrors.schema.json"),
        CLIENTS("clients.schema.json"),
    }

    private val schemas: Map<Schema, JsonSchema> =
        Schema.entries.associateWith { schema ->
            val text =
                SchemaCheck::class.java.getResource("/chiro/schemas/${schema.file}")?.readText()
                    ?: error("${schema.file} is not on the classpath")
            JsonSchemaLoader
                .create()
                .withSchemaOption(SchemaOption.FORMAT_BEHAVIOR_OPTION, FormatBehavior.ANNOTATION_AND_ASSERTION)
                .fromDefinition(text)
        }

    /** What in [data] breaks [schema], one line each: where, and why. Empty when it passes. */
    fun check(
        schema: Schema,
        data: Any?,
    ): List<String> {
        val errors = mutableListOf<ValidationError>()
        schemas.getValue(schema).validate(toJson(data)) { errors += it }
        return errors
            .map { error ->
                val at = error.objectPath.toString().ifEmpty { "/" }
                "$at: ${error.message}"
            }.distinct()
    }

    /** Every schema violation in [snapshot], as `chiro doctor` lists them. */
    fun problems(snapshot: VaultSnapshot): List<Problem> {
        val found = mutableListOf<Problem>()

        fun report(
            path: String,
            errors: List<String>,
        ) {
            if (errors.isEmpty()) return
            val shown = errors.take(SHOWN).joinToString("; ")
            val more = if (errors.size > SHOWN) "; and ${errors.size - SHOWN} more" else ""
            found += Problem(Problem.Code.SCHEMA_VIOLATION, path, "$shown$more")
        }
        for (document in snapshot.documents) {
            val notes = document.notesPath ?: continue
            // A Markdown note of your own, without chiro's frontmatter, is valid as it is.
            if (document.kind == Document.Kind.MARKDOWN && "chiro" !in document.meta.raw) continue
            report(notes, check(Schema.NOTES, document.meta.raw))
        }
        for (note in snapshot.folderNotes.values) report(note.path, check(Schema.FOLDER_NOTE, note.raw))
        for (path in snapshot.systemFiles) {
            val schema = SYSTEM_FILES[path.substringAfterLast('/')] ?: continue
            if (path.count { it == '/' } != 2) continue
            val data =
                try {
                    Load(LoadSettings.builder().build()).loadFromString(snapshot.root.resolve(path).readText())
                } catch (e: Exception) {
                    found +=
                        Problem(
                            Problem.Code.SCHEMA_VIOLATION,
                            path,
                            "not valid YAML: ${e.message?.lineSequence()?.first()}",
                        )
                    continue
                }
            report(path, check(schema, data))
        }
        return found
    }

    companion object {
        /** How many violations one problem names. */
        private const val SHOWN = 3

        private val SYSTEM_FILES =
            mapOf(
                "policies.yaml" to Schema.POLICIES,
                "mirrors.yaml" to Schema.MIRRORS,
                "clients.yaml" to Schema.CLIENTS,
            )

        /** YAML's values (snakeyaml-engine, YAML 1.2 core schema) as JSON. */
        fun toJson(value: Any?): JsonElement =
            when (value) {
                null -> JsonNull
                is Boolean -> JsonPrimitive(value)
                is Number -> JsonPrimitive(value)
                is String -> JsonPrimitive(value)
                is Map<*, *> -> JsonObject(value.entries.associate { (k, v) -> k.toString() to toJson(v) })
                is Iterable<*> -> JsonArray(value.map { toJson(it) })
                is ByteArray -> JsonPrimitive(value.decodeToString())
                else -> JsonPrimitive(value.toString())
            }
    }
}
