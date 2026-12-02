package chiro.core.clients

import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.HexFormat

/**
 * Client tokens: `chiro_` and 43 base64url characters, 256 random bits. chiro
 * shows a token once, when it creates it, and keeps only its SHA-256.
 */
object Tokens {
    const val PREFIX = "chiro_"
    private const val BYTES = 32
    private val random = SecureRandom()

    fun generate(): String {
        val bytes = ByteArray(BYTES).also { random.nextBytes(it) }
        return PREFIX + Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    }

    /** The lower-case hex SHA-256 of [token]'s UTF-8 bytes, as `token_sha256` holds it. */
    fun sha256(token: String): String =
        HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(token.toByteArray(Charsets.UTF_8)))

    /** Whether two hex hashes are equal, in time that does not depend on where they differ. */
    fun sameHash(
        a: String,
        b: String,
    ): Boolean = MessageDigest.isEqual(a.lowercase().toByteArray(), b.lowercase().toByteArray())
}
