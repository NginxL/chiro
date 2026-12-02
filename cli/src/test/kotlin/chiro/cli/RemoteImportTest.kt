package chiro.cli

import com.github.ajalt.clikt.core.CliktError
import com.github.ajalt.clikt.core.parse
import java.text.Normalizer
import kotlin.io.path.createDirectories
import kotlin.io.path.createTempDirectory
import kotlin.io.path.writeText
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** The client side of `chiro import --server`: what it reads and sends. */
class RemoteImportTest {
    private val dir = createTempDirectory("chiro-remote-import")

    @AfterTest
    fun cleanUp() {
        dir.toFile().deleteRecursively()
    }

    @Test
    fun `it sends every file but hidden ones, named in NFC, with its hash`() {
        // A name as a Mac may store it: ü decomposed.
        val decomposed = Normalizer.normalize("Rechnungen für 2026", Normalizer.Form.NFD)
        dir
            .resolve(decomposed)
            .createDirectories()
            .resolve("brief.txt")
            .writeText("abc")
        dir
            .resolve(".git")
            .createDirectories()
            .resolve("config")
            .writeText("x")
        dir.resolve(".DS_Store").writeText("x")
        val files = RemoteImport.scan(dir)
        assertEquals(listOf("Rechnungen für 2026/brief.txt"), files.map { it.path })
        assertEquals(Normalizer.normalize(files.single().path, Normalizer.Form.NFC), files.single().path)
        assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad", files.single().sha256)
        // The digest the server computes over the same manifest (ImportSessions.digestOf).
        assertEquals(64, RemoteImport.digestOf(files).length)
    }

    @Test
    fun `a server and a vault, or server-only options with a vault, are refused`() {
        val source = dir.resolve("src").createDirectories()
        assertFailsWith<CliktError> {
            chiro().parse(
                listOf("import", source.toString(), dir.resolve("vault").toString(), "--server", "http://localhost:1"),
            )
        }
        assertFailsWith<CliktError> {
            chiro().parse(listOf("import", source.toString(), "--server", "http://localhost:1", "--eval"))
        }
        val unreachable =
            assertFailsWith<CliktError> {
                chiro().parse(listOf("import", source.toString(), "--server", "http://127.0.0.1:1"))
            }
        assertTrue(unreachable.message!!.contains("Cannot reach"), unreachable.message)
    }
}
