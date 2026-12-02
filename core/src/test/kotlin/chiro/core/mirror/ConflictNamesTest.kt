package chiro.core.mirror

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** The sync tools' conflict copies, by name; invented names, in the tools' patterns. */
class ConflictNamesTest {
    private fun original(name: String) = ConflictNames.of(name)?.original

    @Test
    fun `each tool's conflict copy names the file it is a copy of`() {
        val pdf = "2026-03-02 Muster GmbH - Rechnung.pdf"
        val notes = "$pdf.md"
        val cases =
            mapOf(
                // Syncthing: before the last extension, with the date, the time and the device.
                "2026-03-02 Muster GmbH - Rechnung.sync-conflict-20261201-101112-ABCD123.pdf" to pdf,
                "2026-03-02 Muster GmbH - Rechnung.pdf.sync-conflict-20261201-101112-ABCD123.md" to notes,
                "Einkaufsliste.sync-conflict-20261201-101112.md" to "Einkaufsliste.md",
                // Nextcloud and ownCloud, with and without the user's name; their older pattern.
                "2026-03-02 Muster GmbH - Rechnung.pdf (conflicted copy 2026-12-01 101112).md" to notes,
                "Einkaufsliste (conflicted copy erika 2026-12-01 101112).md" to "Einkaufsliste.md",
                "Einkaufsliste_conflict-20261201-101112.md" to "Einkaufsliste.md",
                // Dropbox, in English and German.
                "Einkaufsliste (Erika's conflicted copy 2026-12-01).md" to "Einkaufsliste.md",
                "Einkaufsliste (in Konflikt stehende Kopie von Erika 2026-12-01).md" to "Einkaufsliste.md",
                "Einkaufsliste (Konfliktkopie von Erika 2026-12-01).md" to "Einkaufsliste.md",
                // pCloud's forms.
                "Einkaufsliste [conflicted].md" to "Einkaufsliste.md",
                "Einkaufsliste (conflicted).md" to "Einkaufsliste.md",
                "Einkaufsliste.conflicted.md" to "Einkaufsliste.md",
                "$pdf.conflicted" to pdf,
                // Resilio Sync, also twice.
                "2026-03-02 Muster GmbH - Rechnung.Conflict.pdf" to pdf,
                "Einkaufsliste.Conflict.Conflict.md" to "Einkaufsliste.md",
            )
        for ((copy, of) in cases) assertEquals(of, original(copy), copy)
        assertEquals("Syncthing", ConflictNames.of("a.sync-conflict-20261201-101112-ABCD123.md")?.tool)
        assertEquals("Resilio Sync", ConflictNames.of("a.Conflict.md")?.tool)
    }

    @Test
    fun `ordinary names are no conflict copies`() {
        listOf(
            "Einkaufsliste.md",
            "Rechnung (1).pdf",
            "2026-03-02 Konfliktberatung - Rechnung.pdf",
            "Konfliktkopie.md",
            "Notizen (Kopie).md",
            "sync-conflict.md",
            "Conflict.pdf",
            "2026-03-02 Konflikt (Zusammenfassung).md",
        ).forEach { assertNull(ConflictNames.of(it), it) }
    }
}
