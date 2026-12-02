package chiro.core.vault

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class JohnnyDecimalTest {
    @Test
    fun `reads canonical and short area names`() {
        assertEquals(JdFolder.Area(1, "Finanzen", canonical = true), JohnnyDecimal.area("10-19 Finanzen"))
        assertEquals(JdFolder.Area(1, "Finanzen", canonical = false), JohnnyDecimal.area("10 Finanzen"))
        assertNull(JohnnyDecimal.area("10-29 Finanzen"))
        assertNull(JohnnyDecimal.area("Finanzen"))
    }

    @Test
    fun `a category must belong to its area`() {
        val area = JohnnyDecimal.area("10-19 Finanzen")!!
        assertEquals(12, JohnnyDecimal.category("12 Bank & Depot", area)?.number)
        assertNull(JohnnyDecimal.category("22 Arbeitgeber", area))
        assertNull(JohnnyDecimal.category("Allbund", area))
    }

    @Test
    fun `an ID must belong to its category and run from 01 to 99`() {
        val category = JdFolder.Category(82, "Hosting")
        assertEquals("82.02", assertNotNull(JohnnyDecimal.id("82.02 Wolkenhaus", category)).code)
        assertNull(JohnnyDecimal.id("83.02 Wolkenhaus", category))
        assertNull(JohnnyDecimal.id("82.00 Index", category))
    }
}
