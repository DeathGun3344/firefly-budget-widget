package dev.fireflybudget.widget
import org.junit.Assert.*
import org.junit.Test
class BudgetTest {
    @Test fun remainingAndProgress() {
        val b = Budget("Food", "12345".toBigDecimal(), "30000".toBigDecimal())
        assertEquals("17655".toBigDecimal(), b.remaining)
        assertEquals(0.4115f, b.ratio, 0.0001f)
    }
    @Test fun overspentStillShowsNegativeRemaining() {
        val b = Budget("Food", "30500".toBigDecimal(), "30000".toBigDecimal())
        assertEquals("-500".toBigDecimal(), b.remaining)
        assertEquals(1f, b.ratio, 0f)
    }
}
