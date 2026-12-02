package chiro.cli

import chiro.core.vault.FileNames
import com.github.ajalt.clikt.core.CliktError
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.io.RandomAccessFile
import java.net.InetAddress
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.time.Duration
import java.util.HexFormat
import kotlin.io.path.isRegularFile
import kotlin.io.path.name

/**
 * `chiro import <folder> --server <url>`: the same import, through the server's import
 * session API, from a laptop. The folder is only read. The key comes from the web app: this prints
 * a code, you type it there, and the key lives in this process alone, for this run.
 */
internal class RemoteImport(
    server: String,
    private val echo: (String) -> Unit,
    private val sleep: (Long) -> Unit = { Thread.sleep(it) },
) {
    private val base =
        server.trimEnd('/').let {
            if (it.startsWith("http://") ||
                it.startsWith("https://")
            ) {
                it
            } else {
                "http://$it"
            }
        }
    private val http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build()
    private var key: String? = null

    /** One file to send: its NFC path below the folder, size and SHA-256, and where it is on disk. */
    data class Local(
        val path: String,
        val size: Long,
        val sha256: String,
        val file: Path,
    )

    fun run(
        source: Path,
        mappingYaml: String?,
        dryRun: Boolean,
        ocr: Boolean,
        cloud: Boolean,
        /** When the import makes the server's vault: `source` or `starter`. */
        structure: String? = null,
        /** When the import makes the server's vault: `de` or `en`. */
        language: String? = null,
    ) {
        connect()
        echo("Reading $source …")
        val files = scan(source)
        if (files.isEmpty()) {
            throw CliktError(
                "$source has no files to import (hidden files are left out).",
                statusCode = 2,
            )
        }
        echo("${plural(files.size, "file")}, ${mb(files.distinctBy { it.sha256 }.sumOf { it.size })}.")
        val digest = digestOf(files)
        val name =
            source
                .toAbsolutePath()
                .normalize()
                .fileName
                ?.toString() ?: "import"
        // The same folder again (an upload that broke off): its session, and only what it lacks.
        val existing =
            get("/api/imports").jsonArray.map { it.jsonObject }.firstOrNull {
                it.str("digest") == digest && it.str("state") == "open"
            }
        val id =
            existing?.str("id")?.also { echo("Resuming the upload of ${existing.str("created")}.") }
                ?: send("POST", "/api/imports", buildJsonObject { put("name", name) }).jsonObject.str("id")!!
        val manifest =
            buildJsonObject {
                put(
                    "files",
                    buildJsonArray {
                        files.forEach { f ->
                            add(
                                buildJsonObject {
                                    put("path", f.path)
                                    put("size", f.size)
                                    put("sha256", f.sha256)
                                },
                            )
                        }
                    },
                )
            }
        val status = send("PUT", "/api/imports/$id/manifest", manifest).jsonObject
        upload(id, status, files)
        val mapping =
            buildJsonObject {
                mappingYaml?.let { put("yaml", it) }
                structure?.let { put("structure", it) }
                language?.let { put("language", it) }
            }
        val preview = send("POST", "/api/imports/$id/preview", mapping).jsonObject
        show(preview)
        if (preview["errors"]?.jsonArray?.isNotEmpty() == true) {
            throw CliktError(
                "The mapping is not right; nothing was imported. The upload stays for a day: run again to resume.",
                statusCode = 2,
            )
        }
        if (dryRun) {
            send("DELETE", "/api/imports/$id", null)
            echo("Dry run: nothing imported; the staged upload is deleted.")
            return
        }
        val start =
            buildJsonObject {
                mappingYaml?.let { put("yaml", it) }
                put("ocr", ocr)
                put("cloud", cloud)
                structure?.let { put("structure", it) }
                language?.let { put("language", it) }
            }
        send("POST", "/api/imports/$id/start", start)
        follow(id)
    }

    /** Asks the server for a key: shows the code, waits until you type it into the web app. */
    private fun connect() {
        val host = runCatching { InetAddress.getLocalHost().hostName }.getOrDefault("laptop")
        val c =
            send(
                "POST",
                "/api/cli/connect",
                buildJsonObject {
                    put("name", "chiro import on $host")
                },
                auth = false,
            ).jsonObject
        val code = c.str("code")!!
        echo("")
        echo("Open ${c.str("url")} in a browser that is signed in to chiro, and enter the code")
        echo("")
        echo("    $code")
        echo("")
        echo("It is valid for ten minutes. Waiting …")
        val interval = (c["interval"]?.jsonPrimitive?.intOrNull ?: 3) * 1000L
        val poll = buildJsonObject { put("poll", c.str("poll")) }
        while (true) {
            sleep(interval)
            val response = raw("POST", "/api/cli/token", poll.toString(), auth = false)
            when (response.statusCode()) {
                202 -> continue
                200 -> {
                    key = Json.parseToJsonElement(response.body()).jsonObject.str("key")
                    echo("Connected: an import key for 12 hours, kept in this process only.")
                    return
                }
                else -> throw CliktError("Not connected: ${error(response)}", statusCode = 1)
            }
        }
    }

    private fun upload(
        id: String,
        status: JsonObject,
        files: List<Local>,
    ) {
        val missing = status["missing"]?.jsonArray?.map { it.jsonObject }.orEmpty()
        if (missing.isEmpty()) {
            echo("The server has every file already.")
            return
        }
        val byHash = files.associateBy { it.sha256 }
        val total =
            missing.sumOf {
                (it["size"]!!.jsonPrimitive.longOrNull ?: 0) -
                    (it["received"]!!.jsonPrimitive.longOrNull ?: 0)
            }
        var sent = 0L
        var shown = -1L
        echo("Uploading ${missing.size} file(s), ${mb(total)} …")
        for (blob in missing) {
            val sha = blob.str("sha256")!!
            val size = blob["size"]!!.jsonPrimitive.longOrNull ?: 0
            var offset = blob["received"]!!.jsonPrimitive.longOrNull ?: 0
            val local = byHash[sha] ?: continue
            RandomAccessFile(local.file.toFile(), "r").use { file ->
                while (offset < size) {
                    val length = minOf(CHUNK.toLong(), size - offset).toInt()
                    val bytes = ByteArray(length)
                    file.seek(offset)
                    file.readFully(bytes)
                    val response = rawBytes("/api/imports/$id/blobs/$sha?offset=$offset", bytes)
                    if (response.statusCode() !=
                        200
                    ) {
                        throw CliktError("Upload of ${local.path} failed: ${error(response)}", statusCode = 1)
                    }
                    offset =
                        Json
                            .parseToJsonElement(response.body())
                            .jsonObject["received"]!!
                            .jsonPrimitive.longOrNull
                            ?: (offset + length)
                    sent += length
                    val tenth = if (total == 0L) 10 else sent * 10 / total
                    if (tenth != shown) {
                        shown = tenth
                        echo("  ${mb(sent)} of ${mb(total)}")
                    }
                }
            }
        }
    }

    private fun show(p: JsonObject) {
        // A server without a vault yet: the import makes it.
        (p["newVault"] as? JsonObject)?.let { v ->
            val categories = v.int("categories")
            echo(
                if (v.str("from") == "source") {
                    "The server has no vault yet: the import makes it from this folder's Johnny.Decimal folders " +
                        "($categories ${if (categories == 1) "category" else "categories"})."
                } else {
                    "The server has no vault yet: the import makes it from the starter structure" +
                        (if (categories == 0) ", since this folder has no Johnny.Decimal folders." else ".")
                },
            )
        }
        val targets = p["targets"]?.jsonArray?.map { it.jsonObject }.orEmpty()
        echo("${p.int("files")} file(s) to import, ${p["skipped"]?.jsonObject?.size ?: 0} skipped.")
        targets.forEach { t ->
            echo(
                "  ${t.int(
                    "files",
                ).toString().padStart(4)}  ${t.str("folder")}${if (t.bool("newFolder")) "  (new ID folder)" else ""}",
            )
        }
        val skipped = p["skipped"]?.jsonObject?.entries.orEmpty()
        skipped.groupBy({ it.value.jsonPrimitive.content }, { it.key }).forEach { (why, list) ->
            echo("Skipped, $why: ${list.size}")
        }
        val inbox = p.int("inbox")
        if (inbox > 0) echo("Inbox: $inbox file(s), ${p.int("inboxWithFolder")} with a suggested folder.")
        val ocr = p["ocr"]?.jsonArray?.size ?: 0
        if (ocr > 0) echo("OCR: $ocr file(s), ${p.int("ocrPages")} page(s); the server OCRs them while it plans.")
        p["settings"]?.jsonArray?.map { it.jsonObject }?.forEach { s ->
            echo(
                "Folder note of ${s.str(
                    "folder",
                )}: ${s.str("settings")}${s.str("writes")?.let { " (writes $it)" } ?: " (set already)"}",
            )
        }
        p["warnings"]?.jsonArray?.forEach { echo("  ! ${it.jsonPrimitive.content}") }
        p["errors"]?.jsonArray?.forEach { echo("  ✗ ${it.jsonPrimitive.content}") }
    }

    private fun follow(id: String) {
        echo("Importing on the server …")
        var last = ""
        while (true) {
            sleep(2000)
            val s = get("/api/imports/$id").jsonObject
            val job = s["job"]?.takeIf { it !is JsonNull }?.jsonObject
            val line =
                job?.let {
                    "  ${it.str(
                        "state",
                    )}: ${it.int("done")}/${it.int("total")} ${it.str("current") ?: ""}".trimEnd()
                }
                    ?: "  ${s.str("state")}"
            if (line != last) {
                echo(line)
                last = line
            }
            when (s.str("state")) {
                "proposed" -> {
                    job?.get("errors")?.jsonArray?.forEach { echo("  ! ${it.jsonPrimitive.content}") }
                    echo(s.str("message") ?: "Done.")
                    echo("Review and apply them in the web app: $base/plans")
                    return
                }
                "failed" -> throw CliktError(
                    "The import failed: ${s.str("message") ?: job?.str("message")}",
                    statusCode = 1,
                )
            }
        }
    }

    private fun get(path: String): JsonElement = send("GET", path, null)

    private fun send(
        method: String,
        path: String,
        body: JsonElement?,
        auth: Boolean = true,
    ): JsonElement {
        val response = raw(method, path, body?.toString(), auth)
        if (response.statusCode() !in 200..299) throw CliktError(refused(response), statusCode = 1)
        return Json.parseToJsonElement(response.body())
    }

    private fun raw(
        method: String,
        path: String,
        body: String?,
        auth: Boolean = true,
    ): HttpResponse<String> {
        val builder =
            HttpRequest
                .newBuilder(URI.create(base + path))
                .timeout(Duration.ofMinutes(2))
                .header("Accept", "application/json")
        if (auth) key?.let { builder.header("Authorization", "Bearer $it") }
        if (body != null) builder.header("Content-Type", "application/json")
        builder.method(
            method,
            body?.let { HttpRequest.BodyPublishers.ofString(it) } ?: HttpRequest.BodyPublishers.noBody(),
        )
        return try {
            http.send(builder.build(), HttpResponse.BodyHandlers.ofString())
        } catch (e: java.io.IOException) {
            throw unreachable(e)
        }
    }

    /** A server that does not answer: say whether the address or the server is the likely cause. */
    private fun unreachable(e: java.io.IOException) =
        CliktError(
            "Cannot reach $base${e.message?.let { " ($it)" }.orEmpty()}. Is the address right, and is chiro " +
                "running there?",
            statusCode = 1,
        )

    private fun rawBytes(
        path: String,
        bytes: ByteArray,
    ): HttpResponse<String> {
        val request =
            HttpRequest
                .newBuilder(URI.create(base + path))
                .timeout(Duration.ofMinutes(5))
                .header("Authorization", "Bearer $key")
                .header("Content-Type", "application/octet-stream")
                .PUT(HttpRequest.BodyPublishers.ofByteArray(bytes))
                .build()
        return try {
            http.send(request, HttpResponse.BodyHandlers.ofString())
        } catch (e: java.io.IOException) {
            throw unreachable(e)
        }
    }

    companion object {
        private const val CHUNK = 8 shl 20

        /** Every file below [source] but hidden ones, with its NFC path, size and SHA-256. */
        fun scan(source: Path): List<Local> {
            val out = mutableListOf<Local>()
            Files.walk(source).use { paths ->
                paths.filter { it.isRegularFile() }.forEach { file ->
                    val relative = source.relativize(file)
                    if (relative.any { it.name.startsWith(".") }) return@forEach
                    out += Local(FileNames.nfc(relative.joinToString("/")), Files.size(file), sha256(file), file)
                }
            }
            return out.sortedBy { it.path }
        }

        /** As the server computes it: sorted lines of path, size and hash. */
        fun digestOf(files: List<Local>): String =
            sha256Text(files.sortedBy { it.path }.joinToString("\n") { "${it.path}\t${it.size}\t${it.sha256}" })

        private fun sha256(file: Path): String {
            val digest = MessageDigest.getInstance("SHA-256")
            Files.newInputStream(file).use { input ->
                val buffer = ByteArray(1 shl 16)
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    digest.update(buffer, 0, n)
                }
            }
            return HexFormat.of().formatHex(digest.digest())
        }

        private fun sha256Text(text: String) =
            HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8)))

        private fun mb(bytes: Long) =
            if (bytes <
                1_048_576
            ) {
                "${(bytes + 1023) / 1024} KB"
            } else {
                "%.1f MB".format(
                    java.util.Locale.ROOT,
                    bytes / 1_048_576.0,
                )
            }

        private fun error(response: HttpResponse<String>): String =
            runCatching { Json.parseToJsonElement(response.body()).jsonObject.str("error") }.getOrNull()
                ?: "HTTP ${response.statusCode()}"

        /** Why the server said no, in words: a sign-in it wants, or its own reason. */
        private fun refused(response: HttpResponse<String>): String =
            when (response.statusCode()) {
                401, 403 ->
                    "The server refused the import (not signed in). Run the command again and enter the code in " +
                        "the web app."
                else -> "The server refused the import: ${error(response)}"
            }

        private fun JsonObject.str(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull

        private fun JsonObject.int(key: String): Int = (this[key] as? JsonPrimitive)?.intOrNull ?: 0

        private fun JsonObject.bool(key: String): Boolean = (this[key] as? JsonPrimitive)?.content == "true"
    }
}
