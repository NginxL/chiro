package chiro.cli

import chiro.core.plan.PlanRejected
import chiro.core.text.PdfFlags
import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.CliktError
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.types.path

class FlagsCommand : CliktCommand(name = "flags") {
    override fun help(context: Context) =
        "Propose a plan that flags PDFs with hidden text or JavaScript.\n\n" +
            "It checks the PDFs in the vault and the inbox for hidden text, JavaScript and hidden instructions, " +
            "and proposes one plan that adds the flags their notes files miss, for review (chiro plans, chiro " +
            "apply). A flagged document is in quarantine: AI clients never see its values in clear. New documents " +
            "get their flags at intake, import and OCR; this is for those that came in before. It never takes a " +
            "flag off (chiro not-an-attack does). --dry-run lists them; so does chiro doctor."

    private val vault by vaultArgument()
    private val dryRun by option("--dry-run", help = "List what is missing; propose nothing").flag()
    private val apply by option("--apply", help = "Apply the plan at once").flag()

    override fun run() {
        val service = service(vault)
        val missing = PdfFlags.missing(vault, service.snapshot!!)
        if (missing.isEmpty()) {
            echo("No PDF needs a flag it does not have.")
            return
        }
        echo("${plural(missing.size, "PDF")} need${if (missing.size == 1) "s" else ""} flags:")
        missing.forEach {
            echo("  ${it.document.path}")
            echo("    ${it.description}; adds ${it.flags.joinToString()}")
        }
        if (dryRun) return
        val plan =
            try {
                service.propose(missing.map { it.op() }, by = "user")
            } catch (e: PlanRejected) {
                throw CliktError("Not proposed: ${e.why("; ")}", statusCode = 1)
            }
        if (apply) {
            service.apply(plan.id)
            echo("Applied plan ${plan.id.takeLast(6)}; undo with: chiro undo $vault ${plan.id.takeLast(6)}")
        } else {
            val short = plan.id.takeLast(6)
            echo("Proposed plan $short. Review it with chiro plans $vault, apply it with chiro apply $vault $short.")
        }
    }
}
