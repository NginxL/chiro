package chiro.core.ai

import chiro.core.config.DataDir
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.time.Clock
import java.time.LocalDate
import java.time.YearMonth
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText

/** The tokens chiro's calls to one provider used in one calendar month. */
@Serializable
data class MonthUsage(
    val inputTokens: Long = 0,
    val outputTokens: Long = 0,
    /** The calls chiro made, whether or not the provider said what they used. */
    val calls: Long = 0,
) {
    /** What counts against a budget: what went in and what came out. */
    val tokens: Long get() = inputTokens + outputTokens
}

/**
 * What chiro's own calls to each provider used, per calendar month in this server's time zone: the
 * classifier's calls and the chats'. It is kept in `ai-usage.json` in chiro's data folder, beside
 * the settings that name the providers, and holds counts only: no text, no model's answer. The
 * file is read for every question and every count, so a `chiro` command that shares the data
 * folder counts into the same months.
 */
class AiUsage(
    private val file: Path,
    private val clock: Clock = Clock.systemDefaultZone(),
) {
    @Serializable
    private data class Stored(
        /** `2026-12` to provider id to what its calls used. */
        val months: Map<String, Map<String, MonthUsage>> = emptyMap(),
    )

    /** The month that counts now. */
    fun month(): YearMonth = YearMonth.now(clock)

    /** What the calls to [provider] used in [month]. */
    fun of(
        provider: String,
        month: YearMonth = month(),
    ): MonthUsage = synchronized(LOCK) { read().months[month.toString()]?.get(provider) ?: MonthUsage() }

    /**
     * Counts one call to [provider] in the month that runs now. A provider that does not say what
     * a call used counts as a call with no tokens: chiro makes no guess.
     */
    fun add(
        provider: String,
        inputTokens: Long?,
        outputTokens: Long?,
    ) {
        synchronized(LOCK) {
            val key = month().toString()
            val stored = read()
            val before = stored.months[key].orEmpty()
            val was = before[provider] ?: MonthUsage()
            val now =
                MonthUsage(
                    inputTokens = was.inputTokens + (inputTokens ?: 0).coerceAtLeast(0),
                    outputTokens = was.outputTokens + (outputTokens ?: 0).coerceAtLeast(0),
                    calls = was.calls + 1,
                )
            val months = stored.months + (key to (before + (provider to now)))
            // A year of months is kept: enough to look back, and the file stays small.
            write(
                Stored(
                    months
                        .toSortedMap()
                        .entries
                        .toList()
                        .takeLast(MONTHS_KEPT)
                        .associate { it.key to it.value },
                ),
            )
        }
    }

    private fun read(): Stored =
        file
            .takeIf { it.exists() }
            ?.let { runCatching { JSON.decodeFromString(Stored.serializer(), it.readText()) }.getOrNull() }
            ?: Stored()

    private fun write(stored: Stored) {
        Files.createDirectories(file.parent)
        val temp = file.resolveSibling(".${file.fileName}.tmp")
        temp.writeText(JSON.encodeToString(Stored.serializer(), stored))
        Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
    }

    companion object {
        const val MONTHS_KEPT = 12

        /** One lock for the whole process: the server may hold more than one view of the same file. */
        private val LOCK = Any()

        private val JSON =
            Json {
                ignoreUnknownKeys = true
                prettyPrint = true
            }

        /** `ai-usage.json` beside [settings], the file that names the providers: chiro's data folder. */
        fun beside(settings: Path): AiUsage = AiUsage(settings.resolveSibling(DataDir.AI_USAGE))
    }
}

/**
 * A provider's month: what chiro's calls to it used, its budget if it has one, and the estimate
 * its prices give. The estimate is for reading only; nothing but the tokens ever stops a call.
 */
data class Spent(
    val provider: Provider,
    val used: MonthUsage,
    /** The first day of the next month: the budget starts again then. */
    val resets: LocalDate,
) {
    val budget: Long? get() = provider.budgetTokens

    /** Whether the budget is used up: no new call starts until [resets], or until it is raised. */
    val exhausted: Boolean get() = budget?.let { used.tokens >= it } ?: false

    /** What the month's tokens cost at the provider's prices; null when it has none. */
    val cost: Double? get() = provider.estimate(used.inputTokens, used.outputTokens)

    /** Why no call starts, as two sentences for the owner. */
    fun message(): String =
        "Monthly budget of \"${provider.name}\" is used up ($counts). It starts again on $day, or $RAISE."

    /** The same inside a sentence, after "but" or a colon. */
    fun reason(): String = "its monthly budget is used up ($counts); it starts again on $day, or $RAISE"

    private val counts: String get() = "${TokenCount.short(used.tokens)} of ${TokenCount.short(budget ?: 0)} tokens"
    private val day: String get() = DAY.format(resets)

    private companion object {
        const val RAISE = "raise it under AI providers"
        val DAY: DateTimeFormatter = DateTimeFormatter.ofPattern("d MMMM", Locale.ENGLISH)
    }
}

/** A number of tokens, short: 950, 18.4k, 2.0M. */
object TokenCount {
    fun short(tokens: Long): String =
        when {
            tokens < 1_000 -> tokens.toString()
            tokens < 99_950 -> String.format(Locale.ROOT, "%.1fk", tokens / 1_000.0)
            tokens < 999_500 -> "${Math.round(tokens / 1_000.0)}k"
            else -> String.format(Locale.ROOT, "%.1fM", tokens / 1_000_000.0)
        }
}

/** A call that did not start because its provider's monthly budget is used up. */
class BudgetReached(
    val spent: Spent,
) : ModelCallFailed(spent.reason())
