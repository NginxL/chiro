package chiro.server

import chiro.core.BuildInfo
import chiro.core.ai.AiSettings
import chiro.core.ai.AiSettingsStore
import chiro.core.ai.AiUsage
import chiro.core.ai.Providers
import chiro.core.approval.Approvals
import chiro.core.approval.Notifier
import chiro.core.backup.BackupControl
import chiro.core.backup.BackupSettingsStore
import chiro.core.backup.Mounts
import chiro.core.chat.ChatAgent
import chiro.core.chat.Conversations
import chiro.core.classify.ClassifierSource
import chiro.core.config.DataDir
import chiro.core.config.Environment
import chiro.core.config.SecretNames
import chiro.core.config.SecretResolver
import chiro.core.config.SecretStore
import chiro.core.config.StoreStatus
import chiro.core.gateway.ClientInbox
import chiro.core.gateway.Gateway
import chiro.core.init.NotAVault
import chiro.core.init.VaultFolder
import chiro.core.init.VaultInitializer
import chiro.core.intake.Capture
import chiro.core.knownsecrets.KnownSecretsSource
import chiro.core.knownsecrets.KnownSecretsUnavailable
import chiro.core.mail.ImapSession
import chiro.core.mail.MailAccount
import chiro.core.mail.MailControl
import chiro.core.mail.MailSettingsStore
import chiro.core.mail.MailStateStore
import chiro.core.mirror.MirrorRegistry
import chiro.core.mirror.Mirrors
import chiro.core.ocr.OcrTools
import chiro.core.ocr.OcrWorker
import chiro.core.ocr.VaultOcr
import chiro.core.owner.Passkeys
import chiro.core.pii.InjectionClassifier
import chiro.core.pii.InjectionWorker
import chiro.core.pii.PiiDetector
import chiro.core.pii.PiiStore
import chiro.core.pii.PiiWorker
import chiro.core.redaction.GatewayRedaction
import chiro.core.service.VaultService
import chiro.core.service.VaultWatcher
import chiro.server.mcp.mcpGateway
import chiro.server.web.ApiError
import chiro.server.web.ApiException
import chiro.server.web.ChatTurns
import chiro.server.web.DoctorRuns
import chiro.server.web.FOREIGN_VAULT
import chiro.server.web.ImportSessions
import chiro.server.web.Jobs
import chiro.server.web.NO_VAULT
import chiro.server.web.OwnerContext
import chiro.server.web.PasskeySessions
import chiro.server.web.SessionInfo
import chiro.server.web.SetupGate
import chiro.server.web.SetupInfo
import chiro.server.web.UPLOAD_PATH
import chiro.server.web.Workers
import chiro.server.web.ownerApi
import chiro.server.web.sentence
import chiro.server.web.uploadLinkRoutes
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.ApplicationStopped
import io.ktor.server.application.ServerReady
import io.ktor.server.application.createApplicationPlugin
import io.ktor.server.application.hooks.ResponseSent
import io.ktor.server.application.install
import io.ktor.server.engine.defaultExceptionStatusCode
import io.ktor.server.engine.embeddedServer
import io.ktor.server.http.content.ignoreFiles
import io.ktor.server.http.content.singlePageApplication
import io.ktor.server.netty.Netty
import io.ktor.server.plugins.BadRequestException
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.plugins.partialcontent.PartialContent
import io.ktor.server.plugins.statuspages.StatusPages
import io.ktor.server.request.httpMethod
import io.ktor.server.request.path
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import io.ktor.util.AttributeKey
import io.ktor.util.cio.ChannelIOException
import io.ktor.utils.io.ClosedByteChannelException
import kotlinx.serialization.Serializable
import org.slf4j.LoggerFactory
import org.slf4j.bridge.SLF4JBridgeHandler
import java.net.BindException
import java.nio.channels.ClosedChannelException
import java.nio.file.Files
import java.nio.file.Path
import java.util.Locale
import java.util.concurrent.CancellationException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.system.exitProcess

@Serializable
data class Health(
    val status: String,
)

@Serializable
data class VersionInfo(
    val version: String,
    val commit: String,
)

/** Counts only, and open to anyone on the network: nothing here names a document. Clients use /mcp. */
@Serializable
data class Status(
    val vault: Boolean,
    val filedDocuments: Int = 0,
    val inboxDocuments: Int = 0,
    val journalSeq: Long = 0,
    val lastSync: String? = null,
    /** `ready`, `building 312/2270`, `queued` or `waiting: …`; absent without an embedder. */
    val semanticSearch: String? = null,
    /** `ready`, `analysing 12/54`, `queued` or `waiting: …`; absent without a PII service. */
    val piiDetection: String? = null,
)

fun main() {
    // What chiro says to machines and in the log is English, whatever the host's language: a
    // client's argument errors, numbers, the libraries' own messages.
    Locale.setDefault(Locale.ROOT)
    // One log in one format: java.util.logging (Lucene) into logback. System.Logger (core) finds
    // logback by itself, through slf4j-jdk-platform-logging.
    SLF4JBridgeHandler.removeHandlersForRootLogger()
    SLF4JBridgeHandler.install()
    val port = LogLines.port()
    val folders = LoggerFactory.getLogger("chiro.setup")
    folders.info(LogLines.version(port))
    // Another program on the port: stop here, before the vault service starts OCR, plans or mirrors.
    LogLines.portProblem(port)?.let {
        folders.error(it)
        exitProcess(1)
    }
    // A folder chiro cannot write fails later and less clearly; say who owns it now.
    System.getenv("CHIRO_VAULT")?.takeIf { it.isNotBlank() }?.let { v ->
        Environment.unwritable(Path.of(v), "the vault folder")?.let { folders.error(it) }
    }
    val unusable =
        Environment.unwritable(DataDir.named(), "the data folder")
            ?: DataDir.named().takeIf { Files.isDirectory(it) && Mounts.inContainerLayer(it) }?.let {
                "the data folder $it is not mounted, and what chiro kept there would go with the container"
            }
    unusable?.let {
        folders.warn(
            "$it; until then imports wait in a temporary folder, mirrors are off, and passkeys, sessions " +
                "and the backups' status stay in the vault's .chiro/",
        )
    }
    // The server embeds in the background: the vault's changes never wait for it.
    val vault =
        System.getenv("CHIRO_VAULT")?.takeIf { it.isNotBlank() }?.let {
            VaultService(Path.of(it), embedInBackground = true, indexInBackground = true)
        }
    try {
        embeddedServer(Netty, port = port, host = "0.0.0.0") { chiroModule(vault, port = port) }.start(wait = true)
    } catch (e: BindException) {
        // Taken between the check and now.
        folders.error(LogLines.portProblem(port, e))
        exitProcess(1)
    }
}

fun Application.chiroModule(
    vault: VaultService? = null,
    /** chiro's data folder: `CHIRO_DATA`, else `/data`; null for a run without one. */
    data: java.nio.file.Path? = DataDir.locate(),
    /** Where the Backups page keeps its settings: `settings.json` in the data folder, unless given. */
    backupSettings: java.nio.file.Path? = null,
    /** The environment backups read their secrets and paths from, before the web app's; tests give their own. */
    backupEnv: Map<String, String>? = null,
    /** The owner's long work (imports, OCR runs); tests give their own. */
    jobs: Jobs = Jobs(),
    /** Where mirrors live: `CHIRO_MIRRORS`, or `/data/mirrors`; null: none. */
    mirrorsRoot: java.nio.file.Path? = Mirrors.locate(),
    ocrTools: OcrTools? = OcrTools.fromEnvironment(),
    piiDetector: PiiDetector? = PiiDetector.fromEnvironment(),
    secrets: KnownSecretsSource = KnownSecretsSource.fromEnvironment(),
    /** Where import sessions wait, outside the vault. */
    importsRoot: java.nio.file.Path = ImportSessions.locate(),
    /**
     * Where a new chiro's setup link goes; by default the log, where `docker logs` shows
     * it, as its last start line. Tests take it as it is made.
     */
    onSetupLink: ((String) -> Unit)? = null,
    /** The port the server listens on, for the addresses the log names. */
    port: Int = LogLines.port(),
    /** A folder on the server to import from without an upload: `/import`, read-only. */
    importFolder: java.nio.file.Path? =
        ImportSessions.folder(vault?.vault, warn = { LoggerFactory.getLogger("chiro.import").warn(it) }),
    /** chiro's environment as the owner's Server page shows it; tests pass their own. */
    environment: Environment = Environment.current,
    /** Why this chiro serves no vault, when its folder holds files but none: the log. */
    onNotAVault: (String) -> Unit = { LoggerFactory.getLogger("chiro.setup").error(it) },
    /** How chiro reaches a mail account; tests give a server of their own. */
    mailConnect: (MailAccount, String) -> ImapSession = { account, secret -> ImapSession.connect(account, secret) },
) {
    // A folder that holds files but no vault: this chiro serves no vault, starts no watcher and
    // writes nothing there, and says so in the log and on the web app's first page.
    val foreign = vault?.let { v -> runCatching { VaultFolder.refusal(v.vault) }.getOrNull() }
    foreign?.let {
        onNotAVault(
            "Vault folder: $it, so this chiro serves no vault and writes nothing into it. ${VaultFolder.ADVICE} " +
                "In Docker: mount an empty folder at /vault, and this one read-only at /import, where the setup " +
                "imports it from.",
        )
    }

    @Suppress("NAME_SHADOWING")
    val vault = vault.takeIf { foreign == null }

    // The injection scanner's classifier, in the same service, for every text a client can read.
    val injection =
        if (vault != null && piiDetector != null) {
            InjectionClassifier.fromEnvironment()?.let { c ->
                InjectionWorker(
                    vault,
                    c::version,
                    c::classify,
                    log = { LoggerFactory.getLogger("chiro.injection").info(it) },
                )
            }
        } else {
            null
        }
    // PII detection at ingest: Redacted and Ask documents, in the background.
    val pii =
        if (vault != null &&
            piiDetector != null
        ) {
            PiiWorker(vault, piiDetector, log = { LoggerFactory.getLogger("chiro.pii").info(it) })
        } else {
            null
        }
    install(ContentNegotiation) { json() }
    install(RequestLog)
    install(PartialContent)
    install(SecurityHeaders)
    install(StatusPages) {
        // The web app shows `error` as it is: always a sentence, never a class name.
        exception<ApiException> { call, e -> call.respond(e.status, ApiError(sentence(e.message))) }
        // The folder stopped being a vault while chiro ran; the log names what is in it.
        exception<NotAVault> { call, _ ->
            call.respond(
                HttpStatusCode.Conflict,
                ApiError(
                    "The vault folder holds files but is no chiro vault now, so chiro writes nothing into it. " +
                        "Its log says why.",
                ),
            )
        }
        exception<BadRequestException> { call, _ ->
            call.respond(
                HttpStatusCode.BadRequest,
                ApiError("The request's body is not what chiro expects. Reload the page and try again."),
            )
        }
        exception<IllegalArgumentException> { call, e ->
            if (call.request.path().startsWith("/api/")) {
                call.respond(HttpStatusCode.BadRequest, ApiError(sentence(e.message ?: "chiro cannot do this.")))
            } else {
                unexpected(call, e)
            }
        }
        exception<Throwable> { call, e ->
            // Ktor's own refusals keep their status, and a browser that went away needs no answer.
            if (defaultExceptionStatusCode(e) != null ||
                e is CancellationException ||
                e is ClosedChannelException ||
                e is ClosedByteChannelException ||
                e is ChannelIOException
            ) {
                throw e
            }
            unexpected(call, e)
        }
    }

    // The environment as chiro reads it: secrets it cannot use, and the companions beside it.
    LoggerFactory.getLogger("chiro.setup").let { log ->
        Environment.current.problems.values
            .forEach { log.warn("Settings: {}", it) }
        Environment.current.companions.takeIf { it.isNotEmpty() }?.let { c ->
            log.info("Companions: {}", c.entries.joinToString { "${it.key} at ${it.value}" })
        }
        // Where this server's own files go.
        when {
            vault == null -> {}
            data != null -> log.info("Data folder: {}", data)
            else ->
                log.warn(
                    "No data folder (set CHIRO_DATA, or mount one at /data): passkeys, sessions, the setup's " +
                        "progress and the backups' status stay in {}",
                    vault.vault.resolve(chiro.core.vault.CacheDir.NAME),
                )
        }
    }

    // The one place a secret is looked up by name: the environment first, then the keys and
    // passwords set in the web app, in the data folder's secrets.age under the master key.
    val secretResolver = SecretResolver(environment, data?.let { SecretStore(it.resolve(DataDir.STORED_SECRETS)) })
    if (vault != null) {
        secretResolver.status().takeIf { it.state == StoreStatus.LOCKED }?.let {
            LoggerFactory.getLogger("chiro.setup").warn("Keys and passwords: {}", it.message)
        }
    }

    // The AI providers chiro calls itself: Anthropic's API, and the ones set on the AI providers page.
    val aiSettings = vault?.let { v -> AiSettingsStore(backupSettings ?: AiSettingsStore.locate(v.vault, data)) }
    // What their calls use is counted per month, beside the settings: a provider's budget is held against it.
    val providers =
        Providers(
            settings = { aiSettings?.get() ?: AiSettings() },
            env = { secretResolver.environment() },
            usage = aiSettings?.let { AiUsage.beside(it.file) },
        )

    // The opt-in cloud classifier, once the vault has been read.
    val cloud = AtomicReference<ClassifierSource?>()

    val publicUrl = System.getenv("CHIRO_PUBLIC_URL")?.trim()?.ifEmpty { null }
    val notifier =
        Notifier.fromEnvironment(
            log = { LoggerFactory.getLogger("chiro.approvals").warn(it) },
            secrets = { secretResolver.environment() },
        )
    // Where passkeys work, and whether approval requests reach the owner's phone.
    if (vault != null) {
        val log = LoggerFactory.getLogger("chiro.setup")
        val lines =
            listOfNotNull(
                LogLines.address(publicUrl, port),
                LogLines.pushes(notifier != null, Environment.current["CHIRO_NTFY_URL"]),
            )
        lines.forEach { if (it.warn) log.warn(it.text) else log.info(it.text) }
    }
    // How the owner gets in comes last: once the server listens and the vault's start lines are out.
    val listening = CompletableFuture<Unit>()
    monitor.subscribe(ServerReady) { listening.complete(Unit) }
    val vaultStarted = CompletableFuture<Unit>()
    val last = CompletableFuture.allOf(listening, vaultStarted)

    // Scheduled restic backups of the vault: as the environment sets them, or the Backups page.
    val backups =
        vault?.let { v ->
            val log = LoggerFactory.getLogger("chiro.backup")
            BackupControl(
                v,
                BackupSettingsStore(backupSettings ?: BackupSettingsStore.locate(v.vault, data)),
                notifier,
                env = {
                    (backupEnv?.let { Environment.of(it) } ?: environment).withStored(secretResolver.stored())
                },
                log = { log.info(it) },
                warn = { log.warn(it) },
            )
        }

    // The vault's mirrors: folders outside the vault that a sync tool carries away.
    val mirrors =
        vault?.let { v ->
            val log = LoggerFactory.getLogger("chiro.mirrors")
            val root = mirrorsRoot?.toAbsolutePath()?.normalize()
            val home = v.vault.toAbsolutePath().normalize()
            when {
                root == null -> null.also { log.info("Mirrors: none (no CHIRO_MIRRORS and no /data)") }
                root.startsWith(home) || home.startsWith(root) ->
                    null.also { log.warn("Mirrors: off: {} and the vault {} must not lie in each other", root, home) }
                else ->
                    Mirrors(
                        v,
                        root,
                        notifier,
                        log = { log.info(it) },
                        warn = { log.warn(it) },
                        classifier = { cloud.get()?.current() },
                    )
            }
        }

    // OCR runs on a thread of its own, one inbox document at a time.
    val ocr = AtomicReference<OcrWorker?>()

    // The mail accounts of the Mail page, read every few minutes: what a mail brings goes into the
    // inbox like an upload, and what reads the inbox is woken. A password comes from the one
    // lookup for secrets, at each look, and is kept nowhere else.
    val mailSettings = vault?.let { v -> MailSettingsStore(backupSettings ?: MailSettingsStore.locate(v.vault, data)) }
    val mail =
        vault?.let { v ->
            val log = LoggerFactory.getLogger("chiro.mail")
            MailControl(
                v,
                mailSettings!!,
                MailStateStore(MailStateStore.locate(v.vault, data)),
                MailControl.staging(data),
                password = { secretResolver.value(SecretNames.mailPassword(it.id)) },
                notifier = notifier,
                log = { log.info(it) },
                warn = { log.warn(it) },
                classifier = { cloud.get()?.current() },
                connect = mailConnect,
                onTaken = {
                    mirrors?.wake()
                    ocr.get()?.wake()
                    pii?.wake()
                    injection?.wake()
                },
            )
        }
    // The owner's OCR runs and imports from the web app, one at a time.
    monitor.subscribe(ApplicationStopped) { jobs.close() }
    // The doctor: one check at a time, and once a day after the full scan, when nothing
    // else heavy runs.
    val doctor =
        vault?.let { v ->
            DoctorRuns(
                v,
                notifier,
                busy = {
                    ocr.get()?.status == "working" ||
                        pii?.status.let { it == "queued" || it?.startsWith("analysing") == true } ||
                        injection?.status.let { it == "queued" || it == "checking" } ||
                        v.semanticSearch?.startsWith("building") == true ||
                        jobs.busy("ocr") ||
                        jobs.busy("import")
                },
            )
        }
    monitor.subscribe(ApplicationStopped) { doctor?.close() }
    if (vault != null) {
        val log = LoggerFactory.getLogger("chiro.vault")
        val onEvents = { events: List<chiro.core.journal.JournalEvent> -> log.info(LogLines.journal(events)) }
        // Your own names and numbers, redacted before anything leaves.
        when {
            !secrets.configured -> log.info("Known secrets: none (no CHIRO_SECRETS_KEY)")
            else ->
                try {
                    log.info("Known secrets: {} entries in {}", secrets.current().entries.size, secrets.store?.file)
                } catch (e: KnownSecretsUnavailable) {
                    log.warn("Known secrets: unusable, nothing that needs them is sent: {}", e.message)
                }
        }
        // The opt-in cloud classifier reviews the suggestions for new inbox files.
        val classifiers =
            ClassifierSource(
                vault,
                say = { log.info(it) },
                warn = { log.warn(it) },
                providers = providers,
                secrets = secrets,
            )
        cloud.set(classifiers)
        val watcher =
            VaultWatcher(
                vault,
                onEvents = onEvents,
                onSynced = {
                    mirrors?.wake()
                    ocr.get()?.wake()
                    pii?.wake()
                    injection?.wake()
                },
                classifier = classifiers::current,
            )

        // The first sync builds the full-text index (vectors follow on their own thread); it can take
        // a while for a large vault, so it runs in the background and /health answers at once.
        fun startVault() {
            when {
                ocrTools == null -> log.info("OCR: off (CHIRO_OCR)")
                !ocrTools.available -> log.warn("OCR: unavailable: {}", ocrTools.problem)
                else -> {
                    ocr.set(OcrWorker(VaultOcr(vault, ocrTools, classifiers::current), onEvents))
                    log.info(
                        "OCR: {}, {} page(s) at a time, for the inbox in the background",
                        ocrTools.version,
                        ocrTools.jobs,
                    )
                }
            }
            try {
                watcher.start()
            } catch (e: Exception) {
                log.error("The vault watcher did not start", e)
                return
            }
            log.info(
                "Watching {}: {} filed documents, {} in the inbox",
                vault.vault,
                vault.filedDocuments,
                vault.inboxDocuments,
            )
            // Documents filed before chiro wrote `filed` get it from the journal.
            runCatching { vault.backfillFiled() }
                .onSuccess { if (it.isNotEmpty()) onEvents(it) }
                .onFailure { log.warn("filed: not written from the journal", it) }
            log.info(
                "Search: full text{}",
                vault.semanticSearch?.let { "; vectors $it" } ?: " only (no CHIRO_OLLAMA_URL, no ollama companion)",
            )
            backups?.start()
            mail?.start()
            mailSettings?.get()?.accounts?.count { it.enabled }?.takeIf { it > 0 }?.let {
                log.info("Mail: {} account(s), read every {} minute(s)", it, mailSettings.get().everyMinutes)
            }
            mirrors?.start()?.also { m ->
                val active = vault.snapshot?.let { s -> MirrorRegistry.of(s).mirrors.count { it.syncs } } ?: 0
                if (active == 0) {
                    log.info("Mirrors: none set up (they would live in {})", m.root)
                } else {
                    log.info("Mirrors: {} active, in {}", active, m.root)
                }
            }
            doctor?.schedule()
            if (pii == null) {
                log.info("PII detection: off (no CHIRO_PII_URL, no pii companion); no redacted text is released")
            }
            importFolder?.let { log.info("Import folder: {}, for the setup and the Import page", it) }
        }
        thread(name = "chiro-vault-start", isDaemon = true) {
            try {
                startVault()
            } finally {
                vaultStarted.complete(Unit)
            }
        }
        monitor.subscribe(ApplicationStopped) {
            watcher.close()
            ocr.get()?.close()
            pii?.close()
            injection?.close()
            classifiers.close()
            backups?.close()
            mail?.close()
            mirrors?.close()
        }
    }

    routing {
        // The read-only AI gateway: MCP for clients in clients.yaml, with their tokens.
        // Redacted text for cloud clients only with a PII detector.
        if (vault != null) {
            val redaction =
                pii?.let { worker ->
                    GatewayRedaction(secrets, PiiStore.of(vault.vault), { worker.version })
                }
            // Approvals: a page here, a push through ntfy when CHIRO_NTFY_URL is set.
            val approvals = Approvals.of(vault.vault)
            val imports = ImportSessions(importsRoot, importFolder)
            // Documents clients add to the inbox, for those allowed to: as the web app's capture takes them.
            val inbox =
                ClientInbox(vault, Capture(vault, imports.root) { cloud.get()?.current() }, notifier).also { i ->
                    monitor.subscribe(ApplicationStopped) { i.close() }
                }
            // One gateway for every client: the ones that connect over MCP, and the Chat page's own.
            val gateway =
                Gateway(
                    vault,
                    redaction = redaction,
                    approvals = approvals,
                    notifier = notifier,
                    publicUrl = publicUrl,
                    inbox = inbox,
                )
            mcpGateway(vault, gateway)
            // The Chat page: its conversations lie in the data folder, outside the vault, and go
            // some days after their last message.
            val chat =
                ChatTurns(
                    vault,
                    providers,
                    Conversations(Conversations.locate(vault.vault, data)),
                    ChatAgent(gateway, { vault.audit() }, warn = { LoggerFactory.getLogger("chiro.chat").warn(it) }),
                    retention = { aiSettings?.get()?.chatRetentionDays ?: AiSettings.CHAT_RETENTION_DAYS },
                    approvals = approvals,
                ).also { c -> monitor.subscribe(ApplicationStopped) { c.close() } }
            uploadLinkRoutes(inbox)
            // The owner's sign-in: passkeys, for the web app and the approval page alike.
            val passkeys = Passkeys.of(vault.vault, data = data)
            val ownerAuth = PasskeySessions(passkeys, publicUrl)
            // A new chiro: a setup link in the log enrolls the owner's first passkey. Otherwise the log
            // says how the owner signs in. Either comes last, after the other start lines.
            val setup = SetupGate(vault.vault, passkeys)
            val signInLog = LoggerFactory.getLogger("chiro.setup")
            val link = setup.link
            when {
                link == null ->
                    last.thenRun {
                        val line = LogLines.signIn(passkeys.all().size, vault.vault.toString())
                        if (line.warn) signInLog.warn(line.text) else signInLog.info(line.text)
                    }
                onSetupLink != null -> onSetupLink(LogLines.setupLink(link, publicUrl, port))
                else -> LogLines.setupLink(link, publicUrl, port).let { text -> last.thenRun { signInLog.info(text) } }
            }
            approvalPages(vault, approvals, ownerAuth)
            // The web app's API, for the vault's owner signed in with a passkey.
            ownerApi(
                OwnerContext(
                    vault = vault,
                    data = data,
                    approvals = approvals,
                    passkeys = passkeys,
                    auth = ownerAuth,
                    redaction = redaction,
                    secrets = secrets,
                    workers = {
                        Workers(
                            ocr =
                                when {
                                    ocrTools == null -> "off"
                                    !ocrTools.available -> "unavailable: ${ocrTools.problem}"
                                    else -> ocr.get()?.status ?: "starting"
                                },
                            pii = pii?.status,
                            injection = injection?.status,
                            piiCoverage = pii?.coverage,
                            injectionCoverage = injection?.coverage,
                        )
                    },
                    publicUrl = publicUrl,
                    pushes = notifier != null,
                    classifier = { cloud.get()?.current() },
                    ocrTools = ocrTools,
                    jobs = jobs,
                    imports = imports,
                    setup = setup,
                    notifier = notifier,
                    backups = backups,
                    mail = mail,
                    mailSettings = mailSettings,
                    mirrors = mirrors,
                    environment = environment,
                    doctor = doctor,
                    providers = providers,
                    aiSettings = aiSettings,
                    chat = chat,
                    secretResolver = secretResolver,
                ),
            )
        } else {
            if (foreign == null) {
                LoggerFactory
                    .getLogger("chiro.setup")
                    .warn("No vault: set CHIRO_VAULT to the vault's folder (the image mounts it at /vault)")
            }
            // The web app asks this first; without a vault it says which variable to set, and for a
            // folder of someone's files that chiro leaves it alone.
            val state = if (foreign != null) "foreign" else "none"
            get("/api/session") {
                call.respond(SessionInfo(signedIn = false, setup = SetupInfo(open = false, vault = state)))
            }
            // The rest of the API and the gateway say so too, never with the web app's page.
            val why = if (foreign != null) FOREIGN_VAULT else NO_VAULT
            route("/api/{rest...}") { handle { call.respond(HttpStatusCode.ServiceUnavailable, ApiError(why)) } }
            route("/mcp") { handle { call.respondText(why, status = HttpStatusCode.ServiceUnavailable) } }
        }
        get("/health") { call.respond(Health(status = "ok")) }
        get("/version") { call.respond(VersionInfo(BuildInfo.version, BuildInfo.commit)) }
        get("/api/status") {
            call.respond(
                if (vault == null) {
                    Status(vault = false)
                } else {
                    Status(
                        // A folder that holds no vault yet (a new chiro, before its setup) is none.
                        vault = VaultInitializer.isVault(vault.vault),
                        filedDocuments = vault.filedDocuments,
                        inboxDocuments = vault.inboxDocuments,
                        journalSeq = vault.journal()?.lastSeq() ?: 0,
                        lastSync = vault.lastSync?.toString(),
                        semanticSearch = vault.semanticSearch,
                        piiDetection = pii?.status,
                    )
                },
            )
        }

        // The web app's share target (manifest.webmanifest): its service worker keeps what another app
        // shares in the browser, for the signed-in owner to add. A share that reaches the server came
        // before the worker was there; nothing of it is read, and the web app's page asks for it again.
        post(SHARE_PATH) {
            call.response.header(HttpHeaders.Location, "$SHARE_PATH?missed=1")
            call.respond(HttpStatusCode.SeeOther)
        }

        // The web app. Paths of its own pages fall back to index.html.
        singlePageApplication {
            useResources = true
            filesPath = "static"
            defaultPage = "index.html"
            ignoreFiles {
                it.startsWith("api/") || it.startsWith("approvals/") || it == "mcp" || it.startsWith("upload/")
            }
        }
    }
}

/** Where the web app's share target sends what another app shares with chiro. */
internal const val SHARE_PATH = "/inbox/shared"

/** What the owner sees when something fails that chiro did not expect. */
internal const val UNEXPECTED = "chiro could not do this. Its log has the reason."

/**
 * A failure chiro did not expect: its stack trace goes to the log, and the answer says where to look,
 * in JSON for the API and as text elsewhere. An answer already under way can only be cut short.
 */
private suspend fun unexpected(
    call: ApplicationCall,
    e: Throwable,
) {
    LoggerFactory
        .getLogger("chiro.server")
        .error("{} {} failed", call.request.httpMethod.value, loggedPath(call), e)
    if (call.response.isCommitted) return
    if (call.request.path().startsWith("/api/")) {
        call.respond(HttpStatusCode.InternalServerError, ApiError(UNEXPECTED))
    } else {
        call.respondText(UNEXPECTED, status = HttpStatusCode.InternalServerError)
    }
}

/** [call]'s path as the log may show it: an upload link's path is its key, and stays out. */
private fun loggedPath(call: ApplicationCall): String =
    call.request.path().let { if (it.startsWith(UPLOAD_PATH)) "$UPLOAD_PATH…" else it }

/**
 * One line per request, without its query: a search term or a pairing code stays out of `docker
 * logs`. Answers that went right are DEBUG; what failed or was refused is INFO. Health
 * checks run every few minutes and are never logged.
 */
private val RequestLog =
    createApplicationPlugin("RequestLog") {
        val log = LoggerFactory.getLogger("chiro.http")
        val started = AttributeKey<Long>("chiro.requestStarted")
        onCall { call -> call.attributes.put(started, System.nanoTime()) }
        on(ResponseSent) { call ->
            if (call.request.path() == "/health") return@on
            val status = call.response.status()
            val ms = call.attributes.getOrNull(started)?.let { (System.nanoTime() - it) / 1_000_000 } ?: 0
            val line = "$status: ${call.request.httpMethod.value} - ${loggedPath(call)} in $ms ms"
            if (status != null && status.value < 400) log.debug(line) else log.info(line)
        }
    }

/**
 * Headers for every answer: the web app's strict CSP, no sniffing, no referrer, its own
 * window. An answer that sets a CSP itself (the approval page, a vault file) keeps its own.
 */
private val SecurityHeaders =
    createApplicationPlugin("SecurityHeaders") {
        onCallRespond { call, _ ->
            val headers = call.response.headers
            if (headers["X-Content-Type-Options"] == null) headers.append("X-Content-Type-Options", "nosniff")
            if (headers["Referrer-Policy"] == null) headers.append("Referrer-Policy", "no-referrer")
            if (headers["Cross-Origin-Opener-Policy"] ==
                null
            ) {
                headers.append("Cross-Origin-Opener-Policy", "same-origin")
            }
            if (headers["Content-Security-Policy"] == null) headers.append("Content-Security-Policy", APP_CSP)
        }
    }

/** The web app's policy: chiro's own files only, no inline script, frames only of chiro (the PDF viewer). */
internal const val APP_CSP =
    "default-src 'self'; script-src 'self'; style-src 'self'; img-src 'self' blob: data:; " +
        "frame-src 'self'; connect-src 'self'; object-src 'none'; base-uri 'none'; form-action 'self'; " +
        "frame-ancestors 'none'; manifest-src 'self'"
