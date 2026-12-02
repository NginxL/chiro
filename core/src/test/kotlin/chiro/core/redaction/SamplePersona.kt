package chiro.core.redaction

import chiro.core.knownsecrets.KnownSecret
import chiro.core.knownsecrets.KnownSecrets
import chiro.core.knownsecrets.SecretType
import java.math.BigInteger

/**
 * The sample vault's invented owner as a known-secrets list: the values the generator writes
 * into the documents (`tools/sample-vault-gen`, `Persona`), computed the same way.
 */
object SamplePersona {
    private fun germanIban(
        bankCode: String,
        account: String,
    ): String {
        val bban = bankCode + account.padStart(10, '0')
        val check = 98 - BigInteger(bban + "131400").mod(BigInteger.valueOf(97)).toInt()
        return ("DE" + check.toString().padStart(2, '0') + bban).chunked(4).joinToString(" ")
    }

    private fun steuerId(first10: String): String {
        var product = 10
        for (c in first10) {
            var sum = (c.digitToInt() + product) % 10
            if (sum == 0) sum = 10
            product = (sum * 2) % 11
        }
        val id = first10 + (11 - product).let { if (it == 10) 0 else it }
        return "${id.substring(0, 2)} ${id.substring(2, 5)} ${id.substring(5, 8)} ${id.substring(8)}"
    }

    private fun svNummer(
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

    val secrets: KnownSecrets =
        KnownSecrets(
            listOf(
                KnownSecret("P-JONAS", SecretType.PERSON, "Jonas Hartmann"),
                KnownSecret("P-LEA", SecretType.PERSON, "Lea Hartmann"),
                KnownSecret("P-HOME", SecretType.ADDRESS, "Kastanienallee 23, 12345 Musterstadt"),
                KnownSecret("P-TAX", SecretType.TAX_ID, steuerId("4615270395")),
                KnownSecret("P-SV", SecretType.SOCIAL_SECURITY, svNummer("12", "150890", 'H', "12")),
                KnownSecret("P-GIRO", SecretType.IBAN, germanIban("93012345", "1048213307")),
                KnownSecret("P-SAVE", SecretType.IBAN, germanIban("93012345", "1048213315")),
                KnownSecret("P-BIRTH", SecretType.DATE_OF_BIRTH, "15.08.1990"),
                KnownSecret("P-PLATE", SecretType.LICENSE_PLATE, "MU-JH 482"),
                KnownSecret("P-MAIL", SecretType.EMAIL, "jonas.hartmann@example.org"),
                KnownSecret("P-PHONE", SecretType.PHONE, "+49 30 12345678"),
                KnownSecret("P-KVNR", SecretType.ID_NUMBER, "H482913570"),
            ),
        )

    /**
     * What must never reach a cloud client from a redacted text: every value, letters and digits
     * only, lower case, as the matcher folds them; the full name parts alone too.
     */
    val forbidden: List<String> =
        secrets.entries.map { it.value } + listOf("Hartmann", "Kastanienallee")
}
