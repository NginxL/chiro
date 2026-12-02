package chiro.core.classify

import chiro.core.config.Environment
import chiro.core.knownsecrets.KnownSecretsSource
import chiro.core.service.VaultService

/**
 * The vault's cloud classifier as it stands now, or null: when
 * `clients.yaml` has none, it is not `active`, or no API key is in the environment (`ANTHROPIC_API_KEY`,
 * `ANTHROPIC_AUTH_TOKEN`, or either's `_FILE`). The server
 * asks on every sync and OCR result; the classifier is built again only when its entry or the
 * key's presence changes, and only then does [say] hear about it. Every failed call goes to [warn].
 */
class ClassifierSource(
    private val service: VaultService,
    private val say: (String) -> Unit,
    private val warn: (String) -> Unit = say,
    private val env: (String) -> String? = { Environment.current[it] },
    private val model: (String) -> ClassifierModel = ::AnthropicModel,
    /** Your own names and numbers, redacted before anything is sent. */
    private val secrets: KnownSecretsSource = KnownSecretsSource.NONE,
) : AutoCloseable {
    private var state: Pair<ClassifierClient?, Boolean>? = null
    private var classifier: CloudClassifier? = null
    private var built: ClassifierModel? = null

    @Synchronized
    fun current(): CloudClassifier? {
        val client = service.snapshot?.let { ClassifierClient.of(it) }?.takeIf { it.active }
        val key = listOf("ANTHROPIC_API_KEY", "ANTHROPIC_AUTH_TOKEN").any { !env(it).isNullOrBlank() }
        val now = client to key
        if (now == state) return classifier
        val before = state
        state = now
        close()
        classifier =
            when {
                client == null -> {
                    if (before?.first != null) say("Cloud classifier: off.")
                    null
                }
                !key -> {
                    say(
                        "Cloud classifier: active, but no ANTHROPIC_API_KEY in the environment; " +
                            "suggestions are the rules' alone.",
                    )
                    null
                }
                else -> {
                    val sends = if (client.excerpt) "file names and redacted excerpts" else "file names only"
                    say(
                        "Cloud classifier: ${client.model} on the classifier view ($sends); every call goes to the audit log.",
                    )
                    val m = model(client.model).also { built = it }
                    CloudClassifier(
                        client,
                        m,
                        service.audit(),
                        onFailure = { warn("Cloud classifier: $it; those files keep the rules' suggestions.") },
                        secrets = secrets::current,
                    )
                }
            }
        return classifier
    }

    @Synchronized
    override fun close() {
        (built as? AutoCloseable)?.close()
        built = null
    }
}
