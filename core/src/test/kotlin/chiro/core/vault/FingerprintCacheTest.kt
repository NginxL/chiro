package chiro.core.vault

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.time.Instant
import kotlin.io.path.createTempDirectory
import kotlin.io.path.deleteExisting
import kotlin.io.path.exists
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/** The cache is written when it changed, not after every scan: on a slow disk each write costs. */
class FingerprintCacheTest {
    private val dir: Path = createTempDirectory("chiro-fingerprints")
    private val file = dir.resolve("fingerprints.json")
    private val past = FileTime.from(Instant.parse("2026-01-01T10:00:00Z"))

    @AfterTest
    fun cleanUp() {
        dir.toFile().deleteRecursively()
    }

    @Test
    fun `a save without changes leaves the file alone`() {
        val cache = FingerprintCache(file)
        cache.put("a.pdf", 3, 1000, "aa")
        cache.put("b.pdf", 4, 2000, "bb")
        cache.save(setOf("a.pdf", "b.pdf"))
        Files.setLastModifiedTime(file, past)

        cache.put("a.pdf", 3, 1000, "aa")
        cache.save(setOf("a.pdf", "b.pdf"))
        assertEquals(past, Files.getLastModifiedTime(file), "same entries, no write")

        cache.save(setOf("a.pdf"))
        assertNotEquals(past, Files.getLastModifiedTime(file), "an entry dropped")
        assertEquals(null, FingerprintCache(file).lookup("b.pdf", 4, 2000))

        Files.setLastModifiedTime(file, past)
        cache.put("a.pdf", 3, 1500, "ab")
        cache.save(setOf("a.pdf"))
        assertEquals("ab", FingerprintCache(file).lookup("a.pdf", 3, 1500))
    }

    @Test
    fun `a cache file deleted meanwhile is written again`() {
        val cache = FingerprintCache(file)
        cache.put("a.pdf", 3, 1000, "aa")
        cache.save(setOf("a.pdf"))
        file.deleteExisting()
        cache.save(setOf("a.pdf"))
        assertTrue(file.exists())
        assertEquals("aa", FingerprintCache(file).lookup("a.pdf", 3, 1000))
    }
}
