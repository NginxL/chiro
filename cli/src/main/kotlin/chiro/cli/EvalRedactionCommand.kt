package chiro.cli

import chiro.core.knownsecrets.KnownSecretsSource
import chiro.core.knownsecrets.KnownSecretsUnavailable
import chiro.core.pii.PiiDetector
import chiro.core.redaction.RecallEval
import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.CliktError
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.ProgramResult
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.types.path

/**
 * `chiro eval-redaction`: redaction recall against its targets on labelled text, with the
 * known-secrets list and the PII service as configured. Prints counts only, never text.
 */
class EvalRedactionCommand : CliktCommand(name = "eval-redaction") {
    override fun help(context: Context) =
        "For development: measure redaction recall on labelled text.\n\n" +
            "Per type, for the known-secrets list, the PII detector and both together, and for your own data. " +
            "Counts only. Exit 1 when a target is missed (own data 99 %, every type 90 %)."

    override val hiddenFromHelp = true

    private val labels by option(
        "--labels",
        help = "A folder of labelled documents: text/<doc>.txt and labels/labels.jsonl",
    ).path(mustExist = true, canBeFile = false)
    private val synthetic by option(
        "--synthetic",
        help = "JSON Lines with text and entities (evals/pii-synthetic.jsonl)",
    ).path(mustExist = true, canBeDir = false)
    private val noDetector by option("--no-detector", help = "The known-secrets list alone").flag()

    override fun run() {
        val documents =
            when {
                labels != null -> RecallEval.labelled(labels!!)
                synthetic != null -> RecallEval.synthetic(synthetic!!)
                else -> throw CliktError("give --labels or --synthetic", statusCode = 2)
            }
        val secrets =
            try {
                KnownSecretsSource.fromEnvironment().current()
            } catch (e: KnownSecretsUnavailable) {
                throw CliktError(e.message, statusCode = 2)
            }
        val detector: PiiDetector? = if (noDetector) null else PiiDetector.fromEnvironment()
        if (!noDetector && detector == null) echo("No PII detector (CHIRO_PII_URL): the list alone.")
        if (secrets.isEmpty) echo("The known-secrets list is empty or not configured.")
        val report = RecallEval(secrets, detector).run(documents)
        echo(report.table())
        if (!report.meets()) throw ProgramResult(1)
    }
}
