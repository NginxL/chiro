package chiro.server

import chiro.core.init.VaultInitializer
import chiro.core.knownsecrets.KnownSecretsSource
import chiro.core.service.VaultService
import chiro.server.web.ImportSessions
import chiro.server.web.Jobs
import io.ktor.client.request.header
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat
import java.util.concurrent.AbstractExecutorService
import java.util.concurrent.TimeUnit
import kotlin.io.path.createDirectories
import kotlin.io.path.createTempDirectory
import kotlin.io.path.exists
import kotlin.io.path.isDirectory
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A new vault from an import: the preview on a scratch vault, the vault made on start. */
class SetupImportTest {
    private val root = createTempDirectory("chiro-setup-import")
    private val vault: Path = root.resolve("vault")
    private val staging = root.resolve("imports")

    @AfterTest
    fun cleanUp() {
        root.toFile().deleteRecursively()
    }

    private suspend fun ApplicationTestBuilder.start(
        importFolder: Path? = null,
        jobs: Jobs = Jobs(),
    ): VaultService {
        val service = VaultService(vault).also { it.sync() }
        application {
            chiroModule(
                service,
                ocrTools = null,
                piiDetector = null,
                secrets = KnownSecretsSource.NONE,
                importsRoot = staging,
                onSetupLink = {},
                importFolder = importFolder,
                jobs = jobs,
            )
        }
        startApplication()
        return service
    }

    private fun sha(bytes: ByteArray) = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))

    /** Invented files: one in a Johnny.Decimal tree, one loose. */
    private val files =
        listOf(
            "10 Geld/11 Konten/11.01 Musterbank/2026-02-03 Kontoauszug.txt" to
                "Kontoauszug Nummer 7 der Musterbank, Februar 2026.",
            "Lose Blätter/notiz.txt" to "Eine Notiz ohne festen Platz.",
        )

    /** Uploads [files] into a new session; its id. */
    private suspend fun OwnerBrowser.upload(): String {
        val id = postJson("/api/imports", """{"name":"Altes Archiv"}""").str("id")!!
        val manifest =
            files.joinToString(",", """{"files":[""", "]}") { (path, text) ->
                val bytes = text.toByteArray()
                """{"path":${JsonPrimitive(path)},"size":${bytes.size},"sha256":"${sha(bytes)}"}"""
            }
        OwnerBrowser.parsed(put("/api/imports/$id/manifest", manifest))
        for ((_, text) in files) {
            val bytes = text.toByteArray()
            val answer =
                client.put("/api/imports/$id/blobs/${sha(bytes)}?offset=0") {
                    header("X-Chiro-CSRF", csrf)
                    contentType(ContentType.Application.OctetStream)
                    setBody(bytes)
                }
            assertEquals(HttpStatusCode.OK, answer.status)
        }
        return id
    }

    private suspend fun OwnerBrowser.waitFor(id: String): JsonObject {
        repeat(100) {
            val s = json("/api/imports/$id").obj
            if (s.str("state") == "proposed" || s.str("state") == "failed") return s
            Thread.sleep(100)
        }
        return json("/api/imports/$id").obj
    }

    /** Every file of [dir] below it, `.chiro/` left out. */
    private fun files(dir: Path): List<String> =
        Files.walk(dir).use { paths ->
            paths
                .filter { Files.isRegularFile(it) && !dir.relativize(it).startsWith(".chiro") }
                .map { dir.relativize(it).toString() }
                .sorted()
                .toList()
        }

    @Test
    fun `an upload previews on a scratch vault and makes the vault from its Johnny Decimal folders on start`() =
        testApplication {
            val service = start()
            val owner = signedIn(vault)
            val id = owner.upload()

            val preview = owner.postJson("/api/imports/$id/preview").obj
            val made = preview["newVault"]!!.obj
            assertEquals("source", made.str("from"))
            assertEquals("1", made["categories"]!!.jsonPrimitive.content)
            assertEquals("de", made.str("language"))
            assertTrue(
                "10-19 Geld/11 Konten/11.01 Musterbank" in preview["targets"]!!.jsonArray.map { it.str("folder") },
            )
            // The preview wrote nothing into the vault folder.
            assertTrue(VaultInitializer.isBlank(vault))
            // The starter structure instead, in English: the source's folders go to the inbox then.
            val starter = owner.postJson("/api/imports/$id/preview", """{"structure":"starter","language":"en"}""").obj
            assertEquals("starter", starter["newVault"]!!.obj.str("from"))
            assertEquals("en", starter["newVault"]!!.obj.str("language"))
            assertEquals(
                HttpStatusCode.BadRequest,
                owner.post("/api/imports/$id/preview", """{"language":"fr"}""").status,
            )

            owner.postJson("/api/imports/$id/start", """{"ocr":false,"cloud":false}""")
            assertTrue(VaultInitializer.isVault(vault))
            assertTrue(vault.resolve("10-19 Geld/11 Konten/11.01 Musterbank").isDirectory())
            assertTrue(vault.resolve("00-09 System/02 Eingang").isDirectory())
            assertEquals(
                "ready",
                owner
                    .json("/api/session")
                    .obj["setup"]!!
                    .obj
                    .str("vault"),
            )
            // The setup made it: the Overview shows the checklist.
            assertEquals(
                "true",
                owner
                    .json("/api/setup")
                    .obj["card"]!!
                    .jsonPrimitive.content,
            )
            val done = owner.waitFor(id)
            assertEquals("proposed", done.str("state"), done.toString())
            val plans = done["plans"]!!.jsonArray.map { it.jsonPrimitive.content }
            plans.forEach { owner.postJson("/api/plans/$it/apply") }
            service.sync()
            val inFolder = files(vault.resolve("10-19 Geld/11 Konten/11.01 Musterbank"))
            assertTrue(inFolder.any { it.endsWith("Kontoauszug.txt") }, inFolder.toString())

            // A second import goes into the vault as it is: structure and language no longer apply.
            val again = owner.upload()
            assertEquals(
                HttpStatusCode.BadRequest,
                owner.post("/api/imports/$again/preview", """{"structure":"starter"}""").status,
            )
            assertNull(owner.postJson("/api/imports/$again/preview").obj["newVault"]?.takeIf { it is JsonObject })
        }

    @Test
    fun `a folder without Johnny Decimal folders makes the starter structure, and source is refused for it`() =
        testApplication {
            start()
            val owner = signedIn(vault)
            val id = owner.postJson("/api/imports", """{"name":"Scans"}""").str("id")!!
            val bytes = "Ein Brief ohne Ordner.".toByteArray()
            OwnerBrowser.parsed(
                owner.put(
                    "/api/imports/$id/manifest",
                    """{"files":[{"path":"brief.txt","size":${bytes.size},"sha256":"${sha(bytes)}"}]}""",
                ),
            )
            owner.client.put("/api/imports/$id/blobs/${sha(bytes)}?offset=0") {
                header("X-Chiro-CSRF", owner.csrf)
                contentType(ContentType.Application.OctetStream)
                setBody(bytes)
            }
            val preview = owner.postJson("/api/imports/$id/preview").obj
            assertEquals("starter", preview["newVault"]!!.obj.str("from"))
            assertEquals("0", preview["newVault"]!!.obj["categories"]!!.jsonPrimitive.content)
            assertEquals(
                HttpStatusCode.BadRequest,
                owner.post("/api/imports/$id/preview", """{"structure":"source"}""").status,
            )
            assertTrue(VaultInitializer.isBlank(vault))
        }

    @Test
    fun `the server's import folder is read where it is, and stays as it was`() =
        testApplication {
            val source = root.resolve("import")
            for ((path, text) in files) {
                source.resolve(path).also { it.parent.createDirectories() }.writeText(text)
            }
            val before = files(source)
            start(importFolder = source)
            val owner = signedIn(vault)
            assertEquals(source.toString(), owner.json("/api/imports/folder").str("path"))

            val session = owner.postJson("/api/imports", """{"source":"server"}""").obj
            val id = session.str("id")!!
            assertEquals("true", session["server"]!!.jsonPrimitive.content)
            // Nothing to upload into it.
            assertEquals(HttpStatusCode.Conflict, owner.put("/api/imports/$id/manifest", """{"files":[]}""").status)

            val preview = owner.postJson("/api/imports/$id/preview").obj
            assertEquals("2", preview["files"]!!.jsonPrimitive.content)
            assertEquals("source", preview["newVault"]!!.obj.str("from"))
            owner.postJson("/api/imports/$id/start", """{"ocr":false,"cloud":false}""")
            val done = owner.waitFor(id)
            assertEquals("proposed", done.str("state"), done.toString())
            done["plans"]!!.jsonArray.forEach { owner.postJson("/api/plans/${it.jsonPrimitive.content}/apply") }

            // Ending the session deletes nothing of the folder it read.
            owner.json("/api/imports")
            assertFalse(staging.resolve(id).exists())
            assertEquals(before, files(source))
            assertEquals(files.first().second, source.resolve(files.first().first).readText())
        }

    @Test
    fun `an import done before its start is answered stays proposed`() =
        testApplication {
            val source = root.resolve("import")
            for ((path, text) in files) {
                source.resolve(path).also { it.parent.createDirectories() }.writeText(text)
            }
            // The job runs within the start, as a small import on a busy server may finish first.
            start(importFolder = source, jobs = Jobs(AtOnce()))
            val owner = signedIn(vault)
            val id = owner.postJson("/api/imports", """{"source":"server"}""").str("id")!!
            owner.postJson("/api/imports/$id/start", """{"ocr":false,"cloud":false}""")
            val now = owner.json("/api/imports/$id").obj
            assertEquals("proposed", now.str("state"), now.toString())
        }

    /** Runs each job at once, on the thread that starts it. */
    private class AtOnce : AbstractExecutorService() {
        @Volatile private var down = false

        override fun execute(command: Runnable) = command.run()

        override fun shutdown() {
            down = true
        }

        override fun shutdownNow(): MutableList<Runnable> {
            down = true
            return mutableListOf()
        }

        override fun isShutdown() = down

        override fun isTerminated() = down

        override fun awaitTermination(
            timeout: Long,
            unit: TimeUnit,
        ) = true
    }

    @Test
    fun `an import folder inside the vault, or the vault inside it, is not taken`() {
        val warned = mutableListOf<String>()
        val inside = vault.resolve("import").also { it.createDirectories() }
        assertNull(
            ImportSessions.folder(vault, mapOf("CHIRO_IMPORT_SOURCE" to inside.toString()), warn = { warned += it }),
        )
        assertNull(
            ImportSessions.folder(vault, mapOf("CHIRO_IMPORT_SOURCE" to root.toString()), warn = { warned += it }),
        )
        assertNull(
            ImportSessions.folder(vault, mapOf("CHIRO_IMPORT_SOURCE" to root.resolve("missing").toString()), warn = {
                warned +=
                    it
            }),
        )
        assertEquals(3, warned.size)
        val beside = root.resolve("archive").also { it.createDirectories() }
        assertEquals(
            beside.toAbsolutePath().normalize(),
            ImportSessions.folder(vault, mapOf("CHIRO_IMPORT_SOURCE" to beside.toString())),
        )
    }
}
