package app.orchard.tv.settings

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AppLimitsTest {
    private val min = 60_000L
    private val now = 1_800_000_000_000L

    @Test
    fun noLimitNeverLocks() {
        assertFalse(AppLimitsTime.locked(0, 600 * min, 0, 0, now))
        assertEquals(null, AppLimitsTime.untilLockMs(0, 0, 0, 0, now))
    }

    @Test
    fun appLocksWhenItsOwnMinutesAreUsed() {
        assertEquals(30 * min, AppLimitsTime.limitMs(30))
        assertFalse(AppLimitsTime.locked(30, 29 * min, 0, 0, now))
        assertTrue(AppLimitsTime.locked(30, 30 * min, 0, 0, now))
        assertTrue(AppLimitsTime.locked(30, 31 * min, 0, 0, now))
        assertEquals(min, AppLimitsTime.untilLockMs(30, 29 * min, 0, 0, now))
        assertEquals(0L, AppLimitsTime.untilLockMs(30, 30 * min, 0, 0, now))
    }

    @Test
    fun watchingStillCountsDuringAllowance() {
        val allowUntil = now + 15 * min
        assertFalse(AppLimitsTime.locked(30, 30 * min, allowUntil, 0, now))
        assertEquals(15 * min, AppLimitsTime.untilLockMs(30, 30 * min, allowUntil, 0, now))
        assertTrue(AppLimitsTime.locked(30, 45 * min, allowUntil, 0, allowUntil))
        assertEquals(45 * min, AppLimitsTime.usedAfter(30, 30 * min, 15 * min))
    }

    @Test
    fun globalAllowanceAlsoCoversPerAppLimit() {
        val global = now + 10 * min
        assertFalse(AppLimitsTime.locked(30, 30 * min, 0, global, now))
        assertEquals(10 * min, AppLimitsTime.untilLockMs(30, 30 * min, 0, global, now))
        assertTrue(AppLimitsTime.locked(30, 30 * min, 0, global, global))
    }

    @Test
    fun timeLeftIsNeverNegative() {
        assertEquals(0L, AppLimitsTime.untilLockMs(15, 20 * min, 0, 0, now))
    }
}
