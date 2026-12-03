package chiro.core.init

import chiro.core.intake.Inbox
import chiro.core.service.VaultService
import chiro.core.service.VaultWatcher
import chiro.core.vault.VaultScanner
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.CyclicBarrier
import kotlin.concurrent.thread
import kotlin.io.path.createDirectories
import kotlin.io.path.createTempDirectory
import kotlin.io.path.deleteExisting
import kotlin.io.path.exists
import kotlin.io.path.getLastModifiedTime
import kotlin.io.path.isDirectory
import kotlin.io.path.readBytes
import kotlin.io.path.writeText
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A vault, an empty folder, or neither (docs/vault-format.md). */
class VaultFolderTest {
    private val parent: Path = createTempDirectory("chiro-folder")

    @AfterTest
    fun cleanUp() {
        parent.toFile().deleteRecursively()
    }

    private val sample = Path.of(System.getProperty("chiro.sampleVault") ?: "../sample-vault")

    /** A Johnny.Decimal folder of someone's documents, with no System area: no vault. */
    private fun foreign(name: String = "foreign"): Path =
        parent.resolve(name).also {
            val id = it.resolve("10-19 Finance/11 Bank/11.01 Test Bank").createDirectories()
            id.resolve("statement.pdf").writeText("%PDF-1.4 not really a PDF")
            it
                .resolve("Loose")
                .createDirectories()
                .resolve("scan.pdf")
                .writeText("%PDF-1.4 a scan")
            it.resolve("notes.md").writeText("# My notes\n")
        }

    @Test
    fun `three kinds of folder`() {
        assertEquals(VaultFolder.BLANK, VaultFolder.of(parent.resolve("missing")))
        assertEquals(VaultFolder.BLANK, VaultFolder.of(parent.resolve("empty").createDirectories()))
        assertEquals(VaultFolder.FOREIGN, VaultFolder.of(foreign()))

        val vault = parent.resolve("vault").also { VaultInitializer(StarterScheme.bundled("en")).init(it) }
        assertEquals(VaultFolder.VAULT, VaultFolder.of(vault))
        // The cache is no part of the marker: a vault without .chiro/ is still one.
        vault.resolve(".chiro").toFile().deleteRecursively()
        assertEquals(VaultFolder.VAULT, VaultFolder.of(vault))
        // policies.yaml is: without it, the folders and folder notes are someone's files.
        Files.delete(vault.resolve("00-09 System/01 Chiro/policies.yaml"))
        assertEquals(VaultFolder.FOREIGN, VaultFolder.of(vault))
    }

    @Test
    fun `chiro's cache, lost+found and the operating system's files leave a folder empty`() {
        val root = parent.resolve("disk").createDirectories()
        root.resolve("lost+found").createDirectories()
        root.resolve(".chiro/index").createDirectories()
        for (name in listOf(".DS_Store", "._.DS_Store", ".localized", "Thumbs.db", "desktop.ini")) {
            root.resolve(name).writeText("x")
        }
        assertEquals(VaultFolder.BLANK, VaultFolder.of(root))
        assertNull(VaultFolder.refusal(root))

        // A vault made there does not take lost+found for an area.
        VaultInitializer(StarterScheme.bundled("en")).init(root)
        assertEquals(VaultFolder.VAULT, VaultFolder.of(root))
        root.resolve("lost+found/#12345").writeText("a block fsck found")
        assertEquals(emptyList(), VaultScanner(root).scan().problems)

        // Any other hidden folder is someone's.
        val repo = parent.resolve("repo").also { it.resolve(".git").createDirectories() }
        assertEquals(VaultFolder.FOREIGN, VaultFolder.of(repo))
    }

    @Test
    fun `the refusal names the folder and a few of its names`() {
        val folder = foreign()
        val refusal = VaultFolder.refusal(folder)!!
        assertContains(refusal, "$folder holds files but is no chiro vault (no 00-09 …/01 …/policies.yaml")
        assertContains(refusal, "it holds 10-19 Finance, Loose, notes.md)")
        folder.resolve("a.txt").writeText("x")
        folder.resolve(".DS_Store").writeText("x")
        assertContains(VaultFolder.refusal(folder)!!, "it holds 10-19 Finance, Loose, a.txt and 1 more)")
        assertNull(VaultFolder.refusal(parent.resolve("missing")))
    }

    @Test
    fun `nothing of a vault's service writes into a folder that is no vault`() {
        val folder = foreign()
        val before = tree(folder)
        val service = VaultService(folder)
        val refused =
            listOf(
                { service.sync() },
                { service.sync(full = true) },
                { service.backfillFiled() },
                { service.trash() },
                { service.purgeTrash() },
                { Inbox(service).intake() },
                { service.exclusive { } },
            )
        for (call in refused) {
            val e = assertFailsWith<NotAVault> { call() }
            assertContains(e.message!!, "holds files but is no chiro vault")
            assertContains(e.message!!, "chiro import")
        }
        assertEquals(before, tree(folder))
        assertFalse(folder.resolve(".chiro").exists())
        assertFalse(folder.resolve("10-19 Finance/11 Bank/11.01 Test Bank/statement.pdf.md").exists())
    }

    @Test
    fun `a watcher on a folder that is no vault starts, refuses its syncs and writes nothing`() {
        val folder = foreign()
        val before = tree(folder)
        VaultWatcher(VaultService(folder), debounce = Duration.ofMillis(50)).start().use {
            folder.resolve("Loose/another.pdf").writeText("%PDF-1.4 dropped in")
            Thread.sleep(500)
        }
        assertEquals(before + tree(folder).filterKeys { it == "Loose/another.pdf" }, tree(folder))
        assertFalse(folder.resolve(".chiro").exists())
    }

    @Test
    fun `an empty folder that gets someone's files before it gets a vault is refused from then on`() {
        val folder = parent.resolve("new").createDirectories()
        val service = VaultService(folder).also { it.sync() }
        // An empty folder may get chiro's cache: it stays empty.
        assertTrue(folder.resolve(".chiro").isDirectory())
        assertEquals(VaultFolder.BLANK, VaultFolder.of(folder))

        folder
            .resolve("10-19 Finance/11 Bank/11.01 Test Bank")
            .createDirectories()
            .resolve("statement.pdf")
            .writeText("%PDF-1.4")
        val before = tree(folder)
        assertFailsWith<NotAVault> { service.sync() }
        assertEquals(before, tree(folder))
    }

    /**
     * The server's first sync runs on a thread of its own while files may come into the empty
     * folder. Whenever they come, during the sync too, it writes nothing of them: no fingerprints,
     * no state, no index. A race, so it runs many times, the file coming at another moment each time.
     */
    @Test
    fun `a sync that runs while files come into an empty folder writes nothing of them`() {
        val random = Random(1)
        repeat(40) { run ->
            val folder = parent.resolve("race-$run").createDirectories()
            val service = VaultService(folder).also { it.sync() }
            val before = tree(folder)
            val start = CyclicBarrier(2)
            var failure: Throwable? = null
            val sync =
                thread {
                    start.await()
                    try {
                        service.sync()
                    } catch (_: NotAVault) {
                        // The file came before the sync looked: refused, as it should be.
                    } catch (e: Throwable) {
                        failure = e
                    }
                }
            start.await()
            val at = System.nanoTime() + random.nextLong(500_000)
            while (System.nanoTime() < at) Thread.onSpinWait()
            folder.resolve("letter.txt").writeText("Dear Sir or Madam")
            sync.join()
            failure?.let { throw it }
            assertEquals(before, tree(folder) - "letter.txt", "run $run")
        }
    }

    @Test
    fun `a vault whose policies went is refused, and works again once they are back`() {
        val vault = parent.resolve("sample").also { sample.toFile().copyRecursively(it.toFile()) }
        vault.resolve(".chiro").toFile().deleteRecursively()
        val service = VaultService(vault).also { it.sync() }
        val policies = vault.resolve("00-09 System/01 Chiro/policies.yaml")
        val text = policies.readBytes()
        policies.deleteExisting()
        val before = tree(vault)
        assertFailsWith<NotAVault> { service.sync() }
        assertEquals(before, tree(vault))

        Files.write(policies, text)
        service.sync()
        assertEquals(VaultFolder.VAULT, VaultFolder.of(vault))
    }

    @Test
    fun `a vault without its cache is still a vault, and chiro makes the cache again`() {
        val vault = parent.resolve("sample").also { sample.toFile().copyRecursively(it.toFile()) }
        vault.resolve(".chiro").toFile().deleteRecursively()
        VaultService(vault).sync()
        assertTrue(vault.resolve(".chiro/state.json").exists())
    }

    companion object {
        /**
         * Every file and folder below [root], hidden ones too, with its bytes and modification
         * time: a folder chiro may not write must look the same afterwards.
         */
        fun tree(root: Path): Map<String, String> =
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
}
