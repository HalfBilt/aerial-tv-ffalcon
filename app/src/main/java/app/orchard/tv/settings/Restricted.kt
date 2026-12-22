package app.orchard.tv.settings

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.edit
import app.orchard.tv.system.DiagLog
import java.time.Instant
import java.time.ZoneId

/** Why a limited app was closed. */
sealed interface KidsLock {
    /** A single app used its own daily allowance. */
    data class AppLimit(val pkg: String) : KidsLock
}

/** Per-app daily limits, kept apart from the TV so that the rules can be tested. */
object AppLimitsTime {
    const val DAY = 24 * 60

    fun limitMs(minutes: Int): Long = minutes.coerceAtLeast(0) * 60_000L

    fun usedAfter(minutes: Int, usedMs: Long, watchedMs: Long): Long =
        if (minutes <= 0 || watchedMs <= 0) usedMs.coerceAtLeast(0) else usedMs.coerceAtLeast(0) + watchedMs

    /** Whether an app with [minutes] a day ([minutes] <= 0 is no limit) is over its limit at [now]. */
    fun locked(minutes: Int, usedMs: Long, allowUntil: Long, now: Long): Boolean =
        minutes > 0 && allowUntil <= now && usedMs >= limitMs(minutes)

    /**
     * How long until [locked] becomes true, or null when this app has no limit. While an allowance
     * runs, watching still counts against the limit; the app locks when the allowance ends if the
     * limit has been reached by then, and otherwise at the day's remaining minutes.
     */
    fun untilLockMs(minutes: Int, usedMs: Long, allowUntil: Long, now: Long): Long? {
        if (minutes <= 0) return null
        val limit = limitMs(minutes)
        if (allowUntil > now) {
            val left = limit - usedMs
            return if (left <= allowUntil - now) allowUntil - now else left
        }
        return (limit - usedMs).coerceAtLeast(0)
    }
}

/**
 * Children's app limits: the owner's normal Home stays exactly as set, while chosen apps get a daily
 * watching limit. Reaching a limit exits that app and asks for the parental PIN. There is no
 * separate mode switch: setting a limit for any app turns enforcement on, and clearing every
 * limit turns it off.
 *
 * Compose state, written on the main thread only; Home Guard reads it in the same process.
 */
object Restricted {
    private const val PREFS = "restricted"
    private var started = false
    private lateinit var app: Context

    /** A limit is set for at least one app: app limits are enforced. */
    val active: Boolean get() = appLimits.isNotEmpty()

    private var usageDay = ""
    private var clockBehindNoted = false

    /** A warning for Home to show while it is in front (KidsWatch); counts up for each new one. */
    var warning by mutableStateOf<Pair<String, Long>?>(null)

    /** Per-app daily minutes in Kids mode: package to minutes. 0 or absent is no limit. */
    var appLimits by mutableStateOf<Map<String, Int>>(emptyMap()); private set

    /** Today's watching per limited app, in milliseconds. */
    var appUsedMs by mutableStateOf<Map<String, Long>>(emptyMap()); private set

    /** A parent's allowance for one app, package to wall-clock end; not kept across a new day. */
    private var appAllowUntil by mutableStateOf<Map<String, Long>>(emptyMap())

    /** The app whose daily limit just ran out, for Home to name and to offer the parental PIN. */
    var dueApp by mutableStateOf<String?>(null); private set

    fun init(context: Context) {
        if (started) return
        started = true
        app = context.applicationContext
        val p = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        usageDay = p.getString("usage_day", "") ?: ""
        appLimits = parseIntMap(p.getString("app_limits", "") ?: "")
            .filterValues { it in 1..AppLimitsTime.DAY }
        appUsedMs = parseLongMap(p.getString("app_used_ms", "") ?: "")
        appAllowUntil = parseLongMap(p.getString("app_allow_until", "") ?: "")
        rollDay(System.currentTimeMillis())
    }

    private fun prefs() = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun parseIntMap(raw: String): Map<String, Int> =
        raw.lineSequence().mapNotNull { line ->
            val at = line.lastIndexOf('=')
            if (at <= 0) null else line.substring(0, at).trim().takeIf { it.isNotEmpty() }
                ?.let { pkg -> line.substring(at + 1).trim().toIntOrNull()?.let { pkg to it } }
        }.toMap()

    private fun parseLongMap(raw: String): Map<String, Long> =
        raw.lineSequence().mapNotNull { line ->
            val at = line.lastIndexOf('=')
            if (at <= 0) null else line.substring(0, at).trim().takeIf { it.isNotEmpty() }
                ?.let { pkg -> line.substring(at + 1).trim().toLongOrNull()?.let { pkg to it } }
        }.toMap()

    private fun encodeIntMap(map: Map<String, Int>): String =
        map.entries.joinToString("\n") { (pkg, value) -> "$pkg=$value" }

    private fun encodeLongMap(map: Map<String, Long>): String =
        map.entries.joinToString("\n") { (pkg, value) -> "$pkg=$value" }

    /** Sets one app's daily limit, replacing any allowance left under the old limit. */
    fun chooseAppLimit(pkg: String, minutes: Int) {
        rollDay(System.currentTimeMillis())
        val next = minutes.coerceIn(0, AppLimitsTime.DAY)
        val limits = if (next == 0) appLimits - pkg else appLimits + (pkg to next)
        appLimits = limits
        val allow = appAllowUntil - pkg
        appAllowUntil = allow
        if (dueApp == pkg) dueApp = null
        prefs().edit {
            putString("app_limits", encodeIntMap(limits))
            putString("app_allow_until", encodeLongMap(allow))
        }
    }

    /** Replaces every app limit at once (the phone page); old allowances are cleared like rules. */
    fun chooseAppLimits(limits: Map<String, Int>) {
        rollDay(System.currentTimeMillis())
        val clean = limits.mapValues { (_, minutes) -> minutes.coerceIn(0, AppLimitsTime.DAY) }
            .filterValues { it > 0 }
        appLimits = clean
        appAllowUntil = emptyMap()
        dueApp = null
        prefs().edit {
            putString("app_limits", encodeIntMap(clean))
            putString("app_allow_until", "")
        }
    }

    /** Cycles the TV's presets: none, 15, 30, 60, 120 minutes. */
    fun cycleAppLimit(pkg: String) {
        val presets = listOf(0, 15, 30, 60, 120)
        val current = appLimits[pkg] ?: 0
        // Keep a custom value set from the phone page in the cycle instead of skipping to "none".
        val cycle = (presets + current).distinct().sorted()
        val next = cycle[(cycle.indexOf(current) + 1) % cycle.size]
        chooseAppLimit(pkg, next)
    }

    fun appLimit(pkg: String): Int = appLimits[pkg] ?: 0

    val hasAppLimits: Boolean get() = appLimits.isNotEmpty()

    /** Clears every app limit, from ADB when the PIN is forgotten (ConfigReceiver kids_off/clear_pin). */
    fun turnOff() {
        appLimits = emptyMap()
        appAllowUntil = emptyMap()
        dueApp = null
        prefs().edit {
            putString("app_limits", "")
            putString("app_allow_until", "")
        }
    }

    private fun dayOf(now: Long) = Instant.ofEpochMilli(now).atZone(ZoneId.systemDefault()).toLocalDate().toString()

    /**
     * A new day starts with nothing watched; an allowance from yesterday is over. Only a later day
     * does: a day before it is the clock behind, not a new day.
     */
    private fun rollDay(now: Long) {
        val day = dayOf(now)
        if (day == usageDay) return
        if (usageDay.isNotEmpty() && day <= usageDay) {
            if (!clockBehindNoted) DiagLog.i("kids: clock at $day, before $usageDay; the day's time is kept")
            clockBehindNoted = true
            return
        }
        usageDay = day
        appUsedMs = emptyMap()
        appAllowUntil = emptyMap()
        dueApp = null
        prefs().edit {
            putString("usage_day", usageDay)
            putString("app_used_ms", "")
            putString("app_allow_until", "")
        }
    }

    private fun saveAppUsed(map: Map<String, Long>) {
        appUsedMs = map
        prefs().edit { putString("app_used_ms", encodeLongMap(map)) }
    }

    private fun saveAppAllow(map: Map<String, Long>) {
        appAllowUntil = map
        prefs().edit { putString("app_allow_until", encodeLongMap(map)) }
    }

    /** Adds [watchedMs] of watching to [pkg], when it has a daily limit in Kids mode. */
    fun countApp(pkg: String, watchedMs: Long, now: Long) {
        if (watchedMs <= 0) return
        val minutes = appLimit(pkg)
        if (minutes <= 0) return
        rollDay(now)
        val before = appUsedMs[pkg] ?: 0
        val after = AppLimitsTime.usedAfter(minutes, before, watchedMs)
        if (after != before) saveAppUsed(appUsedMs + (pkg to after))
    }

    /** Today's watching in [pkg] in milliseconds. */
    fun appUsed(pkg: String): Long = appUsedMs[pkg] ?: 0

    fun appAllowUntil(pkg: String): Long = appAllowUntil[pkg] ?: 0

    /** The lock [pkg] has earned by itself, if any. */
    fun appLockNow(pkg: String, now: Long = System.currentTimeMillis()): KidsLock? {
        if (!active) return null
        rollDay(now)
        val minutes = appLimit(pkg)
        if (minutes <= 0) return null
        if (AppLimitsTime.locked(minutes, appUsed(pkg), appAllowUntil(pkg), now)) {
            return KidsLock.AppLimit(pkg)
        }
        return null
    }

    /** Marks [pkg] as the app that just reached its limit (shown on Home). */
    fun noteAppDue(pkg: String) {
        if (active && appLockNow(pkg) != null) dueApp = pkg
    }

    fun clearAppDue(pkg: String? = null) {
        if (pkg == null || dueApp == pkg) dueApp = null
    }

    /** A parent lets [pkg] run for [minutes] more, or until the end of today with null. */
    fun allowApp(pkg: String, minutes: Int?) {
        val now = System.currentTimeMillis()
        rollDay(now)
        val until = if (minutes == null) endOfDay(now) else maxOf(now, appAllowUntil(pkg)) + minutes * 60_000L
        saveAppAllow(appAllowUntil + (pkg to until))
        if (dueApp == pkg) dueApp = null
    }

    /** How long [pkg] can still be watched before its own limit locks it, or null. */
    fun untilAppLockMs(pkg: String, now: Long = System.currentTimeMillis()): Long? {
        if (!active) return null
        rollDay(now)
        return AppLimitsTime.untilLockMs(appLimit(pkg), appUsed(pkg), appAllowUntil(pkg), now)
    }

    /** A parent gives [pkg] more time, for example when its daily limit has just run out. */
    fun allow(minutes: Int?, app: String) = allowApp(app, minutes)

    private fun endOfDay(now: Long): Long =
        Instant.ofEpochMilli(now).atZone(ZoneId.systemDefault()).toLocalDate().plusDays(1)
            .atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()

}
