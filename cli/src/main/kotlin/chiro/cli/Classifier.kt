package chiro.cli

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
    return ClassifierSource(service, say = echo, secrets = KnownSecretsSource.fromEnvironment()).current()
}
