package chiro.core.config

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText

/**
 * `settings.json` in chiro's data folder: the one file for this server's settings. Each part of it
 * (`backup`, `ai`) belongs to one store; a store that writes its part leaves every other part as
 * it is. One lock for the whole process, so two stores never write over each other.
 */
object SettingsFile {
    private val json = Json { prettyPrint = true }
    private val lock = Any()

    /** The whole file; empty when there is none, or it is not a JSON object. */
    fun read(file: Path): JsonObject =
        synchronized(lock) {
            file
                .takeIf { it.exists() }
                ?.let { runCatching { json.parseToJsonElement(it.readText()) as? JsonObject }.getOrNull() }
                ?: JsonObject(emptyMap())
        }

    /** The part [key], or null when the file has none. */
    fun part(
        file: Path,
        key: String,
    ): JsonElement? = read(file)[key]

    /** Writes [value] as the part [key], every other part as it was. */
    fun write(
        file: Path,
        key: String,
        value: JsonElement,
    ) {
        synchronized(lock) {
            val next = JsonObject(read(file) + (key to value))
            Files.createDirectories(file.parent)
            val temp = file.resolveSibling(".${file.fileName}.tmp")
            temp.writeText(json.encodeToString(JsonObject.serializer(), next))
            Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        }
    }
}
