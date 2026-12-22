package app.orchard.tv.settings

import android.content.Context
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class RestrictedTest {
    private val context: Context = RuntimeEnvironment.getApplication()
    private val min = 60_000L
    private val now = System.currentTimeMillis()

    @Before
    fun setUp() {
        Restricted.resetForTest()
        Restricted.init(context)
    }

    @Test
    fun singleWatchLimitsAreIndependentPerApp() {
        Restricted.chooseAppLimit("tv.a", 24 * 60)
        Restricted.chooseAppLimit("tv.b", 24 * 60)
        Restricted.chooseAppSession("tv.a", 15)
        Restricted.chooseAppSession("tv.b", 30)

        Restricted.countWatch("tv.a", 10 * min, now)
        Restricted.countWatch("tv.b", 10 * min, now)

        assertNull(Restricted.breakLock(now))
        Restricted.countWatch("tv.a", 5 * min, now + 1)
        assertEquals(KidsLock.Break(now + 1 + 10 * min), Restricted.breakLock(now + 2))
        assertEquals(now + 1 + 10 * min, Restricted.breakUntil)
        assertEquals(15 * min, Restricted.appUsed("tv.a"))
        assertEquals(10 * min, Restricted.appUsed("tv.b"))
        assertNull(Restricted.breakLock(now + 10 * min + 2))
        assertNull(Restricted.lockNow("tv.a", now + 10 * min + 2))
    }

    @Test
    fun breakEndsAutomaticallyAfterConfiguredRest() {
        Restricted.chooseBreakMinutes(10)
        Restricted.chooseAppSession("tv.a", 15)
        Restricted.countWatch("tv.a", 15 * min, now)
        assertEquals(KidsLock.Break(now + 10 * min), Restricted.breakLock(now))
        assertEquals(KidsLock.Break(now + 10 * min), Restricted.refreshLock("tv.a", now + 9 * min))
        assertNull(Restricted.breakLock(now + 10 * min))
        assertNull(Restricted.refreshLock("tv.a", now + 10 * min))
        assertEquals(0L, Restricted.appSessionMs["tv.a"] ?: 0L)
    }

    @Test
    fun idleForBreakLengthResetsSingleWatchCounters() {
        Restricted.chooseAppLimit("tv.a", 24 * 60)
        Restricted.countWatch("tv.a", 10 * min, now)
        Restricted.countIdle(9 * min, now + 9 * min)
        assertEquals(10 * min, Restricted.appSessionMs["tv.a"])
        Restricted.countIdle(10 * min, now + 19 * min)
        assertEquals(0L, Restricted.appSessionMs["tv.a"] ?: 0L)
        assertEquals(10 * min, Restricted.appUsed("tv.a"))
    }

    @Test
    fun dailyTotalLocksAndNeedsParentalAllowance() {
        val today = now
        Restricted.chooseAppLimit("tv.a", 30)
        Restricted.chooseAppSession("tv.a", 0)
        Restricted.countWatch("tv.a", 30 * min, today)
        assertEquals(KidsLock.AppLimit("tv.a"), Restricted.lockNow("tv.a", today))
        assertEquals(KidsLock.AppLimit("tv.a"), Restricted.refreshLock(now = today))
        assertNull(Restricted.breakLock(today))
        Restricted.allow(15, "tv.a")
        assertNull(Restricted.appLimitLock("tv.a", System.currentTimeMillis()))
    }

    @Test
    fun breakWinsWhenSingleWatchAndDailyTotalBothReachZero() {
        Restricted.chooseAppLimit("tv.a", 30)
        Restricted.chooseAppSession("tv.a", 30)
        Restricted.countWatch("tv.a", 30 * min, now)
        assertEquals(KidsLock.Break(now + 10 * min), Restricted.lockNow("tv.a", now))
        assertEquals(KidsLock.Break(now + 10 * min), Restricted.lockNow("tv.b", now + min))
        // After the break, today's total is still used up, so the AppLimit screen takes over.
        assertEquals(KidsLock.AppLimit("tv.a"), Restricted.lockNow("tv.a", now + 10 * min))
    }

    @Test
    fun defaultSingleWatchAppliesToAppsWithDailyLimitUnlessOverridden() {
        Restricted.chooseContinuousMinutes(45)
        Restricted.chooseAppLimit("tv.a", 120)
        assertEquals(45, Restricted.appSessionLimit("tv.a"))
        Restricted.chooseAppSession("tv.a", 0)
        assertEquals(0, Restricted.appSessionLimit("tv.a"))
        Restricted.chooseAppSession("tv.a", 20)
        assertEquals(20, Restricted.appSessionLimit("tv.a"))
        Restricted.chooseAppSession("tv.a", null)
        assertEquals(45, Restricted.appSessionLimit("tv.a"))
    }

    @Test
    fun singleWatchOnlyAppTurnsModeOnAndOff() {
        Restricted.chooseAppSession("tv.a", 15)
        assertTrue(Restricted.active)
        assertTrue(Restricted.isLimited("tv.a"))
        assertFalse(Restricted.isLimited("tv.b"))
        Restricted.countWatch("tv.b", 20 * min, now)
        assertEquals(0L, Restricted.appUsed("tv.b"))
        Restricted.chooseAppSession("tv.a", null)
        assertFalse(Restricted.active)
    }

    @Test
    fun eyeCareChoicesPersistAndStayIndependentFromScreensaver() {
        Restricted.chooseEyeCareMode(EyeCareMode.Videos)
        Restricted.chooseEyeCarePace(EyeCarePace.Brisk)
        assertEquals("videos", context.getSharedPreferences("restricted", Context.MODE_PRIVATE).getString("eye_care_mode", null))
        assertEquals("brisk", context.getSharedPreferences("restricted", Context.MODE_PRIVATE).getString("eye_care_pace", null))
    }
}
