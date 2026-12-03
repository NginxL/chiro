package chiro.cli

import chiro.core.ai.AiSettingsStore
import chiro.core.ai.AiUsage
import chiro.core.ai.Providers
import chiro.core.classify.ClassifierClient
import chiro.core.classify.ClassifierSource
import chiro.core.classify.CloudClassifier
import chiro.core.knownsecrets.KnownSecretsSource
import chiro.core.service.VaultService

/**
 * The vault's cloud classifier for this run, or null: when the vault
 * has none, it is not `active`, [off] switches it off for this run, or no API key is in the
 * environment. A call that fails is echoed: its files keep the rules' suggestions.
 */
internal fun classifier(
    service: VaultService,
    off: Boolean,
    echo: (String) -> Unit,
): CloudClassifier? {
    if (off) {
        if (ClassifierClient.of(service.snapshot!!)?.active ==
            true
        ) {
            echo("Cloud classifier: off for this run (--no-cloud).")
        }
        return null
    }
    // The server's AI providers, when this run shares its data folder; else Anthropic's API alone.
    val settings = AiSettingsStore(AiSettingsStore.locate(service.vault))
    return ClassifierSource(
        service,
        say = echo,
        // Counted into the same months as the server's calls, so a provider's budget holds here too.
        providers = Providers(settings = settings::get, usage = AiUsage.beside(settings.file)),
        secrets = KnownSecretsSource.fromEnvironment(),
    ).current()
}
