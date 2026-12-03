package chiro.cli

import chiro.core.init.StarterScheme
import com.github.ajalt.clikt.parameters.groups.OptionGroup
import com.github.ajalt.clikt.parameters.options.convert
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.types.choice

/**
 * The starter scheme's questions as options, as the setup page asks them. The answers only choose
 * the folders, their names and the starter rules; chiro keeps them nowhere.
 */
class StarterAnswers : OptionGroup(name = "The starter structure (chiro keeps these answers nowhere)") {
    val use by option(
        "--use",
        metavar = "LIST",
        help =
            "What the vault is for, comma-separated: private, employee, kids, study, business. kids and study " +
                "add to private papers (default: private,employee)",
    ).convert { value -> value.split(',').map { it.trim() }.filter { it.isNotEmpty() } }
    val form by option(
        "--form",
        help =
            "For a business: small (no VAT on its invoices, Kleinunternehmer), vat (charges VAT) or company " +
                "(GmbH, UG, AG) (default: small)",
    ).choice(*FORMS)
    val staff by option("--staff", help = "For a business: it has employees, a mini-job too").flag()
    val country by option(
        "--country",
        help =
            "Where you live or the business is: de, at, ch or other. It names a few folders and sets how long " +
                "business records are kept (default: de)",
    ).choice(*COUNTRIES)

    /** The answers given; a question left out takes the scheme's default. */
    val answers: Map<String, Any>
        get() =
            buildMap {
                use?.let { put("use", it) }
                form?.let { put("form", it) }
                if (staff) put("staff", true)
                country?.let { put("country", it) }
            }

    companion object {
        /** The options the scheme's `form` and `country` take; a test keeps them equal. */
        val FORMS = arrayOf("small", "vat", "company")
        val COUNTRIES = arrayOf("de", "at", "ch", "other")

        /** The options that give [scheme]'s answers, for a line that says what was chosen. */
        fun describe(scheme: StarterScheme): String {
            val answers = scheme.answers
            val use = (answers["use"] as? Collection<*>).orEmpty()
            return buildList {
                add("--use ${use.joinToString(",").ifEmpty { "\"\"" }}")
                if ("business" in use) {
                    add("--form ${answers["form"]}")
                    if (answers["staff"] == true) add("--staff")
                }
                add("--country ${answers["country"]}")
            }.joinToString(" ")
        }
    }
}
