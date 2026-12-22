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
        assertFalse(AppLimitsTime.locked(0, 600 * min, 0, now))
        assertEquals(null, AppLimitsTime.untilLockMs(0, 0, 0, now))
    }

    @Test
    fun appLocksWhenItsOwnMinutesAreUsed() {
        assertEquals(30 * min, AppLimitsTime.limitMs(30))
        assertFalse(AppLimitsTime.locked(30, 29 * min, 0, now))
        assertTrue(AppLimitsTime.locked(30, 30 * min, 0, now))
        assertTrue(AppLimitsTime.locked(30, 31 * min, 0, now))
        assertEquals(min, AppLimitsTime.untilLockMs(30, 29 * min, 0, now))
        assertEquals(0L, AppLimitsTime.untilLockMs(30, 30 * min, 0, now))
    }

    @Test
    fun watchingStillCountsDuringAllowance() {
        val allowUntil = now + 15 * min
        assertFalse(AppLimitsTime.locked(30, 30 * min, allowUntil, now))
        assertEquals(15 * min, AppLimitsTime.untilLockMs(30, 30 * min, allowUntil, now))
        assertTrue(AppLimitsTime.locked(30, 45 * min, allowUntil, allowUntil))
        assertEquals(45 * min, AppLimitsTime.usedAfter(30, 30 * min, 15 * min))
    }

    @Test
    fun timeLeftIsNeverNegative() {
        assertEquals(0L, AppLimitsTime.untilLockMs(15, 20 * min, 0, now))
    }

    @Test
    fun defaultsAreThirtyMinutesThenTenMinuteBreak() {
        assertEquals(30, AppLimitsTime.DEFAULT_CONTINUOUS_MINUTES)
        assertEquals(10, AppLimitsTime.DEFAULT_BREAK_MINUTES)
        val state = AppLimitsTime.watch(0, 0, 0, 30 * min, now, 30, 10)
        assertEquals(30 * min, state.usedMs)
        assertEquals(0L, state.sessionMs)
        assertEquals(now + 10 * min, state.breakUntil)
    }

    @Test
    fun sessionTimeCarriesAcrossAppsButEachAppHasItsOwnCounter() {
        val first = AppLimitsTime.watch(0, 0, 0, 10 * min, now, 30, 10)
        assertEquals(10 * min, first.sessionMs)
        val other = AppLimitsTime.watch(0, 0, 0, 10 * min, now, 15, 10)
        assertEquals(10 * min, other.sessionMs)
        val done = AppLimitsTime.watch(0, 20 * min, 0, 10 * min, now + 1, 30, 10)
        assertEquals(0L, done.sessionMs)
        assertEquals(now + 1 + 10 * min, done.breakUntil)
    }

    @Test
    fun idleResetsSingleWatchTimeButNotDuringABreak() {
        assertEquals(20 * min, AppLimitsTime.idle(20 * min, 0, 9 * min, 10, now))
        assertEquals(0L, AppLimitsTime.idle(20 * min, 0, 10 * min, 10, now))
        assertEquals(20 * min, AppLimitsTime.idle(20 * min, now + 5 * min, 10 * min, 10, now))
    }

    @Test
    fun allowanceSuppressesBreakThenBreakIsDueWhenItEnds() {
        val allowUntil = now + 15 * min
        val during = AppLimitsTime.watch(0, 25 * min, 0, 10 * min, now, 30, 10, allowUntil)
        assertEquals(35 * min, during.sessionMs)
        assertEquals(0L, during.breakUntil)
        // While the allowance runs, the pending break does not fire.
        val stillAllowed = AppLimitsTime.watch(0, during.sessionMs, 0, 1 * min, now + 1 * min, 30, 10, allowUntil)
        assertEquals(36 * min, stillAllowed.sessionMs)
        assertEquals(0L, stillAllowed.breakUntil)
        // Once the allowance ends, the next watching tick starts the break.
        val after = AppLimitsTime.watch(0, during.sessionMs, 0, 1 * min, allowUntil, 30, 10, allowUntil)
        assertEquals(0L, after.sessionMs)
        assertEquals(allowUntil + 10 * min, after.breakUntil)
    }
}
