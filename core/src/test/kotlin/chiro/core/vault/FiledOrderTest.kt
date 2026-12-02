package chiro.core.vault

import java.nio.file.Path
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** "Filed lately" goes by when a document was filed, not when it came in. */
class FiledOrderTest {
    private val sample = Path.of(System.getProperty("chiro.sampleVault") ?: "../sample-vault")
    private val filed =
        VaultScanner(sample).scan().documents.filter { it.location.zone == Location.Zone.VAULT && it.meta.id != null }
    private val bank = "10-19 Finanzen/11 Bank & Depot/11.01 Hanse Direktbank"
    private val shop = "10-19 Finanzen/12 Rechnungen & Belege/12.03 Hammer & Nagel Baumarkt"

    private fun key(document: Document) = document.meta.raw["sample"]

    private fun doc(
        path: String,
        id: String,
        vararg keys: Pair<String, Any?>,
    ) = Document(
        path,
        "$path.md",
        Location.of(path.substringBeforeLast('/')),
        NotesMeta(mapOf("id" to id) + keys),
        Document.Kind.FILE,
    )

    @Test
    fun `documents one import added at the same second come out in the order they were filed`() {
        // The sample vault, like the real one, has documents an import brought in at one time.
        val imported = filed.filter { it.meta.raw["added"] == "2026-11-25T20:15:00+01:00" }
        assertTrue(imported.size > 2)
        val order = filed.sortedWith(Filed.NEWEST_FIRST)
        // Two of them were filed from the inbox later: the later filing first.
        assertEquals(listOf("bank-account-opening", "washing-machine-warranty"), order.take(2).map(::key))
        // The rest of the import follows, its ties broken by the newer id.
        val rest = order.subList(2, imported.size)
        assertEquals(imported.filter { Filed.KEY !in it.meta.raw }.toSet(), rest.toSet())
        assertEquals(rest.map { it.meta.id!! }.sortedDescending(), rest.map { it.meta.id!! })
        // Then what came in before the import, newest first.
        val before = order.drop(imported.size).map { Filed.at(it.meta)!! }
        assertEquals(before.sortedDescending(), before)
    }

    @Test
    fun `without filed a document was filed when it was added`() {
        val washer = filed.single { key(it) == "washing-machine-warranty" }
        assertEquals(Instant.parse("2026-11-28T09:04:00Z"), Filed.at(washer.meta))
        assertEquals(Instant.parse("2026-11-25T19:15:00Z"), Filed.added(washer.meta))
        val lease = filed.single { key(it) == "lease-contract" }
        assertFalse(Filed.KEY in lease.meta.raw)
        assertEquals(Filed.added(lease.meta), Filed.at(lease.meta))
        // Neither key: last.
        val bare = doc("$bank/a.pdf", "01M8A23XS05X74NZBQWYJVBXZZ")
        assertEquals(bare, (filed + bare).sortedWith(Filed.NEWEST_FIRST).last())
    }

    @Test
    fun `times are compared as times, not as text`() {
        // As text the first is later; as a time it is half an hour earlier.
        val winter = doc("$bank/a.pdf", "01M8A23XS05X74NZBQWYJVBXE1", "added" to "2026-03-29T01:30:00+01:00")
        val utc = doc("$bank/b.pdf", "01M8A23XS05X74NZBQWYJVBXE0", "added" to "2026-03-29T01:00:00Z")
        assertEquals(listOf(utc, winter), listOf(winter, utc).sortedWith(Filed.NEWEST_FIRST))
    }

    @Test
    fun `the same time goes to the newer id, then to the path`() {
        val at = "filed" to "2026-12-01T10:30:00+01:00"
        val older = doc("$bank/a.pdf", "01M8A23XS05X74NZBQWYJVBXE0", at)
        val newer = doc("$shop/b.pdf", "01M8A23XS05X74NZBQWYJVBXE9", at)
        val copy = doc("$shop/a.pdf", "01M8A23XS05X74NZBQWYJVBXE9", at)
        assertEquals(listOf(copy, newer, older), listOf(older, newer, copy).sortedWith(Filed.NEWEST_FIRST))
    }

    @Test
    fun `filing is coming into an ID folder from anywhere else`() {
        assertTrue(Filed.isFiling("00-09 System/02 Eingang", bank))
        assertTrue(Filed.isFiling(shop, bank)) // refiled
        assertTrue(Filed.isFiling("10-19 Finanzen/11 Bank & Depot", bank)) // from a category folder
        assertFalse(Filed.isFiling(bank, bank)) // renamed in its folder
        assertFalse(Filed.isFiling(bank, "$bank/Belege")) // inside one ID folder
        assertFalse(Filed.isFiling("$bank/Belege", bank))
        assertFalse(Filed.isFiling(bank, "10-19 Finanzen/11 Bank & Depot/11.01 Hanse Bank")) // renamed, number kept
        assertFalse(Filed.isFiling(bank, "00-09 System/02 Eingang")) // back into the inbox
        assertFalse(Filed.isFiling(bank, "10-19 Finanzen/11 Bank & Depot")) // not into an ID folder
    }
}
