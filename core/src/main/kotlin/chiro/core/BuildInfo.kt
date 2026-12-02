package chiro.core

/**
 * Version and commit of the running build. The Docker image sets both from build arguments;
 * a local run reports "dev".
 */
object BuildInfo {
    val version: String = System.getenv("CHIRO_VERSION")?.takeIf { it.isNotBlank() } ?: "dev"
    val commit: String = System.getenv("CHIRO_COMMIT")?.takeIf { it.isNotBlank() } ?: "unknown"
}
