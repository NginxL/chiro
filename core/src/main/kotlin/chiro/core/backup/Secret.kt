package chiro.core.backup

/** A secret's value. It never prints: `toString` is `***`, so a log of a configuration shows none. */
class Secret(
    val value: String,
) {
    override fun toString() = "***"
}

/**
 * A secret as chiro's environment gives it ([chiro.core.config.Environment]): its value,
 * which variable set it, or what is wrong.
 */
data class SecretRead(
    val name: String,
    val secret: Secret? = null,
    /** `NAME` or `NAME_FILE`; null when unset. */
    val via: String? = null,
    val problem: String? = null,
)
