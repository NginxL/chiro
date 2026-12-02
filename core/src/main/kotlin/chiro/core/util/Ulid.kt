package chiro.core.util

import java.math.BigInteger
import java.security.SecureRandom
import java.time.Instant

/** ULIDs (https://github.com/ulid/spec): 48-bit time, 80 random bits, Crockford base32. */
object Ulid {
    private const val ALPHABET = "0123456789ABCDEFGHJKMNPQRSTVWXYZ"
    private val random = SecureRandom()
    val PATTERN = Regex("^[0-9A-HJKMNP-TV-Z]{26}$")

    fun next(time: Instant = Instant.now()): String {
        val bytes = ByteArray(16)
        val millis = time.toEpochMilli()
        for (i in 0 until 6) bytes[i] = (millis ushr (8 * (5 - i))).toByte()
        val randomPart = ByteArray(10).also { random.nextBytes(it) }
        randomPart.copyInto(bytes, destinationOffset = 6)
        val value = BigInteger(1, bytes)
        return buildString { for (i in 25 downTo 0) append(ALPHABET[value.shiftRight(5 * i).toInt() and 31]) }
    }
}
