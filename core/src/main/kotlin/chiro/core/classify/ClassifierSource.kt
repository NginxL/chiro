package chiro.core.classify

import chiro.core.ai.Provider
import chiro.core.ai.Providers
import chiro.core.config.SecretState
import chiro.core.knownsecrets.KnownSecretsSource
import chiro.core.service.VaultService

/**
 * The vault's cloud classifier as it stands now, or null: when `clients.yaml` has none, it is not
 * `active`, its provider is not set up, or that provider has no key. The server asks on every sync
 * and OCR result; the classifier is built again only when its entry, its provider or its key changes, and only then does [say] hear about it. Every
 * failed call goes to [warn].
 */
class ClassifierSource(
    private val service: VaultService,
    private val say: (String) -> Unit,
    private val warn: (String) -> Unit = say,
    /** The server's AI providers; without settings, Anthropic's API alone. */
    private val providers: Providers = Providers(),
    private val model: (Provider, String) -> ClassifierModel = providers::classifierModel,
    /** Your own names and numbers, redacted before anything is sent. */
    private val secrets: KnownSecretsSource = KnownSecretsSource.NONE,
) : AutoCloseable {
    /**
     * What the classifier was built from: its entry, its provider as set, why it cannot be called,
     * and where its key comes from (a key replaced in the web app has another time).
     */
    private data class State(
        val client: ClassifierClient?,
        val provider: Provider?,
        val unusable: String?,
        val key: SecretState? = null,
    )

    private var state: State? = null
    private var classifier: CloudClassifier? = null
    private var built: ClassifierModel? = null

    @Synchronized
    fun current(): CloudClassifier? {
        val client = service.snapshot?.let { ClassifierClient.of(it) }?.takeIf { it.active }
        val provider = client?.let { providers.find(it.provider) }
        val now =
            State(client, provider, provider?.let { providers.unusable(it) }, provider?.let { providers.key(it).state })
        if (now == state) return classifier
        val before = state
        state = now
        close()
        classifier =
            when {
                client == null -> {
                    if (before?.client != null) say("Cloud classifier: off.")
                    null
                }
                provider == null -> {
                    say(
                        "Cloud classifier: active, but its provider \"${client.provider}\" is not set up " +
                            "(AI providers page); suggestions are the rules' alone.",
                    )
                    null
                }
                now.unusable != null -> {
                    say("Cloud classifier: active, but ${now.unusable}; suggestions are the rules' alone.")
                    null
                }
                else -> {
                    val sends = if (client.excerpt) "file names and redacted excerpts" else "file names only"
                    val where = if (provider.builtIn) "" else " at ${provider.name}"
                    say(
                        "Cloud classifier: ${client.model}$where on the classifier view ($sends); " +
                            "every call goes to the audit log.",
                    )
                    val m = model(provider, client.model).also { built = it }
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
