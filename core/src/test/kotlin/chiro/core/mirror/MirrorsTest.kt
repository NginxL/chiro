package chiro.core.mirror

import chiro.core.policy.Policies
import chiro.core.policy.TierResolver
import chiro.core.service.VaultService
import chiro.core.vault.Location
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createTempDirectory
import kotlin.io.path.exists
import kotlin.io.path.isRegularFile
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The sample vault's two mirrors: what each holds, and that none ever changes the vault. */
class MirrorsTest {
    private val sample = Path.of(System.getProperty("chiro.sampleVault") ?: "../sample-vault")
    private val temp: Path = createTempDirectory("chiro-mirrors")
    private val vault: Path = temp.resolve("vault").also { sample.toFile().copyRecursively(it.toFile()) }
    private val root: Path = temp.resolve("mirrors")
    private val service = VaultService(vault, embedder = null).also { it.sync() }
    private val mirrors = Mirrors(service, root)

    @AfterTest
    fun cleanUp() {
        mirrors.close()
        temp.toFile().deleteRecursively()
    }

    private fun files(folder: Path): Set<String> =
        if (!folder.exists()) {
            emptySet()
        } else {
            Files.walk(folder).use { s ->
                s
                    .filter { it.isRegularFile() }
                    .map { folder.relativize(it).joinToString("/") }
                    .toList()
                    .toSet()
            }
        }

    /** Every file in the vault with its bytes' hash, `.chiro/` and the logs left out. */
    private fun vaultFiles(): Map<String, String> =
        Files.walk(vault).use { s ->
            s
                .filter { it.isRegularFile() }
                .map { vault.relativize(it).joinToString("/") }
                .filter { !it.startsWith(".chiro/") && "/audit/" !in it && "/journal/" !in it }
                .toList()
                .associateWith { MirrorSync.sha256(vault.resolve(it)) }
        }

    @Test
    fun `each mirror holds the filed documents up to its limit and in its areas, nothing else`() {
        mirrors.runAll()
        val snapshot = service.snapshot!!
        val policies = Policies.of(snapshot)!!
        val resolver = TierResolver(policies, snapshot.folderNotes)
        // A document, or its notes file, by the path in the mirror.
        val byPath =
            snapshot.documents.associateBy { it.path } +
                snapshot.documents
                    .filter {
                        it.notesPath != null && it.notesPath != it.path
                    }.associateBy { it.notesPath!! }

        fun notesOf(doc: chiro.core.vault.Document) = doc.notesPath?.takeIf { it != doc.path }

        val cloud = files(root.resolve("pcloud"))
        assertTrue(cloud.isNotEmpty())
        for (path in cloud) {
            val doc = byPath[path] ?: error("not a document: $path")
            assertEquals(Location.Zone.VAULT, doc.location.zone, path)
            assertEquals("open", resolver.resolve(doc).effective, path)
        }
        val openFiled =
            snapshot.documents.count {
                it.location.zone == Location.Zone.VAULT &&
                    resolver.resolve(it).effective == "open"
            }
        val openWithNotes =
            snapshot.documents
                .filter { it.location.zone == Location.Zone.VAULT && resolver.resolve(it).effective == "open" }
                .sumOf { if (notesOf(it) != null) 2L else 1L }
        assertEquals(openWithNotes.toInt(), cloud.size)
        assertTrue(openFiled < cloud.size, "notes files go along")

        val laptop = files(root.resolve("syncthing-laptop"))
        assertTrue(laptop.size > cloud.size)
        for (path in laptop) {
            val doc = byPath.getValue(path)
            assertTrue(path.substringBefore(' ') in setOf("10-19", "50-59", "60-69"), path)
            assertTrue(policies.rank(resolver.resolve(doc).effective) <= policies.rank("ask"), path)
        }
        // Never the System area, the inbox, the trash or the server-only tier; every document with its notes file.
        assertFalse((cloud + laptop).any { it.startsWith("00-09") || it.startsWith(".trash") })
        assertFalse(laptop.any { resolver.resolve(byPath.getValue(it)).effective == "sealed" })
        for (path in laptop) {
            val doc = byPath.getValue(path)
            assertTrue(doc.path in laptop && (notesOf(doc) == null || notesOf(doc) in laptop), path)
        }

        // What left, in the audit log, by each mirror.
        val audit = service.audit()!!.read().filter { it.tool == "mirror" }
        assertEquals(setOf("mirror:pcloud", "mirror:syncthing-laptop"), audit.map { it.by }.toSet())
        assertEquals(laptop.size, audit.single { it.by == "mirror:syncthing-laptop" }.files)
        val (views, _) = mirrors.views()
        assertEquals(
            laptop.map { byPath.getValue(it).path }.toSet().size,
            views
                .single {
                    it.mirror.name ==
                        "syncthing-laptop"
                }.documents,
        )
    }

    @Test
    fun `one way - an emptied or vanished mirror never changes the vault`() {
        mirrors.runAll()
        val before = vaultFiles()
        val seq = service.journal()?.lastSeq()
        val folder = root.resolve("syncthing-laptop")
        val held = files(folder)

        // A device deleted everything: the vault stays, the mirror is filled again.
        Files.walk(folder).use { s -> s.filter { it.isRegularFile() }.toList() }.forEach { Files.delete(it) }
        mirrors.runAll()
        service.sync()
        assertEquals(before, vaultFiles())
        assertEquals(seq, service.journal()?.lastSeq())
        assertEquals(held, files(folder))

        // The whole folder vanished: chiro waits, and the vault stays.
        folder.toFile().deleteRecursively()
        mirrors.runAll()
        service.sync()
        assertEquals(
            "vanished",
            mirrors.sync
                .state("syncthing-laptop")
                .pause
                ?.reason,
        )
        assertFalse(folder.exists())
        assertEquals(before, vaultFiles())
        assertEquals(seq, service.journal()?.lastSeq())

        assertTrue(mirrors.resume("syncthing-laptop"))
        mirrors.runAll()
        assertEquals(held, files(folder))
    }

    @Test
    fun `a limit lowered to nothing is held by the brake, an inactive mirror is left alone`() {
        mirrors.runAll()
        val held = files(root.resolve("syncthing-laptop"))
        val yaml = vault.resolve("00-09 System/01 Chiro/mirrors.yaml")
        yaml.writeText(
            yaml
                .readText()
                .replace("tier_limit: ask", "tier_limit: no-such-tier")
                .replace("active: true\n    sync_tool: pcloud", "active: false\n    sync_tool: pcloud"),
        )
        service.sync()
        mirrors.runAll()
        val state = mirrors.sync.state("syncthing-laptop")
        assertEquals("deletes", state.pause?.reason)
        assertEquals(held, files(root.resolve("syncthing-laptop")))
        val (views, problems) = mirrors.views()
        assertTrue(problems.any { "no-such-tier" in it })
        assertEquals(0, views.single { it.mirror.name == "syncthing-laptop" }.documents)
        // The inactive one keeps what it had; chiro no longer touches it.
        assertTrue(files(root.resolve("pcloud")).isNotEmpty())
    }
}
