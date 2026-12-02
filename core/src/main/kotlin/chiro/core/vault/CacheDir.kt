package chiro.core.vault

import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.isRegularFile
import kotlin.io.path.readText
import kotlin.io.path.writeText

/**
 * chiro's cache folder and the standard `CACHEDIR.TAG` in it
 * (https://bford.info/cachedir/), so restic and Borg skip it. Whatever creates the folder, the
 * tag comes with it, also after someone deleted `.chiro/`.
 */
object CacheDir {
    const val NAME = ".chiro"
    const val TAG = "CACHEDIR.TAG"
    private const val SIGNATURE = "Signature: 8a477f597d28d172789f06886806bc55"
    private const val TEXT =
        "$SIGNATURE\n" +
            "# This file is a cache directory tag created by chiro.\n" +
            "# Everything in .chiro/ is rebuilt by `chiro reindex`.\n"

    /** Creates [dir] (a vault's `.chiro/`, or a cache folder of its own) with its tag, if missing. */
    fun ensure(dir: Path): Path {
        dir.createDirectories()
        if (!isTagged(dir)) {
            runCatching {
                val temp = Files.createTempFile(dir, TAG, ".tmp")
                temp.writeText(TEXT)
                Files.move(temp, dir.resolve(TAG), java.nio.file.StandardCopyOption.REPLACE_EXISTING)
            }
        }
        return dir
    }

    /** Whether [dir] carries a valid tag. */
    fun isTagged(dir: Path): Boolean {
        val tag = dir.resolve(TAG)
        return tag.isRegularFile() && runCatching { tag.readText().startsWith(SIGNATURE) }.getOrDefault(false)
    }

    /** `.chiro/` without its tag: what `chiro doctor` reports. Nothing when there is no `.chiro/`. */
    fun problem(vault: Path): Problem? {
        val dir = vault.resolve(NAME)
        if (!dir.exists() || isTagged(dir)) return null
        return Problem(
            Problem.Code.MISSING_CACHEDIR_TAG,
            "$NAME/$TAG",
            "missing or not a cache directory tag, so backups take the cache too; any chiro command that syncs writes it",
        )
    }
}
