package app.orchard.tv.settings

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.edit
import app.orchard.tv.system.DiagLog
import java.time.Instant
import java.time.ZoneId

/** Why a limited app was closed or is being kept away. */
sealed interface KidsLock {
    /** A single app used its own daily allowance. */
    data class AppLimit(val pkg: String) : KidsLock

    /** A continuous watching stretch reached its limit; nothing else opens until [untilMs]. */
    data class Break(val untilMs: Long) : KidsLock
}

/** Pure rules for per-app daily limits and the global watching break. */
object AppLimitsTime {
    const val DAY = 24 * 60
    const val DEFAULT_CONTINUOUS_MINUTES = 30
    const val DEFAULT_BREAK_MINUTES = 10
    const val MAX_CONTINUOUS_MINUTES = 24 * 60
    const val MAX_BREAK_MINUTES = 240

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

    /**
     * Adds watching to [usedMs] and [continuousMs]. Once the continuous stretch reaches
     * [continuousMinutes], a break starts for [breakMinutes]. A parent's allowance suppresses
     * only the break trigger; time still accumulates so the break is due when it ends.
     */
    fun watch(
        usedMs: Long,
        continuousMs: Long,
        breakUntil: Long,
        watchedMs: Long,
        now: Long,
        continuousMinutes: Int,
        breakMinutes: Int,
        allowUntil: Long = 0L,
    ): Triple<Long, Long, Long> {
        if (watchedMs <= 0 || breakUntil > now) return Triple(usedMs, continuousMs, breakUntil)
        val used = usedMs.coerceAtLeast(0) + watchedMs
        var continuous = continuousMs.coerceAtLeast(0) + watchedMs
        var breakEnd = breakUntil
        if (continuousMinutes > 0 && continuous >= continuousMinutes * 60_000L && allowUntil <= now) {
            continuous = 0
            breakEnd = now + breakMinutes.coerceAtLeast(1) * 60_000L
        }
        return Triple(used, continuous, breakEnd)
    }

    /** An idle stretch as long as the configured break resets the continuous watching counter. */
    fun idle(continuousMs: Long, breakUntil: Long, idleMs: Long, breakMinutes: Int, now: Long): Long {
        if (breakUntil > now) return continuousMs
        return if (idleMs >= breakMinutes.coerceAtLeast(1) * 60_000L) 0L else continuousMs
    }

    fun breakActive(active: Boolean, breakUntil: Long, now: Long): Boolean = active && breakUntil > now
}

/**
 * Children's app limits: the owner's normal Home stays exactly as set, while chosen apps get a daily
 * watching limit and every limited app shares one continuous-watching break rule. Reaching a limit
 * exits that app and asks for the parental PIN. There is no separate mode switch: setting a limit
 * for any app turns enforcement on, and clearing every limit turns it off.
 *
 * Compose state, written on the main thread only; Home Guard reads it in the same process.
 */
object Restricted {
    private const val PREFS = "restricted"
    private var started = false
    private lateinit var app: Context

    /** A limit is set for at least one app: app limits and breaks are enforced. */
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

    /** How long all limited apps may be watched continuously before a break. */
    var continuousMinutes by mutableStateOf(AppLimitsTime.DEFAULT_CONTINUOUS_MINUTES); private set

    /** How long a break lasts, and how long an idle stretch resets the continuous counter. */
    var breakMinutes by mutableStateOf(AppLimitsTime.DEFAULT_BREAK_MINUTES); private set

    /** Continuous watching shared by all limited apps, in milliseconds. */
    var continuousMs by mutableStateOf(0L); private set

    /** Wall-clock end of the current break; 0 means no break. */
    var breakUntil by mutableStateOf(0L); private set

    /** The limited app watched when the current break started, so its daily limit follows after it. */
    private var breakPkg: String? = null

    /** The active lock shown by Home, updated by KidsWatch. */
    var lock by mutableStateOf<KidsLock?>(null)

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
        continuousMinutes = p.getInt("continuous_minutes", AppLimitsTime.DEFAULT_CONTINUOUS_MINUTES)
            .coerceIn(1, AppLimitsTime.MAX_CONTINUOUS_MINUTES)
        breakMinutes = p.getInt("break_minutes", AppLimitsTime.DEFAULT_BREAK_MINUTES)
            .coerceIn(1, AppLimitsTime.MAX_BREAK_MINUTES)
        continuousMs = p.getLong("continuous_ms", 0L).coerceAtLeast(0L)
        breakUntil = p.getLong("break_until", 0L).coerceAtLeast(0L)
        breakPkg = p.getString("break_pkg", null)?.takeIf { it.isNotBlank() }
        rollDay(System.currentTimeMillis())
        refreshLock()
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
        if (!active) clearRestState() else refreshLock()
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
        if (!active) clearRestState() else refreshLock()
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

    fun chooseContinuousMinutes(minutes: Int) {
        rollDay(System.currentTimeMillis())
        continuousMinutes = minutes.coerceIn(1, AppLimitsTime.MAX_CONTINUOUS_MINUTES)
        // A new continuous limit applies from now: keep no partial counter that could fire at once.
        continuousMs = 0
        prefs().edit {
            putInt("continuous_minutes", continuousMinutes)
            putLong("continuous_ms", 0)
        }
        refreshLock()
    }

    fun chooseBreakMinutes(minutes: Int) {
        rollDay(System.currentTimeMillis())
        breakMinutes = minutes.coerceIn(1, AppLimitsTime.MAX_BREAK_MINUTES)
        prefs().edit { putInt("break_minutes", breakMinutes) }
        refreshLock()
    }

    fun appLimit(pkg: String): Int = appLimits[pkg] ?: 0

    val hasAppLimits: Boolean get() = appLimits.isNotEmpty()

    /** Clears every app limit, from ADB when the PIN is forgotten (ConfigReceiver kids_off/clear_pin). */
    fun turnOff() {
        appLimits = emptyMap()
        appAllowUntil = emptyMap()
        dueApp = null
        clearRestState()
        prefs().edit {
            putString("app_limits", "")
            putString("app_allow_until", "")
        }
    }

    private fun clearRestState() {
        continuousMs = 0
        breakUntil = 0
        breakPkg = null
        lock = null
        prefs().edit {
            putLong("continuous_ms", 0)
            putLong("break_until", 0)
            putString("break_pkg", "")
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
        continuousMs = 0
        breakUntil = 0
        breakPkg = null
        lock = null
        prefs().edit {
            putString("usage_day", usageDay)
            putString("app_used_ms", "")
            putString("app_allow_until", "")
            putLong("continuous_ms", 0)
            putLong("break_until", 0)
            putString("break_pkg", "")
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

    private fun saveRest(continuous: Long, until: Long, pkg: String?) {
        continuousMs = continuous
        breakUntil = until
        breakPkg = pkg
        prefs().edit {
            putLong("continuous_ms", continuous)
            putLong("break_until", until)
            putString("break_pkg", pkg ?: "")
        }
    }

    /**
     * Records [watchedMs] in [pkg]. Only capped apps count: their daily use and the shared
     * continuous stretch grow together. Reaching the continuous limit starts a break and exits
     * the app; a parent's allowance suppresses the break trigger until it ends.
     */
    fun countWatch(pkg: String, watchedMs: Long, now: Long = System.currentTimeMillis()) {
        if (!active || watchedMs <= 0) return
        val minutes = appLimit(pkg)
        if (minutes <= 0) return
        rollDay(now)
        if (breakUntil > now) return
        val used = AppLimitsTime.usedAfter(minutes, appUsed(pkg), watchedMs)
        val (_, continuous, until) = AppLimitsTime.watch(
            usedMs = appUsed(pkg),
            continuousMs = continuousMs,
            breakUntil = breakUntil,
            watchedMs = watchedMs,
            now = now,
            continuousMinutes = continuousMinutes,
            breakMinutes = breakMinutes,
            allowUntil = appAllowUntil(pkg),
        )
        if (used != appUsed(pkg)) saveAppUsed(appUsedMs + (pkg to used))
        val startedBreak = until > breakUntil && until > now
        if (continuous != continuousMs || until != breakUntil || startedBreak) {
            val nextPkg = when {
                startedBreak -> pkg
                until == 0L -> null
                else -> breakPkg
            }
            saveRest(continuous, until, nextPkg)
        }
        refreshLock(pkg, now)
    }

    /** Resets the continuous stretch after an idle period as long as a break. */
    fun countIdle(idleMs: Long, now: Long = System.currentTimeMillis()) {
        if (!active || idleMs <= 0) return
        rollDay(now)
        val next = AppLimitsTime.idle(continuousMs, breakUntil, idleMs, breakMinutes, now)
        if (next != continuousMs) {
            continuousMs = next
            prefs().edit { putLong("continuous_ms", next) }
        }
    }

    /** Today's watching in [pkg] in milliseconds. */
    fun appUsed(pkg: String): Long = appUsedMs[pkg] ?: 0

    fun appAllowUntil(pkg: String): Long = appAllowUntil[pkg] ?: 0

    /** The break currently running, if any. */
    fun breakLock(now: Long = System.currentTimeMillis()): KidsLock.Break? {
        if (!AppLimitsTime.breakActive(active, breakUntil, now)) return null
        return KidsLock.Break(breakUntil)
    }

    /** The lock [pkg] has earned by itself through its daily limit, if any. */
    fun appLimitLock(pkg: String, now: Long = System.currentTimeMillis()): KidsLock.AppLimit? {
        if (!active) return null
        rollDay(now)
        val minutes = appLimit(pkg)
        if (minutes <= 0) return null
        if (AppLimitsTime.locked(minutes, appUsed(pkg), appAllowUntil(pkg), now)) {
            return KidsLock.AppLimit(pkg)
        }
        return null
    }

    /** A running break comes first; once it ends, a due daily limit takes over. */
    fun lockNow(
        pkg: String? = null,
        now: Long = System.currentTimeMillis(),
    ): KidsLock? {
        if (!active) {
            lock = null
            return null
        }
        rollDay(now)
        val next = breakLock(now) ?: pkg?.let { appLimitLock(it, now) }
        if (next != lock) lock = next
        if (breakLock(now) == null && breakPkg != null) {
            breakPkg = null
            prefs().edit { putString("break_pkg", "") }
        }
        return next
    }

    /** Recomputes the shown lock from the current state, preferring a running break. */
    fun refreshLock(pkg: String? = dueApp ?: lockPackage(), now: Long = System.currentTimeMillis()): KidsLock? {
        if (!active) {
            lock = null
            return null
        }
        rollDay(now)
        val source = breakPkg ?: pkg ?: if (breakUntil > now) lockPackage() else dueApp
        val next = breakLock(now) ?: source?.let { appLimitLock(it, now) }
        if (next != lock) lock = next
        if (breakLock(now) == null && breakUntil != 0L) saveRest(0, 0, null)
        return next
    }

    private fun lockPackage(): String? = (lock as? KidsLock.AppLimit)?.pkg

    /** Marks [pkg] as the app that just reached its limit (shown on Home). */
    fun noteAppDue(pkg: String) {
        if (active && appLimitLock(pkg) != null) dueApp = pkg
    }

    fun clearAppDue(pkg: String? = null) {
        if (pkg == null || dueApp == pkg) {
            dueApp = null
            if (lock is KidsLock.AppLimit && (pkg == null || lock == KidsLock.AppLimit(pkg))) {
                lock = breakLock()
            }
        }
    }

    /** A parent lets [pkg] run for [minutes] more, or until the end of today with null. */
    fun allowApp(pkg: String, minutes: Int?) {
        val now = System.currentTimeMillis()
        rollDay(now)
        val until = if (minutes == null) endOfDay(now) else maxOf(now, appAllowUntil(pkg)) + minutes * 60_000L
        saveAppAllow(appAllowUntil + (pkg to until))
        if (dueApp == pkg) dueApp = null
        // The parent is present now: end any break and restart the continuous stretch cleanly.
        saveRest(0, 0, null)
        if (lock is KidsLock.AppLimit && lock == KidsLock.AppLimit(pkg)) lock = null
        refreshLock()
    }

    /** A parent ends the current break from the PIN dialog. */
    fun endBreak() {
        val now = System.currentTimeMillis()
        rollDay(now)
        saveRest(0, 0, null)
        if (lock is KidsLock.Break) lock = null
        refreshLock(now = now)
    }

    /** How long [pkg] can still be watched before its own limit locks it, or null. */
    fun untilAppLockMs(pkg: String, now: Long = System.currentTimeMillis()): Long? {
        if (!active) return null
        rollDay(now)
        return AppLimitsTime.untilLockMs(appLimit(pkg), appUsed(pkg), appAllowUntil(pkg), now)
    }

    /** How long until the shared continuous limit starts a break, or null when no app is limited. */
    fun untilBreakMs(now: Long = System.currentTimeMillis()): Long? {
        if (!active || breakUntil > now) return null
        return (continuousMinutes * 60_000L - continuousMs).coerceAtLeast(0L)
    }

    /** A parent gives [pkg] more time, for example when its daily limit has just run out. */
    fun allow(minutes: Int?, app: String) = allowApp(app, minutes)

    private fun endOfDay(now: Long): Long =
        Instant.ofEpochMilli(now).atZone(ZoneId.systemDefault()).toLocalDate().plusDays(1)
            .atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()
}
