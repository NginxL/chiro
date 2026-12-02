package chiro.core.vault

import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.isDirectory
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name

/** A Johnny.Decimal folder recognised by its number. */
sealed interface JdFolder {
    val name: String

    /** "10-19" for an area. */
    data class Area(
        val digit: Int,
        override val name: String,
        val canonical: Boolean,
    ) : JdFolder {
        val number get() = "${digit}0-${digit}9"
    }

    /** "12" for a category. */
    data class Category(
        val number: Int,
        override val name: String,
    ) : JdFolder

    /** "12.02" for an ID. */
    data class Id(
        val category: Int,
        val number: Int,
        override val name: String,
    ) : JdFolder {
        val code get() = "%02d.%02d".format(category, number)
    }
}

object JohnnyDecimal {
    private val area = Regex("""^(\d)0-(\d)9 (.+)$""")
    private val shortArea = Regex("""^(\d)0 (.+)$""")
    private val category = Regex("""^(\d\d) (.+)$""")
    private val id = Regex("""^(\d\d)\.(\d\d) (.+)$""")

    /** Parses a folder name at the vault root, or null when it is not an area. */
    fun area(folderName: String): JdFolder.Area? {
        area.matchEntire(folderName)?.let { m ->
            val (first, last, name) = m.destructured
            return if (first == last) JdFolder.Area(first.toInt(), name, canonical = true) else null
        }
        return shortArea.matchEntire(folderName)?.let { m ->
            JdFolder.Area(m.groupValues[1].toInt(), m.groupValues[2], canonical = false)
        }
    }

    /** Parses a folder name inside an area, or null when it is not a category of that area. */
    fun category(
        folderName: String,
        area: JdFolder.Area,
    ): JdFolder.Category? =
        category.matchEntire(folderName)?.let { m ->
            val number = m.groupValues[1].toInt()
            if (number / 10 == area.digit) JdFolder.Category(number, m.groupValues[2]) else null
        }

    /** Parses a folder name inside a category, or null when it is not an ID of that category. */
    fun id(
        folderName: String,
        category: JdFolder.Category,
    ): JdFolder.Id? =
        id.matchEntire(folderName)?.let { m ->
            val (cat, number, name) = m.destructured
            if (cat.toInt() == category.number && number.toInt() in 1..99) {
                JdFolder.Id(cat.toInt(), number.toInt(), name)
            } else {
                null
            }
        }

    /** Every area, category and ID folder under [root], by vault-relative path. */
    fun folders(root: Path): List<String> {
        fun dirs(path: String): List<String> =
            root
                .resolve(path)
                .takeIf { it.isDirectory() }
                ?.listDirectoryEntries()
                ?.filter { it.isDirectory() && !it.name.startsWith(".") }
                ?.map { if (path.isEmpty()) it.name else "$path/${it.name}" }
                .orEmpty()
        return dirs("")
            .filter { Location.of(it).area != null }
            .flatMap { area ->
                val categories = dirs(area).filter { Location.of(it).category != null }
                listOf(area) + categories + categories.flatMap { dirs(it).filter { id -> Location.of(id).id != null } }
            }
    }

    /**
     * The folder [path] names now: [path] itself when it is there; else, for an ID
     * folder or a folder in one, the same place in the ID folder of its category with the same name
     * after the number, as after a renumbering, else in the one that has its number now, as after a
     * rename; else [path].
     */
    fun current(
        root: Path,
        path: String,
    ): String {
        val place = Location.of(path)
        val id = place.id?.takeIf { place.zone == Location.Zone.VAULT } ?: return path
        val home = path.split('/').take(3).joinToString("/")
        if (Files.isDirectory(root.resolve(home))) return path
        val all = folders(root)
        val sameName =
            all.filter { folder ->
                val other = Location.of(folder).id
                other != null && other.category == id.category && other.name == id.name
            }
        return (sameName.singleOrNull() ?: all.firstOrNull { Location.of(it).number == id.code })
            ?.let { it + path.removePrefix(home) }
            ?: path
    }
}
