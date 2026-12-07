package com.galleriesync.work

import org.junit.Assert.assertEquals
import org.junit.Test

class QuotaTest {

    @Test
    fun `the buffer warns at 70 percent and pauses at 90`() {
        val gb = Quota.CAPACITY

        assertEquals(Quota.Level.OK, Quota.levelFor(0))
        assertEquals(Quota.Level.OK, Quota.levelFor(gb * 69 / 100))
        assertEquals(Quota.Level.WARN, Quota.levelFor(gb * 70 / 100))
        assertEquals(Quota.Level.WARN, Quota.levelFor(gb * 89 / 100))
        assertEquals(Quota.Level.PAUSE, Quota.levelFor(gb * 90 / 100))
        assertEquals(Quota.Level.PAUSE, Quota.levelFor(gb))
        // An over-full bucket (other rows, weird accounting) still reads as full.
        assertEquals(Quota.Level.PAUSE, Quota.levelFor(gb * 2))
    }

    @Test
    fun `percent is capped for display`() {
        assertEquals(0L, Quota.percent(0))
        // Truncating, not rounding: the meter never claims more than is used.
        assertEquals(50L, Quota.percent(Quota.CAPACITY / 2))
        assertEquals(100L, Quota.percent(Quota.CAPACITY * 3))
    }
}
