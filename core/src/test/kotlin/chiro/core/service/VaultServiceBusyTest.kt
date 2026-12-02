package chiro.core.service

import chiro.core.plan.SetMetadata
import chiro.core.vault.Document
import chiro.core.vault.Flags
import chiro.core.vault.Location
import kotlinx.serialization.json.JsonPrimitive
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.io.path.createTempDirectory
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * A busy server (a large vault on a slow disk, the classifier and the PII service at work): a sync,
 * an apply or a rebuild of the search index takes seconds there. Readers and changes must not wait
 * for each other longer than they need to.
 */
class VaultServiceBusyTest {
    private val sample = Path.of(System.getProperty("chiro.sampleVault") ?: "../sample-vault")
    private val vault: Path =
        createTempDirectory("chiro-busy").resolve("vault").also { sample.toFile().copyRecursively(it.toFile()) }

    /**
     * Threads of the test's own: the common pool has a single thread on a two-core runner, so a
     * probe there would queue behind the change it is meant to run beside.
     */
    private val threads = Executors.newCachedThreadPool()

    @AfterTest
    fun cleanUp() {
        threads.shutdownNow()
        vault.parent.toFile().deleteRecursively()
    }

    @Test
    fun `the plans waiting are listed while a change holds the vault lock`() {
        val service = VaultService(vault, embedder = null).also { it.sync() }
        val filed = filed(service)
        val plan = service.propose(listOf(SetMetadata(filed, set = mapOf("type" to JsonPrimitive("invoice")))), "user")
        val holding = CountDownLatch(1)
        val release = CountDownLatch(1)
        // A change in progress: the vault lock is held until released.
        val change =
            CompletableFuture.runAsync({
                service.changeSystemFile("backup.ignore") { text, _ ->
                    holding.countDown()
                    release.await(30, TimeUnit.SECONDS)
                    (text ?: "") to emptyList()
                }
            }, threads)
        assertTrue(holding.await(10, TimeUnit.SECONDS))
        try {
            val listed = CompletableFuture.supplyAsync({ service.pendingPlans() }, threads).get(5, TimeUnit.SECONDS)
            assertEquals(listOf(plan.id), listed.map { it.id })
        } finally {
            release.countDown()
            change.get(10, TimeUnit.SECONDS)
        }
    }

    @Test
    fun `with the index in the background a change does not wait for it, and search catches up`() {
        val service = VaultService(vault, embedder = null, indexInBackground = true).also { it.sync() }
        val filed = filed(service)
        val word = "Zebrafinkenquittung"
        assertTrue(service.index.search(word, 5).isEmpty())
        val holding = CountDownLatch(1)
        val release = CountDownLatch(1)
        // A rebuild that takes long: nothing else rebuilds the index until it ends.
        val rebuilding =
            CompletableFuture.runAsync({
                synchronized(service.index) {
                    holding.countDown()
                    release.await(30, TimeUnit.SECONDS)
                }
            }, threads)
        assertTrue(holding.await(10, TimeUnit.SECONDS))
        try {
            val plan = service.propose(listOf(SetMetadata(filed, set = mapOf("title" to JsonPrimitive(word)))), "user")
            CompletableFuture.supplyAsync({ service.apply(plan.id) }, threads).get(5, TimeUnit.SECONDS)
            assertEquals(
                word,
                service.snapshot!!
                    .document(filed)!!
                    .meta.title,
            )
            assertTrue(service.index.search(word, 5).isEmpty(), "the index waits for the rebuild before it")
        } finally {
            release.countDown()
            rebuilding.get(10, TimeUnit.SECONDS)
        }
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (service.index.search(word, 5).none { it.key == filed } && System.nanoTime() < deadline) {
            Thread.sleep(50)
        }
        assertEquals(
            filed,
            service.index
                .search(word, 5)
                .firstOrNull()
                ?.key,
        )
    }

    @Test
    fun `not an attack answers while the search index is being rebuilt`() {
        val service = VaultService(vault, embedder = null, indexInBackground = true).also { it.sync() }
        val letter = service.snapshot!!.documents.single { it.meta.raw["sample"] == "inbox-collection-injection" }
        val holding = CountDownLatch(1)
        val release = CountDownLatch(1)
        val rebuilding =
            CompletableFuture.runAsync({
                synchronized(service.index) {
                    holding.countDown()
                    release.await(30, TimeUnit.SECONDS)
                }
            }, threads)
        assertTrue(holding.await(10, TimeUnit.SECONDS))
        try {
            val decided =
                CompletableFuture
                    .supplyAsync({ NotAnAttack.decide(service, listOf(letter.meta.id!!)) }, threads)
                    .get(5, TimeUnit.SECONDS)
            assertEquals(1, decided.events.size)
            assertTrue(Flags.cleared(service.snapshot!!.document(letter.meta.id!!)!!.meta))
        } finally {
            release.countDown()
            rebuilding.get(10, TimeUnit.SECONDS)
        }
    }

    private fun filed(service: VaultService): String =
        service.snapshot!!
            .documents
            .first {
                it.location.zone == Location.Zone.VAULT &&
                    it.kind == Document.Kind.FILE &&
                    it.meta.id != null &&
                    it.meta.flags.isEmpty()
            }.meta.id!!
}
