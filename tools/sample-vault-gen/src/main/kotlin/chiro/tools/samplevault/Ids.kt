package chiro.tools.samplevault

import java.math.BigInteger
import java.security.MessageDigest
import java.time.Instant

private const val CROCKFORD = "0123456789ABCDEFGHJKMNPQRSTVWXYZ"

fun sha256(bytes: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(bytes)

fun sha256Hex(bytes: ByteArray): String = sha256(bytes).joinToString("") { "%02x".format(it) }

/** A ULID whose random part comes from [seed], so regenerating the vault keeps every id. */
fun deterministicUlid(
    time: Instant,
    seed: String,
): String {
    val bytes = ByteArray(16)
    val millis = time.toEpochMilli()
    for (i in 0 until 6) bytes[i] = (millis ushr (8 * (5 - i))).toByte()
    sha256("chiro-sample:$seed".toByteArray()).copyInto(bytes, destinationOffset = 6, startIndex = 0, endIndex = 10)
    val value = BigInteger(1, bytes)
    return buildString { for (i in 25 downTo 0) append(CROCKFORD[value.shiftRight(5 * i).toInt() and 31]) }
}

/** A German IBAN with a valid check sum. Use bank codes starting with 9: no real bank has one. */
fun germanIban(
    bankCode: String,
    account: String,
): String {
    val bban = bankCode + account.padStart(10, '0')
    val check = 98 - BigInteger(bban + "131400").mod(BigInteger.valueOf(97)).toInt()
    return ("DE" + check.toString().padStart(2, '0') + bban).chunked(4).joinToString(" ")
}

/** A Steuer-ID with a valid check digit (ISO 7064, MOD 11,10), formatted as on tax letters. */
fun steuerId(first10: String): String {
    var product = 10
    for (c in first10) {
        var sum = (c.digitToInt() + product) % 10
        if (sum == 0) sum = 10
        product = (sum * 2) % 11
    }
    val id = first10 + (11 - product).let { if (it == 10) 0 else it }
    return "${id.substring(0, 2)} ${id.substring(2, 5)} ${id.substring(5, 8)} ${id.substring(8)}"
}

/** A Sozialversicherungsnummer with a valid check digit. */
fun svNummer(
    area: String,
    birth: String,
    initial: Char,
    serial: String,
): String {
    val digits = area + birth + (initial - 'A' + 1).toString().padStart(2, '0') + serial
    val weights = intArrayOf(2, 1, 2, 5, 7, 1, 2, 1, 2, 1, 2, 1)
    val sum = digits.mapIndexed { i, c -> (c.digitToInt() * weights[i]).let { it / 10 + it % 10 } }.sum()
    return "$area $birth $initial $serial${sum % 10}"
}
