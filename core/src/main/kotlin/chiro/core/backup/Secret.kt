package chiro.core.backup

/** A secret's value. It never prints: `toString` is `***`, so a log of a configuration shows none. */
class Secret(
    val value: String,
) {
    override fun toString() = "***"
}

/**
 * A secret as chiro reads it ([chiro.core.config.SecretResolver]): its value, where it comes from
 * (the environment's variable, or the web app), or what is wrong.
 */
data class SecretRead(
    val name: String,
    val secret: Secret? = null,
    /** `NAME` or `NAME_FILE`; null when unset or set in the web app. */
    val via: String? = null,
    val problem: String? = null,
    /** Where it stands, for the pages: never its value. */
    val state: chiro.core.config.SecretState =
        chiro.core.config
            .SecretState(name),
)
