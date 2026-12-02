package chiro.cli

import com.github.ajalt.clikt.testing.test
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.createTempDirectory
import kotlin.io.path.exists
import kotlin.io.path.getLastModifiedTime
import kotlin.io.path.isDirectory
import kotlin.io.path.readBytes
import kotlin.io.path.writeText
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The CLI on a folder that holds files but no vault: nothing is written into it. */
class ForeignFolderTest {
    private val temp: Path = createTempDirectory("chiro-foreign")

    @AfterTest
    fun cleanUp() {
        temp.toFile().deleteRecursively()
    }

    /** A Johnny.Decimal folder of someone's documents, with no System area. */
    private val folder: Path =
        temp.resolve("documents").also {
            val id = it.resolve("10-19 Finance/11 Bank/11.01 Test Bank").createDirectories()
            id.resolve("statement.pdf").writeText("%PDF-1.4 not really a PDF")
            id.resolve("statement.txt").writeText("Account statement, November")
            it.resolve("10-19 Finance/10-19 Finance.md").writeText("---\nchiro: 0\nocr: off\n---\n# 10-19 Finance\n")
            it
                .resolve("Loose")
                .createDirectories()
                .resolve("letter.md")
                .writeText("# A letter\n\nDear Sir or Madam\n")
        }

    @Test
    fun `every command that works on a vault refuses the folder with exit 2 and writes nothing`() {
        val f = folder.toString()
        val commands =
            listOf(
                listOf("inbox", f),
                listOf("inbox", f, "--intake"),
                listOf("inbox", f, "--accept", "--apply"),
                listOf("file", f, "ABC123", "--folder", "11.01"),
                listOf("plans", f),
                listOf("apply", f, "--all"),
                listOf("reject", f, "--all"),
                listOf("undo", f, "ABC123"),
                listOf("not-an-attack", f, "ABC123"),
                listOf("ocr", f, "--dry-run"),
                listOf("ocr", f, "--apply"),
                listOf("flags", f, "--dry-run"),
                listOf("flags", f, "--apply"),
                listOf("trash", f),
                listOf("trash", f, "--purge"),
                listOf("tiers", f),
                listOf("reindex", f),
                listOf("search", f, "statement"),
                listOf("clients", "list", f),
                listOf("clients", "add", f, "--name", "Desktop"),
                listOf("clients", "revoke", f, "ABC123"),
                listOf("clients", "limit", f, "ABC123", "open", "--yes"),
                listOf("clients", "writes", f, "ABC123", "none"),
                listOf("approvals", "list", f),
                listOf("approvals", "approve", f, "ABC123"),
                listOf("approvals", "deny", f, "ABC123"),
                listOf("passkeys", "enroll", f, "--name", "Laptop"),
                listOf("passkeys", "list", f),
                listOf("passkeys", "remove", f, "ABCDEFGH"),
                listOf("passkeys", "sign-out", f),
            )
        val before = tree(folder)
        for (command in commands) {
            val result = chiro().test(command)
            assertEquals(2, result.statusCode, "$command: ${result.output}")
            assertContains(result.stderr, "$folder holds files but is no chiro vault", message = "$command")
            assertContains(result.stderr, "chiro init makes a vault in an empty folder", message = "$command")
            assertEquals(before, tree(folder), "$command wrote into the folder")
        }
        assertFalse(folder.resolve(".chiro").exists())
    }

    @Test
    fun `init and import refuse it as their vault`() {
        val before = tree(folder)
        val init = chiro().test(listOf("init", folder.toString()))
        assertEquals(2, init.statusCode, init.output)
        assertContains(init.stderr, "$folder holds files but is no chiro vault")
        assertContains(init.stderr, "chiro init writes nothing into it")

        val source = temp.resolve("source").also { it.createDirectories().resolve("a.txt").writeText("a") }
        val import = chiro().test(listOf("import", source.toString(), folder.toString()))
        assertEquals(2, import.statusCode, import.output)
        assertContains(import.stderr, "$folder holds files but is no chiro vault")
        assertContains(import.stderr, "import writes nothing into it")
        assertEquals(before, tree(folder))
    }

    @Test
    fun `the doctor checks it, says it is no vault, and writes nothing`() {
        val before = tree(folder)
        val result = chiro().test(listOf("doctor", folder.toString()))
        assertContains(result.stdout, "$folder holds files but is no chiro vault")
        assertContains(result.stdout, "checked as if it were one")
        assertContains(result.stdout, "documents")
        assertEquals(before, tree(folder))
    }

    @Test
    fun `import makes a vault from it and leaves it as it was`() {
        val before = tree(folder)
        val vault = temp.resolve("vault")
        val imported = chiro().test(listOf("import", folder.toString(), vault.toString(), "--no-ocr"))
        assertEquals(0, imported.statusCode, imported.output)
        assertContains(imported.stdout, "Created a new vault")
        val applied = chiro().test(listOf("apply", vault.toString(), "--all"))
        assertEquals(0, applied.statusCode, applied.output)
        assertTrue(vault.resolve("00-09 System").isDirectory())
        assertEquals(before, tree(folder))
        assertFalse(folder.resolve(".chiro").exists())
    }

    /**
     * Every file and folder below [root], hidden ones too, with its bytes and modification time:
     * a folder chiro may not write must look the same afterwards.
     */
    private fun tree(root: Path): Map<String, String> =
        Files.walk(root).use { paths ->
            paths
                .filter { it != root }
                .toList()
                .associate { p ->
                    root.relativize(p).toString() to
                        if (p.isDirectory()) {
                            "folder"
                        } else {
                            "${p.readBytes().contentHashCode()} ${p.getLastModifiedTime()}"
                        }
                }
        }
}
