package app.orchard.tv.settings

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.edit
import app.orchard.tv.system.DiagLog
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId

/**
 * Who the restricted mode is for. Kids shows every app with optional per-app daily limits;
 * Elders shows only the apps chosen. Nothing can be rearranged in either.
 */
enum class RestrictedKind(val key: String) {
    /** Every app, with optional per-app limits and the general time rules. */
    Kids("kids"),

    /** Bigger tiles with every name under them; no limits unless chosen. */
    Elders("elders");

    companion object {
        fun of(key: String?) = entries.firstOrNull { it.key == key } ?: Kids
    }
}

/** Why the restricted Home is locked, if it is. */
sealed interface KidsLock {
    /** A break after [RestrictedRules.breakEvery] minutes of watching, until [untilMs] (wall clock). */
    data class Break(val untilMs: Long) : KidsLock

    /** The day's minutes are used up. */
    data object DayUsed : KidsLock

    /** Outside the hours the TV may be watched: [RestrictedRules.startMinute] to [RestrictedRules.endMinute]. */
    data object Late : KidsLock

    /** A single app used its own daily allowance. */
    data class AppLimit(val pkg: String) : KidsLock
}

/**
 * The limits chosen; 0 is "none" for the day's minutes, [endMinute] and [breakEvery]. Any number
 * of minutes and any time of day: the TV offers a few of each, the phone page any (#133).
 */
data class RestrictedRules(
    val weekdayMinutes: Int = 0,
    val weekendMinutes: Int = 0,
    /** The TV may be watched from this minute of the day... */
    val startMinute: Int = KidsTime.DEFAULT_START,
    /** ...up to this one; 0 for all day. Always after [startMinute] (see [valid]). */
    val endMinute: Int = 0,
    /** Minutes of watching before a break of [breakMinutes]. */
    val breakEvery: Int = 0,
    val breakMinutes: Int = KidsTime.BREAK_MINUTES,
) {
    val any: Boolean get() = weekdayMinutes > 0 || weekendMinutes > 0 || endMinute > 0 || breakEvery > 0

    /** Within what the TV can keep: a day at most, a window that ends after it starts. */
    val valid: Boolean get() = weekdayMinutes in 0..KidsTime.DAY && weekendMinutes in 0..KidsTime.DAY &&
        startMinute in 0 until KidsTime.DAY && (endMinute == 0 || endMinute in startMinute + 1 until KidsTime.DAY) &&
        breakEvery in 0..KidsTime.DAY && breakMinutes in 1..120
}

/** What has been watched: kept per day, in wall-clock and watching milliseconds. */
data class KidsUsage(
    val usedMs: Long = 0,
    /** Watching since the last break, or since the TV last sat idle for a break's length. */
    val continuousMs: Long = 0,
    /** A break runs until then (wall clock); 0 for none. */
    val breakUntil: Long = 0,
    /** A parent allowed watching until then whatever the limits say (wall clock); 0 for none. */
    val allowUntil: Long = 0,
)

/**
 * The time rules, apart from the clock and the TV so that they can be tested: whether the TV is
 * locked now, and how long watching can go on before it is.
 */
object KidsTime {
    const val DAY = 24 * 60

    /** Where the window starts unless the phone page says otherwise: 6:00. */
    const val DEFAULT_START = 6 * 60
    const val BREAK_MINUTES = 5

    /** "7:05" for a minute of the day. */
    fun clock(minute: Int) = "%d:%02d".format(minute / 60, minute % 60)

    /**
     * Whether [today] ("2026-11-28") starts a new day after [stored], the day the usage counts for.
     * A day before it is the clock behind, not a new day: many TVs have no clock of their own and
     * start at a date from the past until the network sets the time, so a power cut used to wipe
     * the day's minutes and a break, and the limits were gone once the right date came back (#1826).
     */
    fun isNewDay(stored: String, today: String): Boolean = stored.isEmpty() || today > stored

    fun limitMinutes(rules: RestrictedRules, day: LocalDate): Int =
        if (day.dayOfWeek == DayOfWeek.SATURDAY || day.dayOfWeek == DayOfWeek.SUNDAY) rules.weekendMinutes else rules.weekdayMinutes

    private fun late(rules: RestrictedRules, at: LocalDateTime): Boolean {
        if (rules.endMinute <= 0) return false
        val m = at.hour * 60 + at.minute
        return m < rules.startMinute || m >= rules.endMinute
    }

    /** The lock the rules give at [now], ignoring a parent's allowance. */
    private fun ruleLock(rules: RestrictedRules, usage: KidsUsage, now: Long, zone: ZoneId): KidsLock? {
        val at = Instant.ofEpochMilli(now).atZone(zone).toLocalDateTime()
        if (late(rules, at)) return KidsLock.Late
        val limit = limitMinutes(rules, at.toLocalDate())
        if (limit > 0 && usage.usedMs >= limit * 60_000L) return KidsLock.DayUsed
        if (usage.breakUntil > now) return KidsLock.Break(usage.breakUntil)
        return null
    }

    fun lock(rules: RestrictedRules, usage: KidsUsage, now: Long, zone: ZoneId = ZoneId.systemDefault()): KidsLock? =
        if (usage.allowUntil > now) null else ruleLock(rules, usage, now, zone)

    /**
     * How long from [now] watching can go on before a lock, if one is coming: the day's minutes
     * left, the latest hour, the next break, or the end of a parent's allowance when the rules
     * would lock then. Null when nothing will lock today.
     */
    fun untilLockMs(rules: RestrictedRules, usage: KidsUsage, now: Long, zone: ZoneId = ZoneId.systemDefault()): Long? {
        if (lock(rules, usage, now, zone) != null) return 0
        val at = Instant.ofEpochMilli(now).atZone(zone).toLocalDateTime()
        if (usage.allowUntil > now) {
            // Watching does not count against the limits meanwhile only in that nothing locks;
            // the minutes still add up, so look at the end of the allowance as it will be then.
            val end = usage.copy(usedMs = usage.usedMs + (usage.allowUntil - now), allowUntil = 0)
            // So does the watching toward a break, which starts as soon as the allowance ends
            // (advance); unless that is the next day, when the day's watching starts over.
            val sameDay = Instant.ofEpochMilli(usage.allowUntil).atZone(zone).toLocalDate() == at.toLocalDate()
            val breakDue = sameDay && rules.breakEvery > 0 && usage.continuousMs + (usage.allowUntil - now) >= rules.breakEvery * 60_000L
            return if (breakDue || ruleLock(rules, end, usage.allowUntil, zone) != null) usage.allowUntil - now else null
        }
        val left = mutableListOf<Long>()
        val limit = limitMinutes(rules, at.toLocalDate())
        if (limit > 0) left += limit * 60_000L - usage.usedMs
        if (rules.endMinute > 0) {
            val cutoff = at.toLocalDate().atTime(rules.endMinute / 60, rules.endMinute % 60).atZone(zone).toInstant().toEpochMilli()
            left += cutoff - now
        }
        if (rules.breakEvery > 0) left += rules.breakEvery * 60_000L - usage.continuousMs
        return left.filter { it > 0 }.minOrNull()
    }

    /**
     * [usage] after [watchedMs] of watching (or [idleMs] of not watching) up to [now]: a break
     * starts once the continuous watching reaches the rules' length, and an idle stretch as long
     * as a break counts as one.
     */
    fun advance(rules: RestrictedRules, usage: KidsUsage, watchedMs: Long, idleMs: Long, now: Long): KidsUsage {
        var u = usage
        if (watchedMs > 0) u = u.copy(usedMs = u.usedMs + watchedMs, continuousMs = u.continuousMs + watchedMs)
        if (idleMs >= rules.breakMinutes * 60_000L) u = u.copy(continuousMs = 0)
        if (rules.breakEvery > 0 && u.continuousMs >= rules.breakEvery * 60_000L && u.allowUntil <= now) {
            u = u.copy(continuousMs = 0, breakUntil = now + rules.breakMinutes * 60_000L)
        }
        return u
    }
}

/** Per-app daily limits, kept apart from the TV so that the rules can be tested. */
object AppLimitsTime {
    fun limitMs(minutes: Int): Long = minutes.coerceAtLeast(0) * 60_000L

    fun usedAfter(minutes: Int, usedMs: Long, watchedMs: Long): Long =
        if (minutes <= 0 || watchedMs <= 0) usedMs.coerceAtLeast(0) else usedMs.coerceAtLeast(0) + watchedMs

    /**
     * Whether an app with [minutes] a day ([minutes] <= 0 is no limit) is over its limit at [now].
     * [allowUntil] is the parent's allowance for this app, [globalAllowUntil] for the whole TV.
     */
    fun locked(minutes: Int, usedMs: Long, allowUntil: Long, globalAllowUntil: Long, now: Long): Boolean =
        minutes > 0 && maxOf(allowUntil, globalAllowUntil) <= now && usedMs >= limitMs(minutes)

    /**
     * How long until [locked] becomes true, or null when this app has no limit. While an allowance
     * runs, watching still counts against the limit; the app locks when the allowance ends if the
     * limit has been reached by then, and otherwise at the day's remaining minutes.
     */
    fun untilLockMs(minutes: Int, usedMs: Long, allowUntil: Long, globalAllowUntil: Long, now: Long): Long? {
        if (minutes <= 0) return null
        val limit = limitMs(minutes)
        val allow = maxOf(allowUntil, globalAllowUntil)
        if (allow > now) {
            val left = limit - usedMs
            return if (left <= allow - now) allow - now else left
        }
        return (limit - usedMs).coerceAtLeast(0)
    }
}

/**
 * Kids and Elders mode (issues #133 #604 #159 #863 #718 #1013): a Home with nothing to rearrange
 * and Control Center without settings. Kids shows every app, optionally limits one app's daily
 * time, and keeps the general time rules; Elders shows only the tiles chosen. Starting it takes
 * nothing; leaving it takes the parental PIN, and only until Aerial's screensaver starts, the
 * screen goes off or Aerial restarts ([suspended]).
 *
 * The owner's own Home (order, folders, hidden apps) is never touched: the mode keeps its own list.
 * Compose state, written on the main thread only; Home Guard reads it in the same process.
 */
object Restricted {
    private const val PREFS = "restricted"
    private var started = false
    private lateinit var app: Context

    /** Set up and turned on: Home starts in the mode unless a parent left it ([suspended]). */
    var enabled by mutableStateOf(false); private set
    var kind by mutableStateOf(RestrictedKind.Kids); private set

    /** Tile keys (AppEntry.key) shown in the mode, in Home's order. */
    var allowed by mutableStateOf<List<String>>(emptyList()); private set

    /**
     * The packages behind [allowed] (an input's player, a shortcut's app), kept so that Home Guard
     * knows them without Home's app list. Written by HomeViewModel whenever it arranges.
     */
    var allowedPackages: Set<String> = emptySet(); private set

    /** Packages that play the TV's inputs: kept away like apps, unless an input is allowed. */
    var sourcePlayers: Set<String> = emptySet(); private set

    /** Other apps, opened by the remote's keys, the voice assistant or an app, are sent back to Home. */
    var blockOthers by mutableStateOf(true); private set
    var rules by mutableStateOf(RestrictedRules()); private set

    /** A parent left the mode with the PIN; it comes back by itself (see [rearm]). Not kept. */
    var suspended by mutableStateOf(false); private set

    /**
     * In the mode now. Kids mode shows every app, so it does not need an allow-list; Elders mode
     * still shows only the tiles picked for it.
     */
    val active: Boolean get() = enabled && !suspended && (kind == RestrictedKind.Kids || allowed.isNotEmpty())

    var usage by mutableStateOf(KidsUsage()); private set
    private var usageDay = ""
    private var clockBehindNoted = false

    /** The lock now, recomputed by KidsWatch; null while not locked or not [active]. */
    var lock by mutableStateOf<KidsLock?>(null)

    /** An app kept away by Home Guard, for Home to say so: its label (or package) and when. */
    var blocked by mutableStateOf<Pair<String, Long>?>(null)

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

    /** Columns on Home in the mode: bigger tiles. */
    const val COLUMNS = 4

    fun init(context: Context) {
        if (started) return
        started = true
        app = context.applicationContext
        val p = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        enabled = p.getBoolean("enabled", false)
        kind = RestrictedKind.of(p.getString("kind", null))
        allowed = p.getString("allowed", null)?.split('\n')?.filter { it.isNotEmpty() } ?: emptyList()
        allowedPackages = p.getStringSet("allowed_packages", null)?.toSet() ?: emptySet()
        sourcePlayers = p.getStringSet("source_players", null)?.toSet() ?: emptySet()
        blockOthers = p.getBoolean("block_others", true)
        rules = RestrictedRules(
            weekdayMinutes = p.getInt("weekday_minutes", 0),
            weekendMinutes = p.getInt("weekend_minutes", 0),
            startMinute = p.getInt("start_minute", KidsTime.DEFAULT_START),
            endMinute = p.getInt("end_minute", 0),
            breakEvery = p.getInt("break_every", 0),
            breakMinutes = p.getInt("break_minutes", KidsTime.BREAK_MINUTES),
        ).takeIf { it.valid } ?: RestrictedRules()
        usageDay = p.getString("usage_day", "") ?: ""
        usage = KidsUsage(
            usedMs = p.getLong("used_ms", 0),
            continuousMs = p.getLong("continuous_ms", 0),
            breakUntil = p.getLong("break_until", 0),
            allowUntil = p.getLong("allow_until", 0),
        )
        appLimits = parseIntMap(p.getString("app_limits", "") ?: "")
            .filterValues { it in 1..KidsTime.DAY }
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

    fun chooseEnabled(on: Boolean) {
        enabled = on
        // Turned on in setup: the parent is still there; the mode starts with "Start" or by itself.
        suspended = on
        if (!on) dueApp = null
        prefs().edit { putBoolean("enabled", on) }
    }

    fun chooseKind(k: RestrictedKind) {
        if (k != kind) dueApp = null
        kind = k
        prefs().edit { putString("kind", k.key) }
    }

    /** Whether [pkg] may be opened while the mode is active and not locked. */
    fun appAllowed(pkg: String): Boolean =
        kind == RestrictedKind.Kids || pkg in allowed || pkg in allowedPackages

    fun chooseAllowed(keys: List<String>) {
        allowed = keys
        prefs().edit { putString("allowed", keys.joinToString("\n")) }
    }

    fun toggleAllowed(key: String) = chooseAllowed(if (key in allowed) allowed - key else allowed + key)

    /** Sets one app's daily limit, replacing any allowance left under the old limit. */
    fun chooseAppLimit(pkg: String, minutes: Int) {
        rollDay(System.currentTimeMillis())
        val next = minutes.coerceIn(0, KidsTime.DAY)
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
        val clean = limits.mapValues { (_, m) -> m.coerceIn(0, KidsTime.DAY) }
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

    val hasAppLimits: Boolean get() = kind == RestrictedKind.Kids && appLimits.isNotEmpty()

    /** The packages behind the allowed tiles and every input's player; see [allowedPackages]. */
    fun notePackages(allowedPkgs: Set<String>, players: Set<String>) {
        if (allowedPkgs == allowedPackages && players == sourcePlayers) return
        allowedPackages = allowedPkgs
        sourcePlayers = players
        prefs().edit { putStringSet("allowed_packages", allowedPkgs); putStringSet("source_players", players) }
    }

    fun chooseBlockOthers(on: Boolean) {
        blockOthers = on
        prefs().edit { putBoolean("block_others", on) }
    }

    /**
     * New rules hold at once: time a parent allowed under the old ones ends with them. Kept, an
     * allowance until 21:00 left a window ending at 17:00, set from the phone at 19:20, doing
     * nothing (MiTV-MFTR0, 2026-11-02).
     */
    fun chooseRules(r: RestrictedRules) {
        if (r != rules) {
            if (usage.allowUntil > 0) saveUsage(usage.copy(allowUntil = 0))
            dueApp = null
        }
        rules = r
        prefs().edit {
            putInt("weekday_minutes", r.weekdayMinutes); putInt("weekend_minutes", r.weekendMinutes)
            putInt("start_minute", r.startMinute); putInt("end_minute", r.endMinute)
            putInt("break_every", r.breakEvery); putInt("break_minutes", r.breakMinutes)
        }
    }

    /** Into the mode, no PIN needed. */
    fun start() { suspended = false; dueApp = null }

    /**
     * Out of it for now, once the PIN was right. A break being taken ends with it, as with an
     * allowance: kept, it came back in full the moment the mode returned by itself (screensaver,
     * screen off), which a parent who had just let the child off could not tell (issue #1724).
     */
    fun suspend() {
        suspended = true
        dueApp = null
        if (usage.breakUntil > System.currentTimeMillis()) saveUsage(usage.copy(breakUntil = 0, continuousMs = 0))
    }

    /** The mode comes back by itself: Aerial's screensaver started or the screen went off. */
    fun rearm() { if (enabled && suspended) { suspended = false; dueApp = null } }

    /** Turned off for good, from ADB when the PIN is forgotten (ConfigReceiver kids_off). */
    fun turnOff() = chooseEnabled(false).also { suspended = false; dueApp = null }

    private fun dayOf(now: Long) = Instant.ofEpochMilli(now).atZone(ZoneId.systemDefault()).toLocalDate().toString()

    /**
     * A new day starts with nothing watched; a break or an allowance from yesterday is over. Only
     * a later day does: see [KidsTime.isNewDay].
     */
    private fun rollDay(now: Long) {
        val day = dayOf(now)
        if (day == usageDay) return
        if (!KidsTime.isNewDay(usageDay, day)) {
            if (!clockBehindNoted) DiagLog.i("kids: clock at $day, before $usageDay; the day's time is kept")
            clockBehindNoted = true
            return
        }
        usageDay = day
        appUsedMs = emptyMap()
        appAllowUntil = emptyMap()
        dueApp = null
        prefs().edit {
            putString("app_used_ms", "")
            putString("app_allow_until", "")
        }
        saveUsage(KidsUsage(allowUntil = usage.allowUntil.takeIf { it > now } ?: 0))
    }

    private fun saveAppUsed(map: Map<String, Long>) {
        appUsedMs = map
        prefs().edit { putString("app_used_ms", encodeLongMap(map)) }
    }

    private fun saveAppAllow(map: Map<String, Long>) {
        appAllowUntil = map
        prefs().edit { putString("app_allow_until", encodeLongMap(map)) }
    }

    fun saveUsage(u: KidsUsage) {
        usage = u
        prefs().edit {
            putString("usage_day", usageDay)
            putLong("used_ms", u.usedMs); putLong("continuous_ms", u.continuousMs)
            putLong("break_until", u.breakUntil); putLong("allow_until", u.allowUntil)
        }
    }

    /** [watchedMs] more of watching, or [idleMs] of not watching, at [now]. */
    fun count(watchedMs: Long, idleMs: Long, now: Long) {
        rollDay(now)
        val next = KidsTime.advance(rules, usage, watchedMs, idleMs, now)
        if (next != usage) saveUsage(next)
    }

    /** Adds [watchedMs] of watching to [pkg], when it has a daily limit in Kids mode. */
    fun countApp(pkg: String, watchedMs: Long, now: Long) {
        if (watchedMs <= 0 || kind != RestrictedKind.Kids) return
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
        if (!active || kind != RestrictedKind.Kids) return null
        rollDay(now)
        val minutes = appLimit(pkg)
        if (minutes <= 0) return null
        if (AppLimitsTime.locked(minutes, appUsed(pkg), appAllowUntil(pkg), usage.allowUntil, now)) {
            return KidsLock.AppLimit(pkg)
        }
        return null
    }

    /** Marks [pkg] as the app that just reached its limit (shown on Home). */
    fun noteAppDue(pkg: String) {
        if (active && kind == RestrictedKind.Kids && appLockNow(pkg) != null) dueApp = pkg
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
        if (!active || kind != RestrictedKind.Kids) return null
        rollDay(now)
        return AppLimitsTime.untilLockMs(appLimit(pkg), appUsed(pkg), appAllowUntil(pkg), usage.allowUntil, now)
    }

    /**
     * A parent gives the whole TV more time. With [app] set only that app's own allowance grows,
     * for example when the parent taps "15 more minutes" on an app that just ran out.
     */
    fun allow(minutes: Int?, app: String? = null) {
        val now = System.currentTimeMillis()
        rollDay(now)
        if (app != null) {
            allowApp(app, minutes)
            return
        }
        val until = if (minutes == null) {
            endOfDay(now)
        } else maxOf(now, usage.allowUntil) + minutes * 60_000L
        // A break being taken is over too; the watching starts counting toward the next one again.
        saveUsage(usage.copy(allowUntil = until, breakUntil = 0, continuousMs = 0))
        lock = null
        dueApp = null
    }

    private fun endOfDay(now: Long): Long =
        Instant.ofEpochMilli(now).atZone(ZoneId.systemDefault()).toLocalDate().plusDays(1)
            .atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()

    fun lockNow(now: Long = System.currentTimeMillis()): KidsLock? {
        if (!active) return null
        rollDay(now)
        return KidsTime.lock(rules, usage, now)
    }

    fun untilLockMs(now: Long = System.currentTimeMillis(), foreground: String? = null): Long? {
        if (!active) return null
        val global = KidsTime.untilLockMs(rules, usage, now)
        val app = if (kind == RestrictedKind.Kids && foreground != null) untilAppLockMs(foreground, now) else null
        return listOfNotNull(global, app).minOrNull()
    }

    /** The day's limit, in minutes; 0 for none. */
    fun limitToday(now: Long = System.currentTimeMillis()): Int =
        KidsTime.limitMinutes(rules, Instant.ofEpochMilli(now).atZone(ZoneId.systemDefault()).toLocalDate())
}
