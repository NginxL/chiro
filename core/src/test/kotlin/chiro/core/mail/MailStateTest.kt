package chiro.core.mail

import java.nio.file.Path
import java.time.LocalDate
import kotlin.io.path.createTempDirectory
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The ledger of mails chiro has taken: what it remembers, and that it never grows without end. */
class MailStateTest {
    private val temp: Path = createTempDirectory("chiro-mail-state")
    private val day = LocalDate.parse("2026-12-04")

    @AfterTest
    fun cleanUp() {
        temp.toFile().deleteRecursively()
    }

    @Test
    fun `a mail is remembered for two years, and across a restart`() {
        val file = temp.resolve("mail.json")
        MailStateStore(file).remember("alt", day.minusDays(MailStateStore.KEEP_DAYS + 1))
        MailStateStore(file).remember("neu", day)
        val store = MailStateStore(file)
        assertTrue(store.seen("neu"))
        assertFalse(store.seen("alt"), "forgotten with the next mail remembered after two years")
    }

    @Test
    fun `the ledger holds no more than its limit, and lets the oldest go`() {
        val store = MailStateStore(temp.resolve("mail.json"), mostSeen = 3)
        (0L..5L).forEach { store.remember("mail-$it", day.plusDays(it)) }
        assertEquals(listOf(false, false, false, true, true, true), (0..5).map { store.seen("mail-$it") })
        assertEquals(3, Regex("mail-\\d").findAll(store.file.readText()).count())
    }

    @Test
    fun `the key of a mail is its Message-ID and the files it brings`() {
        val key = MailIntake.ledgerKey("id", listOf("b", "a"))
        assertEquals(key, MailIntake.ledgerKey("id", listOf("a", "b")), "in any order")
        assertFalse(key == MailIntake.ledgerKey("id", listOf("a", "c")))
        assertFalse(key == MailIntake.ledgerKey("anders", listOf("a", "b")))
        assertEquals("id", MailIntake.ledgerKey("id", emptyList()))
    }

    @Test
    fun `a file that cannot be read is neither taken for an empty one nor written over`() {
        val file = temp.resolve("mail.json")
        file.writeText("{ \"accounts\": 7")
        val store = MailStateStore(file)
        val problem = store.unreadable()
        assertTrue(problem != null && "cannot read mail.json" in problem, problem)
        assertEquals(MailAccountState(), store.get("post"))
        store.update("post") { it.copy(taken = 3) }
        store.remember("schluessel", day)
        // Kept for as long as chiro runs, and never in place of the file.
        assertEquals(3, store.get("post").taken)
        assertTrue(store.seen("schluessel"))
        assertEquals("{ \"accounts\": 7", file.readText())
        // A file that is not there is no problem: chiro has read no mail yet.
        assertEquals(null, MailStateStore(temp.resolve("neu.json")).unreadable())
    }
}
