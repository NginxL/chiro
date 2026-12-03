package chiro.core.clients

import chiro.core.classify.ClassifierClient
import chiro.core.journal.JournalEvent
import chiro.core.policy.Policies
import chiro.core.policy.TierResolver
import chiro.core.service.VaultService
import chiro.core.util.Ulid
import chiro.core.vault.Location
import chiro.core.vault.VaultSnapshot
import java.time.Clock
import java.time.OffsetDateTime
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit

/** A client just created, with its token: shown once, kept nowhere. */
class CreatedClient(
    val client: ApiClient,
    val token: String,
)

/** A client's limit from [from] (as the gate applies it) to [to], and how many filed documents lie in between, by tier. */
data class LimitChange(
    val client: ApiClient,
    val from: String,
    val to: String,
    val raises: Boolean,
    val documents: Map<String, Int>,
)

/**
 * The vault owner's changes to `clients.yaml`: the server CLI until the web app
 * offers the same. Each change is written under the vault lock and journalled as
 * `client.changed`, `by: user`. No client can reach any of this.
 */
class ClientAdmin(
    private val service: VaultService,
    private val clock: Clock = Clock.systemDefaultZone(),
    /** Whether the server redacts (a PII detector is configured): what limits it can serve. */
    val redacts: Boolean = false,
) {
    private val snapshot: VaultSnapshot get() = service.snapshot ?: service.sync().let { service.snapshot!! }

    fun list(): List<ApiClient> = ClientRegistry.of(snapshot).clients

    fun policies(): Policies = Policies.of(snapshot) ?: throw IllegalStateException("the vault has no policies.yaml")

    /** A new client with the defaults: [trust], the most open tier, no writes. */
    fun add(
        name: String,
        trust: Trust = Trust.CLOUD,
    ): CreatedClient {
        require(name.isNotBlank()) { "a client needs a name" }
        val token = Tokens.generate()
        var created: ApiClient? = null
        service.changeSystemFile(ClientRegistry.FILE) { text, snapshot ->
            val policies = Policies.of(snapshot) ?: throw IllegalStateException("the vault has no policies.yaml")
            val client =
                ApiClient(
                    id = Ulid.next(clock.instant()),
                    name = name.trim(),
                    trust = trust,
                    tierLimit = policies.tiers.first().id,
                    writeMode = WriteMode.NONE,
                    tokenSha256 = Tokens.sha256(token),
                    created = now(),
                )
            created = client
            ClientsFile.add(text ?: ClientsFile.EMPTY, client) to listOf(event(client, "added"))
        }
        return CreatedClient(created!!, token)
    }

    /** Marks a client revoked: its token stops working with the next request. */
    fun revoke(id: String): ApiClient {
        val client = connectable(id)
        val at = now()
        service.changeSystemFile(ClientRegistry.FILE) { text, _ ->
            ClientsFile.revoke(text!!, client.id, at) to listOf(event(client, "revoked"))
        }
        return client.copy(revoked = at)
    }

    /** What setting [id]'s limit to [tier] would do; refuses a limit chiro cannot serve. */
    fun previewLimit(
        id: String,
        tier: String,
    ): LimitChange {
        val client = connectable(id)
        val policies = policies()
        require(policies.isKnown(tier)) {
            "There is no tier \"$tier\". The tiers are ${policies.tiers.joinToString { it.id }}."
        }
        require(tier != policies.serverOnly) {
            "\"$tier\" is server-only: no client can be given it"
        }
        val servable = ClientLimits.servable(policies, client.trust, redacts)
        require(policies.rank(tier) <= policies.rank(servable)) {
            "a ${client.trust.wire} client can be given at most \"$servable\" here: what lies beyond needs " +
                "redaction, and no PII detector is configured (CHIRO_PII_URL)"
        }
        val from = client.limit(policies, redacts)
        val (low, high) = listOf(policies.rank(from), policies.rank(tier)).sorted()
        val resolver = TierResolver(policies, snapshot.folderNotes)
        val between =
            snapshot.documents
                .filter { it.location.zone == Location.Zone.VAULT && it.meta.id != null }
                .map { resolver.resolve(it).effective }
                .filter { policies.rank(it) in (low + 1)..high }
                .groupingBy { it }
                .eachCount()
                .toSortedMap(compareBy { policies.rank(it) })
        return LimitChange(client, from, tier, policies.rank(tier) > policies.rank(from), between)
    }

    fun setLimit(
        id: String,
        tier: String,
    ): LimitChange {
        val change = previewLimit(id, tier)
        val client = change.client
        service.changeSystemFile(ClientRegistry.FILE) { text, _ ->
            val written = client.tierLimit ?: "-"
            ClientsFile.setLimit(text!!, client.id, tier) to listOf(event(client, "tier_limit $written -> $tier"))
        }
        return change.copy(client = client.copy(tierLimit = tier))
    }

    /** Lets [id] propose plans (`approve`; `auto` counts as `approve` until auto-apply rules exist) or not (`none`). */
    fun setWriteMode(
        id: String,
        mode: WriteMode,
    ): ApiClient {
        val client = connectable(id)
        service.changeSystemFile(ClientRegistry.FILE) { text, _ ->
            ClientsFile.setWriteMode(text!!, client.id, mode) to
                listOf(event(client, "write_mode ${client.writeMode.wire} -> ${mode.wire}"))
        }
        return client.copy(writeMode = mode)
    }

    /**
     * Lets [id] add documents to the inbox (`add_to_inbox`), or not. Turned off, its upload links
     * that are still open stop working too: each is checked against `clients.yaml` when it is used.
     */
    fun setAddToInbox(
        id: String,
        on: Boolean,
    ): ApiClient {
        val client = connectable(id)
        service.changeSystemFile(ClientRegistry.FILE) { text, _ ->
            ClientsFile.setAddToInbox(text!!, client.id, on) to
                listOf(event(client, "add_to_inbox ${client.addToInbox} -> $on"))
        }
        return client.copy(addToInbox = on)
    }

    /**
     * Turns the cloud classifier [id] on or off: with it on, new inbox
     * files' names and redacted excerpts go to the model in its entry, given an API key in the
     * server's environment.
     */
    fun setClassifierActive(
        id: String,
        active: Boolean,
    ): ApiClient {
        val client = ClientRegistry.of(snapshot).find(id) ?: throw IllegalArgumentException("no client $id")
        require(client.kind == ClassifierClient.KIND && client.revoked == null) {
            "${client.name} is not chiro's cloud classifier"
        }
        val was = ClassifierClient.of(snapshot)?.takeIf { it.id == client.id }?.active ?: false
        service.changeSystemFile(ClientRegistry.FILE) { text, _ ->
            ClientsFile.setActive(text!!, client.id, active) to listOf(event(client, "active $was -> $active"))
        }
        return client
    }

    /**
     * Gives the cloud classifier [id] another [model], at [provider], one of the server's AI
     * providers. What it sends stays the same: the classifier view, redacted.
     */
    fun setClassifierModel(
        id: String,
        provider: String,
        model: String,
    ): ApiClient {
        val client = ClientRegistry.of(snapshot).find(id) ?: throw IllegalArgumentException("no client $id")
        require(client.kind == ClassifierClient.KIND && client.revoked == null) {
            "${client.name} is not chiro's cloud classifier"
        }
        val was = ClassifierClient.of(snapshot)?.takeIf { it.id == client.id }
        service.changeSystemFile(ClientRegistry.FILE) { text, _ ->
            ClientsFile.setClassifierModel(text!!, client.id, provider, model) to
                listOf(event(client, "model ${was?.provider}/${was?.model} -> $provider/$model"))
        }
        return client
    }

    private fun connectable(id: String): ApiClient {
        val client = ClientRegistry.of(snapshot).find(id) ?: throw IllegalArgumentException("no client $id")
        require(client.kind == null) { "${client.name} is chiro's own ${client.kind}; it has no token or limit" }
        require(client.revoked == null) { "${client.name} was revoked on ${client.revoked}" }
        return client
    }

    private fun event(
        client: ApiClient,
        change: String,
    ) = JournalEvent(type = JournalEvent.CLIENT_CHANGED, by = "user", client = client.id, change = change)

    private fun now(): String =
        OffsetDateTime.now(clock).truncatedTo(ChronoUnit.SECONDS).format(DateTimeFormatter.ISO_OFFSET_DATE_TIME)
}
