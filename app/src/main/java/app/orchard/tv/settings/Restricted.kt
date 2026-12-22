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

    /** A single-app watching stretch reached its limit; nothing else opens until [untilMs]. */
    data class Break(val untilMs: Long) : KidsLock
}

enum class EyeCareMode(val key: String) {
    Animation("animation"),
    Videos("videos");

    companion object {
        fun of(key: String?): EyeCareMode = entries.firstOrNull { it.key == key } ?: Animation
    }
}

enum class EyeCarePace(val key: String, val stepMs: Long) {
    Relaxed("relaxed", 750L),
    Standard("standard", 500L),
    Brisk("brisk", 350L);

    companion object {
        fun of(key: String?): EyeCarePace = entries.firstOrNull { it.key == key } ?: Standard
    }
}

/** Pure rules for per-app daily limits, single-watch limits and eye-care breaks. */
object AppLimitsTime {
    const val DAY = 24 * 60
    const val DEFAULT_CONTINUOUS_MINUTES = 30
    const val DEFAULT_BREAK_MINUTES = 10
    const val MAX_CONTINUOUS_MINUTES = 24 * 60
    const val MAX_BREAK_MINUTES = 240

    fun limitMs(minutes: Int): Long = minutes.coerceAtLeast(0) * 60_000L

    fun usedAfter(minutes: Int, usedMs: Long, watchedMs: Long): Long =
        if (watchedMs <= 0) usedMs.coerceAtLeast(0) else usedMs.coerceAtLeast(0) + watchedMs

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

    /** Adds [watchedMs] to one app's single-watch stretch and starts a break when it reaches the limit. */
    data class WatchResult(val usedMs: Long, val sessionMs: Long, val breakUntil: Long)

    fun watch(
        usedMs: Long,
        sessionMs: Long,
        breakUntil: Long,
        watchedMs: Long,
        now: Long,
        sessionMinutes: Int,
        breakMinutes: Int,
        allowUntil: Long = 0L,
    ): WatchResult {
        if (watchedMs <= 0 || breakUntil > now) return WatchResult(usedMs, sessionMs, breakUntil)
        val used = usedMs.coerceAtLeast(0) + watchedMs
        var session = sessionMs.coerceAtLeast(0) + watchedMs
        var breakEnd = breakUntil
        if (sessionMinutes > 0 && session >= sessionMinutes * 60_000L && allowUntil <= now) {
            session = 0
            breakEnd = now + breakMinutes.coerceAtLeast(1) * 60_000L
        }
        return WatchResult(used, session, breakEnd)
    }

    /** An idle stretch as long as the configured break resets single-watch counters. */
    fun idle(sessionMs: Long, breakUntil: Long, idleMs: Long, breakMinutes: Int, now: Long): Long {
        if (breakUntil > now) return sessionMs
        return if (idleMs >= breakMinutes.coerceAtLeast(1) * 60_000L) 0L else sessionMs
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
    val active: Boolean
        get() = appLimits.isNotEmpty() || appSessions.values.any { it > 0 }

    private var usageDay = ""
    private var clockBehindNoted = false

    /** A warning for Home to show while it is in front (KidsWatch); counts up for each new one. */
    var warning by mutableStateOf<Pair<String, Long>?>(null)

    /** Per-app daily minutes in Kids mode: package to minutes. 0 or absent is no limit. */
    var appLimits by mutableStateOf<Map<String, Int>>(emptyMap()); private set

    /**
     * Per-app single-watch minutes: package to minutes. 0 is explicitly no single-watch limit;
     * an absent package uses [continuousMinutes] when its daily limit is set.
     */
    var appSessions by mutableStateOf<Map<String, Int>>(emptyMap()); private set

    /** The current single-watch stretch for each app, in milliseconds. */
    var appSessionMs by mutableStateOf<Map<String, Long>>(emptyMap()); private set

    /** Today's watching per limited app, in milliseconds. */
    var appUsedMs by mutableStateOf<Map<String, Long>>(emptyMap()); private set

    /** A parent's allowance for one app, package to wall-clock end; not kept across a new day. */
    private var appAllowUntil by mutableStateOf<Map<String, Long>>(emptyMap())

    /** The app whose daily limit just ran out, for Home to name and to offer the parental PIN. */
    var dueApp by mutableStateOf<String?>(null); private set

    /** Default single-watch minutes for a limited app without its own value. */
    var continuousMinutes by mutableStateOf(AppLimitsTime.DEFAULT_CONTINUOUS_MINUTES); private set

    /** How long a break lasts, and how long an idle stretch resets the continuous counter. */
    var breakMinutes by mutableStateOf(AppLimitsTime.DEFAULT_BREAK_MINUTES); private set

    /** Wall-clock end of the current break; 0 means no break. */
    var breakUntil by mutableStateOf(0L); private set

    /** The limited app watched when the current break started, so its daily limit follows after it. */
    var breakPkg by mutableStateOf<String?>(null); private set

    /** What plays during an eye-care break; independent of the TV screensaver. */
    var eyeCareMode by mutableStateOf(EyeCareMode.Animation); private set

    /** How fast the built-in eye-care prompts change. */
    var eyeCarePace by mutableStateOf(EyeCarePace.Standard); private set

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
        appSessions = parseIntMap(p.getString("app_sessions", "") ?: "")
            .filterValues { it in 0..AppLimitsTime.DAY }
        appSessionMs = parseLongMap(p.getString("app_session_ms", "") ?: "")
        appUsedMs = parseLongMap(p.getString("app_used_ms", "") ?: "")
        appAllowUntil = parseLongMap(p.getString("app_allow_until", "") ?: "")
        continuousMinutes = p.getInt("continuous_minutes", AppLimitsTime.DEFAULT_CONTINUOUS_MINUTES)
            .coerceIn(1, AppLimitsTime.MAX_CONTINUOUS_MINUTES)
        breakMinutes = p.getInt("break_minutes", AppLimitsTime.DEFAULT_BREAK_MINUTES)
            .coerceIn(1, AppLimitsTime.MAX_BREAK_MINUTES)
        breakUntil = p.getLong("break_until", 0L).coerceAtLeast(0L)
        breakPkg = p.getString("break_pkg", null)?.takeIf { it.isNotBlank() }
        eyeCareMode = EyeCareMode.of(p.getString("eye_care_mode", null))
        eyeCarePace = EyeCarePace.of(p.getString("eye_care_pace", null))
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
        val now = System.currentTimeMillis()
        rollDay(now)
        val next = minutes.coerceIn(0, AppLimitsTime.DAY)
        val limits = if (next == 0) appLimits - pkg else appLimits + (pkg to next)
        appLimits = limits
        var sessions = appSessions
        if (next == 0 && appSessions[pkg] == 0) {
            sessions = sessions - pkg
            appSessions = sessions
        }
        val allow = appAllowUntil - pkg
        appAllowUntil = allow
        if (dueApp == pkg) dueApp = null
        prefs().edit {
            putString("app_limits", encodeIntMap(limits))
            putString("app_sessions", encodeIntMap(sessions))
            putString("app_allow_until", encodeLongMap(allow))
        }
        if (!active) clearRestState() else refreshLock(now = now)
    }

    /** Replaces every app limit at once (the phone page); old allowances are cleared like rules. */
    fun chooseAppLimits(limits: Map<String, Int>) {
        val now = System.currentTimeMillis()
        rollDay(now)
        val clean = limits.mapValues { (_, minutes) -> minutes.coerceIn(0, AppLimitsTime.DAY) }
            .filterValues { it > 0 }
        appLimits = clean
        val sessions = appSessions.filter { (pkg, minutes) -> minutes > 0 || pkg in clean }
        appSessions = sessions
        appSessionMs = appSessionMs.filterKeys { it in clean || (sessions[it] ?: 0) > 0 }
        appAllowUntil = emptyMap()
        dueApp = null
        prefs().edit {
            putString("app_limits", encodeIntMap(clean))
            putString("app_sessions", encodeIntMap(sessions))
            putString("app_session_ms", encodeLongMap(appSessionMs))
            putString("app_allow_until", "")
        }
        if (!active) clearRestState() else refreshLock(now = now)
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

    /** Sets one app's single-watch limit; 0 turns it off, null follows the default. */
    fun chooseAppSession(pkg: String, minutes: Int?) {
        val now = System.currentTimeMillis()
        rollDay(now)
        val next = minutes?.coerceIn(0, AppLimitsTime.DAY)
        val sessions = when {
            next == null -> appSessions - pkg
            next == 0 && appLimit(pkg) <= 0 -> appSessions - pkg
            else -> appSessions + (pkg to next)
        }
        appSessions = sessions
        val stretches = appSessionMs - pkg
        appSessionMs = stretches
        if (dueApp == pkg) dueApp = null
        prefs().edit {
            putString("app_sessions", encodeIntMap(sessions))
            putString("app_session_ms", encodeLongMap(stretches))
        }
        if (!active) clearRestState() else refreshLock(now = now)
    }

    /** Replaces every per-app single-watch value at once (the phone page). */
    fun chooseAppSessions(sessions: Map<String, Int>) {
        val now = System.currentTimeMillis()
        rollDay(now)
        val clean = sessions.mapValues { (_, minutes) -> minutes.coerceIn(0, AppLimitsTime.DAY) }
            .filter { (pkg, minutes) -> minutes > 0 || appLimit(pkg) > 0 }
        appSessions = clean
        appSessionMs = emptyMap()
        prefs().edit {
            putString("app_sessions", encodeIntMap(clean))
            putString("app_session_ms", "")
        }
        if (!active) clearRestState() else refreshLock(now = now)
    }

    /** Makes one app follow the default single-watch duration again. */
    fun clearAppSession(pkg: String) = chooseAppSession(pkg, null)

    fun chooseEyeCareMode(mode: EyeCareMode) {
        eyeCareMode = mode
        prefs().edit { putString("eye_care_mode", mode.key) }
    }

    fun chooseEyeCarePace(pace: EyeCarePace) {
        eyeCarePace = pace
        prefs().edit { putString("eye_care_pace", pace.key) }
    }

    fun chooseContinuousMinutes(minutes: Int) {
        val now = System.currentTimeMillis()
        rollDay(now)
        continuousMinutes = minutes.coerceIn(1, AppLimitsTime.MAX_CONTINUOUS_MINUTES)
        val explicit = appSessions.filterValues { it > 0 }.keys
        val stretches = appSessionMs.filterKeys { it in explicit }
        appSessionMs = stretches
        prefs().edit {
            putInt("continuous_minutes", continuousMinutes)
            putString("app_session_ms", encodeLongMap(stretches))
        }
        refreshLock(now = now)
    }

    fun chooseBreakMinutes(minutes: Int) {
        val now = System.currentTimeMillis()
        rollDay(now)
        breakMinutes = minutes.coerceIn(1, AppLimitsTime.MAX_BREAK_MINUTES)
        prefs().edit { putInt("break_minutes", breakMinutes) }
        refreshLock(now = now)
    }

    fun appLimit(pkg: String): Int = appLimits[pkg] ?: 0

    /** The single-watch minutes that apply to [pkg]; 0 means no single-watch limit. */
    fun appSessionLimit(pkg: String): Int {
        val daily = appLimit(pkg)
        val explicit = appSessions[pkg]
        return when {
            explicit == 0 -> 0
            explicit != null -> explicit.coerceIn(0, AppLimitsTime.DAY)
            daily > 0 -> continuousMinutes
            else -> 0
        }
    }

    fun isLimited(pkg: String): Boolean = appLimit(pkg) > 0 || (appSessions[pkg] ?: 0) > 0

    val hasAppLimits: Boolean get() = appLimits.isNotEmpty()

    /** Clears every app limit, from ADB when the PIN is forgotten (ConfigReceiver kids_off/clear_pin). */
    fun turnOff() {
        appLimits = emptyMap()
        appSessions = emptyMap()
        appSessionMs = emptyMap()
        appAllowUntil = emptyMap()
        dueApp = null
        clearRestState()
        prefs().edit {
            putString("app_limits", "")
            putString("app_sessions", "")
            putString("app_session_ms", "")
            putString("app_allow_until", "")
        }
    }

    private fun clearRestState() {
        appSessions = appSessions.filterValues { it > 0 }
        appSessionMs = emptyMap()
        breakUntil = 0
        breakPkg = null
        lock = null
        prefs().edit {
            putString("app_sessions", encodeIntMap(appSessions))
            putString("app_session_ms", "")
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
        appSessionMs = emptyMap()
        appAllowUntil = emptyMap()
        dueApp = null
        breakUntil = 0
        breakPkg = null
        lock = null
        prefs().edit {
            putString("usage_day", usageDay)
            putString("app_used_ms", "")
            putString("app_session_ms", "")
            putString("app_allow_until", "")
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

    private fun saveRest(until: Long, pkg: String?) {
        breakUntil = until
        breakPkg = pkg
        prefs().edit {
            putLong("break_until", until)
            putString("break_pkg", pkg ?: "")
        }
    }

    private fun saveSessions(map: Map<String, Long>) {
        appSessionMs = map
        prefs().edit { putString("app_session_ms", encodeLongMap(map)) }
    }

    /**
     * Records [watchedMs] in [pkg]. Its daily use and its own current single-watch stretch grow
     * together. Reaching the single-watch limit starts a break and exits the app; a parent's
     * allowance suppresses the break trigger until it ends.
     */
    fun countWatch(pkg: String, watchedMs: Long, now: Long = System.currentTimeMillis()) {
        if (!active || watchedMs <= 0) return
        if (!isLimited(pkg)) return
        rollDay(now)
        if (breakUntil > now) return
        val result = AppLimitsTime.watch(
            usedMs = appUsed(pkg),
            sessionMs = appSessionMs[pkg] ?: 0L,
            breakUntil = breakUntil,
            watchedMs = watchedMs,
            now = now,
            sessionMinutes = appSessionLimit(pkg),
            breakMinutes = breakMinutes,
            allowUntil = appAllowUntil(pkg),
        )
        if (result.usedMs != appUsed(pkg)) saveAppUsed(appUsedMs + (pkg to result.usedMs))
        val startedBreak = result.breakUntil > breakUntil && result.breakUntil > now
        if (result.sessionMs != (appSessionMs[pkg] ?: 0L)) {
            val nextSessions = appSessionMs.toMutableMap()
            nextSessions[pkg] = result.sessionMs
            saveSessions(nextSessions)
        }
        if (result.breakUntil != breakUntil || startedBreak) {
            saveRest(result.breakUntil, pkg.takeIf { startedBreak } ?: breakPkg)
        }
        syncDue(pkg, now)
        refreshLock(pkg, now)
    }

    private fun syncDue(pkg: String, now: Long) {
        if (breakUntil > now) return
        dueApp = if (appLimitLock(pkg, now) != null) pkg else dueApp?.takeIf { appLimitLock(it, now) != null }
    }

    /** Resets single-watch stretches after an idle period as long as a break. */
    fun countIdle(idleMs: Long, now: Long = System.currentTimeMillis()) {
        if (!active || idleMs <= 0) return
        rollDay(now)
        if (breakUntil > now) return
        if (idleMs >= breakMinutes.coerceAtLeast(1) * 60_000L && appSessionMs.isNotEmpty()) {
            saveSessions(emptyMap())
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
        val running = breakLock(now)
        val after = if (running == null && (breakUntil != 0L || breakPkg != null)) finishBreak() else null
        val next = running ?: listOfNotNull(pkg, after, dueApp)
            .firstNotNullOfOrNull { appLimitLock(it, now) }
        if (next != lock) lock = next
        return next
    }

    /** Recomputes the shown lock from the current state, preferring a running break. */
    fun refreshLock(pkg: String? = dueApp ?: lockPackage(), now: Long = System.currentTimeMillis()): KidsLock? {
        if (!active) {
            lock = null
            return null
        }
        rollDay(now)
        val running = breakLock(now)
        val after = if (running == null && (breakUntil != 0L || breakPkg != null)) finishBreak() else null
        val next = running ?: listOfNotNull(pkg, after, dueApp, lockPackage())
            .firstNotNullOfOrNull { appLimitLock(it, now) }
        if (next != lock) lock = next
        return next
    }

    private fun finishBreak(): String? {
        val after = breakPkg
        saveRest(0, null)
        if (appSessionMs.isNotEmpty()) saveSessions(emptyMap())
        return after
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
        // A parent's allowance suppresses only this app's break trigger; other apps keep theirs.
        if (breakPkg == pkg) saveRest(0, null)
        if (lock is KidsLock.AppLimit && lock == KidsLock.AppLimit(pkg)) lock = null
        refreshLock(now = now)
    }

    /** A parent ends the current break from the PIN dialog. */
    fun endBreak() {
        val now = System.currentTimeMillis()
        rollDay(now)
        saveRest(0, null)
        saveSessions(emptyMap())
        if (lock is KidsLock.Break) lock = null
        refreshLock(now = now)
    }

    /** How long [pkg] can still be watched before its own limit locks it, or null. */
    fun untilAppLockMs(pkg: String, now: Long = System.currentTimeMillis()): Long? {
        if (!active) return null
        rollDay(now)
        return AppLimitsTime.untilLockMs(appLimit(pkg), appUsed(pkg), appAllowUntil(pkg), now)
    }

    /** How long until [pkg]'s own single-watch limit starts a break, or null. */
    fun untilSessionMs(pkg: String, now: Long = System.currentTimeMillis()): Long? {
        if (!active || breakUntil > now) return null
        val minutes = appSessionLimit(pkg)
        if (minutes <= 0) return null
        return (minutes * 60_000L - (appSessionMs[pkg] ?: 0L)).coerceAtLeast(0L)
    }

    /** A parent gives [pkg] more time, for example when its daily limit has just run out. */
    fun allow(minutes: Int?, app: String) = allowApp(app, minutes)

    private fun endOfDay(now: Long): Long =
        Instant.ofEpochMilli(now).atZone(ZoneId.systemDefault()).toLocalDate().plusDays(1)
            .atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()

    internal fun resetForTest() {
        if (::app.isInitialized) prefs().edit { clear() }
        started = false
        usageDay = ""
        clockBehindNoted = false
        warning = null
        appLimits = emptyMap()
        appSessions = emptyMap()
        appSessionMs = emptyMap()
        appUsedMs = emptyMap()
        appAllowUntil = emptyMap()
        dueApp = null
        continuousMinutes = AppLimitsTime.DEFAULT_CONTINUOUS_MINUTES
        breakMinutes = AppLimitsTime.DEFAULT_BREAK_MINUTES
        breakUntil = 0L
        breakPkg = null
        eyeCareMode = EyeCareMode.Animation
        eyeCarePace = EyeCarePace.Standard
        lock = null
    }
}
