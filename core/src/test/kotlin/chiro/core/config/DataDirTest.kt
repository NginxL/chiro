package chiro.core.config

import chiro.core.backup.BackupSettings
import chiro.core.backup.BackupSettingsStore
import chiro.core.backup.BackupTarget
import chiro.core.backup.TargetKind
import chiro.core.owner.Passkey
import chiro.core.owner.Passkeys
import chiro.core.vault.CacheDir
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** chiro's data folder and the one move of an older chiro's files out of `.chiro/`. */
class DataDirTest {
    private val root = Files.createTempDirectory("chiro-data-dir")
    private val vault = root.resolve("vault").createDirectories()
    private val cache = vault.resolve(CacheDir.NAME)
    private val data = root.resolve("data").createDirectories()

    @AfterTest
    fun cleanUp() {
        root.toFile().deleteRecursively()
    }

    private fun passkey(id: String) = Passkey(id, "Key $id", credential = "", created = Instant.now().toString())

    /** What an older chiro left in `.chiro/`: the owner's passkeys and a session, as it wrote them. */
    private fun older(): Pair<Passkeys, String> {
        val store = Passkeys(cache)
        store.userHandle()
        store.add(passkey("aaaaaaaa-laptop"))
        return store to store.startSession(store.get("aaaaaaaa-laptop")!!, "Old browser")
    }

    @Test
    fun `the data folder is CHIRO_DATA, made when missing, else the default when chiro can write it`() {
        val named = root.resolve("elsewhere/data")
        assertEquals(named, DataDir.locate(mapOf("CHIRO_DATA" to "$named"), default = data))
        assertTrue(Files.isDirectory(named))
        assertEquals(data, DataDir.locate(mapOf("CHIRO_DATA" to "  "), default = data))
        assertNull(DataDir.locate(emptyMap(), default = root.resolve("missing")))
        // The image's own empty /data, with nothing mounted there, would go with the container.
        assertNull(DataDir.locate(emptyMap(), default = data, inLayer = { it == data }))
        assertEquals(Path.of("/data"), DataDir.named(emptyMap()))
        assertEquals(named, DataDir.named(mapOf("CHIRO_DATA" to "$named")))
    }

    @Test
    fun `a run without a data folder keeps this instance's files in the vault's cache, as before`() {
        assertEquals(cache, DataDir.state(vault, null))
        val store = Passkeys.of(vault, data = null)
        store.add(passkey("bbbbbbbb-phone"))
        assertTrue(cache.resolve("passkeys/credentials.json").exists())
        assertEquals(
            cache.resolve("settings.json"),
            BackupSettingsStore.locate(vault, data = null),
        )
    }

    @Test
    fun `passkeys, sessions, keys and status move into the data folder, and nobody is signed out`() {
        val (old, token) = older()
        val handle = old.userHandle()
        val code = old.enrollCode("Tablet")
        cache
            .resolve("cli-keys")
            .createDirectories()
            .resolve("0123abcd")
            .writeText("{}")
        cache.resolve("setup.json").writeText("""{"made":"2026-11-02T09:00:00Z"}""")
        cache.resolve("backup.json").writeText("""{"lastSnapshot":"5f3e2a1b"}""")
        cache
            .resolve("devices")
            .createDirectories()
            .resolve("pairing-0abc")
            .writeText("x")
        cache
            .resolve("index")
            .createDirectories()
            .resolve("segments_1")
            .writeText("x")
        cache
            .resolve("plans")
            .createDirectories()
            .resolve("01PLAN.json")
            .writeText("{}")

        val store = Passkeys.of(vault, data = data)

        assertEquals(listOf("aaaaaaaa-laptop"), store.all().map { it.id })
        assertContentEquals(handle, store.userHandle(), "the user handle the passkey answers for")
        assertNotNull(store.session(token), "the browser stays signed in")
        assertEquals("Tablet", store.enrollment(code))
        assertTrue(data.resolve("cli-keys/0123abcd").exists())
        assertEquals("""{"made":"2026-11-02T09:00:00Z"}""", data.resolve("setup.json").readText())
        assertEquals("""{"lastSnapshot":"5f3e2a1b"}""", data.resolve("backup.json").readText())
        for (gone in listOf("passkeys", "sessions", "cli-keys", "setup.json", "backup.json", "devices")) {
            assertFalse(cache.resolve(gone).exists(), "$gone is still in .chiro/")
        }
        assertTrue(cache.resolve("index/segments_1").exists(), "the cache's own files stay")
        assertTrue(cache.resolve("plans/01PLAN.json").exists(), "plans stay in the cache")
        assertFalse(data.resolve(CacheDir.TAG).exists(), "the data folder is no cache")
        assertTrue(Files.walk(data).use { s -> s.noneMatch { it.name.endsWith(".moving") } })

        // Deleting the cache now signs nobody out.
        cache.toFile().deleteRecursively()
        assertNotNull(Passkeys.of(vault, data = data).session(token))
    }

    @Test
    fun `the move runs once and finds nothing the second time`() {
        older()
        assertTrue(DataDir.migrate(vault, data).moved.isNotEmpty())
        assertEquals(DataDir.Moved(), DataDir.migrate(vault, data))
    }

    @Test
    fun `passkeys in both places for the same owner are merged by credential id`() {
        val (old, oldToken) = older()
        old.add(passkey("cccccccc-desk"))
        // The data folder already has passkeys for the same user handle, one of them the same.
        val handle = cache.resolve("passkeys/user").readText()
        data
            .resolve("passkeys")
            .createDirectories()
            .resolve("user")
            .writeText(handle)
        val now = Passkeys(data)
        now.add(passkey("aaaaaaaa-laptop"))
        now.add(passkey("dddddddd-phone"))
        val newToken = now.startSession(now.get("dddddddd-phone")!!, "New browser")

        val store = Passkeys.of(vault, data = data)

        assertEquals(
            listOf("aaaaaaaa-laptop", "dddddddd-phone", "cccccccc-desk"),
            store.all().map { it.id },
        )
        assertNotNull(store.session(oldToken))
        assertNotNull(store.session(newToken))
        assertFalse(cache.resolve("passkeys").exists())
    }

    @Test
    fun `passkeys of another user handle stay where they are, with a warning`() {
        older()
        val now = Passkeys(data)
        now.userHandle()
        now.add(passkey("eeeeeeee-other"))

        val moved = DataDir.migrate(vault, data)

        assertEquals(1, moved.kept.size, moved.toString())
        assertTrue(cache.resolve("passkeys/credentials.json").exists(), "nothing is lost")
        assertEquals(listOf("eeeeeeee-other"), Passkeys(data).all().map { it.id })
        assertTrue(data.resolve("sessions").listDirectoryEntries().isNotEmpty(), "the sessions still move")
    }

    @Test
    fun `a file the data folder has already wins, and the old one goes`() {
        cache.createDirectories().resolve("setup.json").writeText("""{"dismissed":true}""")
        data.resolve("setup.json").writeText("""{"dismissed":false}""")
        val store = BackupSettingsStore(cache.resolve("settings.json"))
        store.save(BackupSettings(listOf(BackupTarget("folder", TargetKind.FOLDER, folder = "/backup/chiro"))))

        DataDir.migrate(vault, data)

        assertEquals("""{"dismissed":false}""", data.resolve("setup.json").readText())
        assertFalse(cache.resolve("setup.json").exists())
        assertEquals(
            "/backup/chiro",
            BackupSettingsStore(data.resolve("settings.json"))
                .get()
                ?.targets
                ?.single()
                ?.folder,
        )
        assertFalse(cache.resolve("settings.json").exists())
    }

    @Test
    fun `a move that broke off finishes, and leaves no temporary file`() {
        val (old, token) = older()
        old.add(passkey("ffffffff-late"))
        // It broke off after copying the passkeys, before deleting them in .chiro/, and while it
        // copied the session.
        cache.resolve("passkeys").toFile().copyRecursively(data.resolve("passkeys").toFile())
        val session =
            cache
                .resolve("sessions")
                .listDirectoryEntries()
                .single()
                .name
        data
            .resolve("sessions")
            .createDirectories()
            .resolve(".$session.moving")
            .writeText("{")

        val store = Passkeys.of(vault, data = data)

        assertEquals(listOf("aaaaaaaa-laptop", "ffffffff-late"), store.all().map { it.id })
        assertNotNull(store.session(token))
        assertFalse(cache.resolve("passkeys").exists())
        assertFalse(cache.resolve("sessions").exists())
        assertTrue(Files.walk(data).use { s -> s.noneMatch { it.name.endsWith(".moving") } })
    }

    @Test
    fun `nothing moves when the data folder is the cache itself`() {
        older()
        assertEquals(DataDir.Moved(), DataDir.migrate(vault, cache))
        assertTrue(cache.resolve("passkeys/credentials.json").exists())
    }
}
