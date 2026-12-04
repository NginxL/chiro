package chiro.server.web

import chiro.core.BuildInfo
import chiro.core.config.StoreStatus
import chiro.core.knownsecrets.KnownSecretsUnavailable
import chiro.core.ocr.OcrNeeds
import chiro.core.service.VaultFacts
import chiro.core.vault.Location
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import kotlinx.serialization.Serializable

@Serializable
data class Overview(
    val version: String,
    val commit: String,
    val vault: String,
    val filed: Int,
    val inbox: Int,
    val trash: Int,
    /** Filed documents in quarantine: a check's flag on them. */
    val quarantined: Int = 0,
    /** Documents in the inbox in quarantine. */
    val quarantinedInbox: Int = 0,
    /** Filed documents per effective tier, most open first. */
    val tiers: List<TierCount>,
    val pendingPlans: Int,
    val clientPlans: Int,
    val pendingApprovals: Int,
    val lastSync: String? = null,
    val lastFullScan: String? = null,
    /** `ready`, `building 312/2270`, …; null without an embedder. */
    val semanticSearch: String? = null,
    /** `ready`, `analysing 12/54`, …; null without a PII service. */
    val piiDetection: String? = null,
    /** `idle`, `working`, `off` or `unavailable: …`. */
    val ocr: String? = null,
    val injection: String? = null,
    /** `12 entries`, `not configured` or `unusable: …`. */
    val knownSecrets: String,
    val pushes: Boolean,
    val publicUrl: String? = null,
    /** `ok`, `running`, `failed: …`, `overdue`, `no backup yet`; null when backups are off. */
    val backup: String? = null,
    /** When the last snapshot was made. */
    val backupAt: String? = null,
    /** The doctor's last check: its problems, notices and when it finished; null before the first. */
    val doctor: DoctorSummary? = null,
    /** Counts, sizes, text, format. */
    val facts: VaultFacts? = null,
    /** Documents the PII check has analysed, of those that need it; null without one or before its first pass. */
    val piiCoverage: Coverage? = null,
    /** Documents the injection classifier has checked as they are, of those it reads. */
    val injectionCoverage: Coverage? = null,
)

@Serializable
data class DoctorSummary(
    val problems: Int,
    val notices: Int,
    val finished: String,
    val running: Boolean = false,
)

@Serializable
data class Coverage(
    val done: Int,
    val of: Int,
)

@Serializable
data class TierCount(
    val tier: String,
    val name: String,
    val documents: Int,
)

@Serializable
data class Counts(
    val inbox: Int,
    val plans: Int,
    val approvals: Int,
    /** Where backups go off the server without a password, for the warning bar; each its own. */
    val unencryptedBackups: List<String> = emptyList(),
    /** What to do while the keys and passwords set in the web app cannot be read, for the warning bar. */
    val keysLocked: String? = null,
)

/** What the start page shows: counts, what waits for the owner, and how the background work stands. */
internal fun Route.overviewRoutes(context: OwnerContext) {
    // What waits for the owner, for the navigation's badges; cheap enough to ask every minute.
    get("/counts") {
        call.respond(
            Counts(
                inbox = context.vault.inboxDocuments,
                plans = context.vault.pendingPlans().size,
                approvals = context.approvals.pending().size,
                unencryptedBackups = context.backups?.unencryptedRemotes().orEmpty(),
                keysLocked =
                    context.secretResolver
                        .status()
                        .takeIf { it.state == StoreStatus.LOCKED }
                        ?.message,
            ),
        )
    }
    get("/overview") {
        val snapshot = context.snapshot()
        val policies = context.policies(snapshot)
        val resolver = context.resolver(snapshot)
        val filed = snapshot.documents.filter { it.location.zone == Location.Zone.VAULT }
        val byTier = filed.groupingBy { resolver.resolve(it).effective }.eachCount()
        val plans = context.vault.pendingPlans()
        val workers = context.workers()
        val secrets =
            when {
                !context.secrets.configured -> "not configured"
                else ->
                    try {
                        "${context.secrets.current().entries.size} entries"
                    } catch (e: KnownSecretsUnavailable) {
                        "unusable: ${e.message}"
                    }
            }
        call.respond(
            Overview(
                version = BuildInfo.version,
                commit = BuildInfo.commit,
                vault =
                    context.vault.vault.fileName
                        .toString(),
                filed = filed.size,
                inbox = snapshot.documents.count { it.location.zone == Location.Zone.INBOX },
                trash = snapshot.documents.count { it.location.zone == Location.Zone.TRASH },
                quarantined = filed.count { it.meta.flags.isNotEmpty() },
                quarantinedInbox =
                    snapshot.documents.count {
                        it.location.zone == Location.Zone.INBOX && it.meta.flags.isNotEmpty()
                    },
                tiers = policies.tiers.map { TierCount(it.id, it.name, byTier[it.id] ?: 0) },
                pendingPlans = plans.size,
                clientPlans = plans.count { it.byClient },
                pendingApprovals = context.approvals.pending().size,
                lastSync = context.vault.lastSync?.toString(),
                lastFullScan = context.vault.lastFullScan?.toString(),
                semanticSearch = context.vault.semanticSearch,
                piiDetection = workers.pii,
                ocr = workers.ocr,
                injection = workers.injection,
                knownSecrets = secrets,
                pushes = context.pushes,
                publicUrl = context.publicUrl,
                backup = context.backups?.status(),
                backupAt = context.backups?.lastSnapshot()?.time,
                doctor =
                    context.doctor?.let { runs ->
                        val state = runs.state()
                        state.last?.let { DoctorSummary(it.problems, it.notices, it.finished, state.running != null) }
                    },
                facts = VaultFacts.of(snapshot, OcrNeeds.of(context.vault.vault)),
                piiCoverage = workers.piiCoverage?.let { Coverage(it.first, it.second) },
                injectionCoverage = workers.injectionCoverage?.let { Coverage(it.first, it.second) },
            ),
        )
    }
}
