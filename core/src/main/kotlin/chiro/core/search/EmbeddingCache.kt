package chiro.core.search

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.readBytes

/**
 * Vectors by embedder signature and input text, one little-endian float32 file each, in
 * `.chiro/embeddings/`. A cache like the rest of `.chiro/`: a reindex embeds only text it has
 * not seen, and deleting it only costs time.
 */
internal class EmbeddingCache(
    private val dir: Path,
) {
    fun key(
        signature: String,
        text: String,
    ): String =
        MessageDigest
            .getInstance("SHA-256")
            .digest("$signature\u0000$text".toByteArray())
            .joinToString("") { "%02x".format(it) }

    fun get(key: String): FloatArray? {
        val file = file(key)
        if (!file.exists()) return null
        val buffer = ByteBuffer.wrap(file.readBytes()).order(ByteOrder.LITTLE_ENDIAN)
        return FloatArray(buffer.remaining() / 4) { buffer.getFloat() }
    }

    fun put(
        key: String,
        vector: FloatArray,
    ) {
        val file = file(key)
        file.parent.createDirectories()
        val buffer = ByteBuffer.allocate(vector.size * 4).order(ByteOrder.LITTLE_ENDIAN)
        vector.forEach { buffer.putFloat(it) }
        val temp = Files.createTempFile(file.parent, key, ".tmp")
        Files.write(temp, buffer.array())
        Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
    }

    /** Two levels of fan-out, so a large vault does not put every file in one folder. */
    private fun file(key: String): Path = dir.resolve(key.take(2)).resolve("$key.f32")
}
