package app.orchard.tv.guard

import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.widget.Toast
import androidx.core.content.getSystemService
import app.orchard.tv.MainActivity
import app.orchard.tv.R
import app.orchard.tv.dream.AerialDream
import app.orchard.tv.settings.AerialSettings
import app.orchard.tv.settings.KidsLock
import app.orchard.tv.settings.Restricted
import app.orchard.tv.system.DeviceProfile
import app.orchard.tv.system.DiagLog
import app.orchard.tv.system.SystemProbe

/**
 * Children's app limits while the TV is on, wherever it is (Restricted): counts the time spent in
 * each limited app (not on Aerial's Home or its screensaver), warns 5 and 1 minutes before it is
 * due, and brings Aerial back over that app once its daily limit is reached. Home Guard keeps a
 * limited app away as soon as it opens again; without it, where usage stats may be read, the app
 * in front is looked at every few seconds instead.
 *
 * Runs in Aerial's process on the main thread, started by Home and by Home Guard, whichever comes first.
 */
object KidsWatch {
    private const val TICK_MS = 10_000L

    /** Without Home Guard, how often usage stats are read for an app to keep away. */
    private const val USAGE_TICK_MS = 2_000L

    /** As long after a boot as Home Guard's boot window (HomeGuardService.BOOT_WINDOW_MS). */
    private const val BOOT_STOCK_HOLD_MS = 3 * 60 * 1000L

    private val handler = Handler(Looper.getMainLooper())
    private var app: Context? = null
    private var ticking = false
    private var lastTickAt = 0L
    private var idleSince: Long? = null
    private var oldLock: KidsLock? = null

    /** The last warning's step (5 or 1 minutes), so each is said once; 0 when none is due. */
    private var warnedStep = 0
    private var broughtBackAt = Long.MIN_VALUE / 2
    private var lastWarnedPkg: String? = null

    /** The foreground package reported by Home Guard or usage stats, while the TV is on. */
    @Volatile var foreground: String? = null
        private set
    private var foregroundAt = 0L
    private var lastCountedFront: String? = null

    fun noteForeground(pkg: String?) {
        if (foreground == pkg) return
        foreground = pkg
        foregroundAt = SystemClock.elapsedRealtime()
        if (app != null) handler.post { tick() }
    }

    /** Aerial's Home is resumed (MainActivity): time there is not counted. */
    var homeInFront = false
        set(value) {
            field = value
            if (value) {
                foreground = null
                lastCountedFront = null
            }
            // Out to an app or back: look now rather than up to a tick later.
            if (app != null) handler.post { tick() }
        }

    private val loop = Runnable { tickAndPlan() }

    fun start(context: Context) {
        if (app == null) {
            app = context.applicationContext
            AerialSettings.init(context)
            Restricted.init(context)
        }
        poke()
    }

    /** The app limits changed: look again now, and keep looking while any limit is set. */
    fun poke() {
        if (app == null) return
        handler.removeCallbacks(loop)
        handler.post(loop)
    }

    private fun tickAndPlan() {
        tick()
        if (!Restricted.active) {
            ticking = false
            return
        }
        ticking = true
        handler.removeCallbacks(loop)
        handler.postDelayed(
            loop,
            if (Restricted.breakUntil > System.currentTimeMillis() || watchesUsage() || !homeInFront) USAGE_TICK_MS else TICK_MS,
        )
    }

    private fun tick() {
        val ctx = app ?: return
        val now = System.currentTimeMillis()
        val at = SystemClock.elapsedRealtime()
        val previousTickAt = lastTickAt
        val since = if (previousTickAt == 0L) 0L else (at - previousTickAt).coerceAtLeast(0L)
        lastTickAt = at
        if (!Restricted.active) {
            idleSince = null
            lastCountedFront = null
            Restricted.lock = null
        }
        val interactive = ctx.getSystemService<PowerManager>()?.isInteractive != false
        val watching = Restricted.active && interactive && !homeInFront && !AerialDream.showing
        val front = if (watching) foreground else null
        if (front != null && front != foreground) {
            foreground = front
            foregroundAt = at
        }
        val watchingLimited = watching && front != null && front != ctx.packageName && Restricted.isLimited(front)
        if (watchingLimited) {
            idleSince = null
            // A gap longer than two ticks is the process held up (standby), not watching.
            val watched = since.coerceAtMost(2 * TICK_MS)
            // A switch partway through the gap belongs mostly to the app that was in front.
            val before = (foregroundAt - previousTickAt).coerceIn(0, watched)
            val previous = lastCountedFront
            val pkg = front ?: ""
            if (previous != null && previous != pkg && before > 0 && Restricted.isLimited(previous)) {
                Restricted.countWatch(previous, before, now)
            }
            val currentMs = if (previous != null && previous != pkg && before > 0) watched - before else watched
            if (pkg.isNotEmpty()) restrictedCount(pkg, currentMs, now)
            lastCountedFront = pkg
        } else {
            lastCountedFront = null
            if (Restricted.active) {
                val idleFrom = idleSince
                if (idleFrom == null) idleSince = at else Restricted.countIdle((at - idleFrom).coerceAtLeast(0L), now)
            } else {
                idleSince = null
            }
        }

        val lock = when {
            Restricted.breakLock(now) != null -> Restricted.refreshLock(now = now)
            front != null -> Restricted.lockNow(front, now)
            else -> Restricted.refreshLock(now = now)
        }
        if (lock != oldLock) DiagLog.i("kids: lock ${lockName(lock)}")
        oldLock = lock
        if (lock is KidsLock.AppLimit) Restricted.noteAppDue(lock.pkg)
        if (watching && lock != null && front != null) {
            if (interactive) bringBack(ctx, "${appLabel(ctx, front)} locked (${lockName(lock)})")
        }

        if (watching) warnIfDue(ctx, now, front)
        if (watching && watchesUsage()) keepAwayByUsage(ctx)
    }

    private fun restrictedCount(pkg: String, watched: Long, now: Long) {
        if (watched <= 0) return
        val before = Restricted.appUsed(pkg)
        Restricted.countWatch(pkg, watched, now)
        val limit = Restricted.appLimit(pkg)
        if (limit > 0 && before < limit * 60_000L && Restricted.appUsed(pkg) >= limit * 60_000L) {
            Restricted.noteAppDue(pkg)
        }
    }

    private fun lockName(lock: KidsLock?): String = when (lock) {
        is KidsLock.Break -> "break until ${lock.untilMs}"
        is KidsLock.AppLimit -> "app ${lock.pkg}"
        null -> "none"
    }

    private fun warnIfDue(ctx: Context, now: Long, front: String?) {
        if (front == null || front == ctx.packageName) return
        if (!Restricted.isLimited(front)) return
        if (Restricted.lockNow(front, now) != null) {
            warnedStep = 0
            lastWarnedPkg = front
            return
        }
        val appUntil = Restricted.untilAppLockMs(front, now)
        val breakLeft = Restricted.untilSessionMs(front, now)?.takeIf { Restricted.appAllowUntil(front) <= now }
        val until = listOfNotNull(appUntil, breakLeft).minOrNull()
        val step = when {
            until == null || until > 5 * 60_000L -> 0
            until > 60_000L -> 5
            else -> 1
        }
        if (step != 0 && (warnedStep == 0 || step < warnedStep || lastWarnedPkg != front)) {
            val minutes = ((until!! + 59_999L) / 60_000L).toInt().coerceAtLeast(1)
            val isBreak = breakLeft != null && breakLeft == until
            val text = if (isBreak) ctx.getString(R.string.kids_warn_break, minutes)
            else ctx.getString(R.string.kids_warn_app, appLabel(ctx, front), minutes)
            warn(ctx, text)
        }
        warnedStep = step
        lastWarnedPkg = front
    }

    private fun appLabel(ctx: Context, pkg: String): String =
        runCatching { ctx.packageManager.getApplicationLabel(ctx.packageManager.getApplicationInfo(pkg, 0)).toString() }.getOrDefault(pkg)

    private fun warn(ctx: Context, text: String) {
        DiagLog.i("kids: warning \"$text\"")
        when {
            homeInFront -> Restricted.warning = text to SystemClock.uptimeMillis()
            HomeGuardService.showBanner(text) -> Unit
            else -> runCatching { Toast.makeText(ctx, text, Toast.LENGTH_LONG).show() }
        }
    }

    private fun bringBack(ctx: Context, why: String) {
        val now = SystemClock.uptimeMillis()
        if (now - broughtBackAt < 3_000) return
        broughtBackAt = now
        DiagLog.i("kids: bringing Aerial back, $why")
        if (HomeGuardService.bringAerialBack()) return
        runCatching { ctx.startActivity(MainActivity.bringBackIntent(ctx)) }
            .onFailure { DiagLog.i("kids: could not bring Aerial back: $it") }
    }

    private val usageWorker by lazy { java.util.concurrent.Executors.newSingleThreadExecutor { Thread(it, "AerialKidsUsage").apply { isDaemon = true } } }
    private val usageQueryInFlight = java.util.concurrent.atomic.AtomicBoolean(false)

    /** Whether [pkg] must be kept away: a running break blocks every app, then daily limits do. */
    fun keepsAway(ctx: Context, pkg: String): Boolean {
        if (!Restricted.active || pkg == ctx.packageName) return false
        if (pkg == keyboard(ctx)) return false
        if (bootStockHold(ctx, pkg)) return false
        if (SystemProbe.isSettingsApp(ctx, pkg) && AerialSettings.pinSet) return false
        if (Restricted.breakLock() != null) {
            if (pkg in INPUT_SWITCHERS || SystemProbe.isSettingsApp(ctx, pkg)) return false
            return true
        }
        return Restricted.appLimitLock(pkg) != null
    }

    private val INPUT_SWITCHERS = setOf("com.tianci.tv")

    /**
     * The stock launcher in the first minutes after a boot on a TV whose profile leaves it on screen
     * then (bootStockMs): Home Guard holds back for it, and this mode must too. MiTV4-ANSM0 (Android
     * 6.0.1) with bootStockMs 35000: the mode took PatchWall away 1.5 s before the guard's hold
     * began, PatchWall never finished its start, and the Mi Home services it enables stayed disabled,
     * so the TV showed offline in the Mi Home app (issue #2028, the reporter's logcat).
     */
    private fun bootStockHold(ctx: Context, pkg: String): Boolean {
        if (SystemClock.elapsedRealtime() > BOOT_STOCK_HOLD_MS) return false
        if (runCatching { DeviceProfile.current(ctx).bootStockMs }.getOrDefault(0) <= 0) return false
        return runCatching {
            ctx.packageManager.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME), 0)
                .any { it.activityInfo.packageName == pkg }
        }.getOrDefault(false)
    }

    private fun keyboard(ctx: Context): String? =
        runCatching { Settings.Secure.getString(ctx.contentResolver, Settings.Secure.DEFAULT_INPUT_METHOD) }.getOrNull()
            ?.substringBefore('/')

    /** Home Guard said it kept [pkg] away: Home names it. */
    fun noteKeptAway(ctx: Context, pkg: String) {
        DiagLog.i("kids: kept $pkg away")
        if (Restricted.breakLock() == null) Restricted.noteAppDue(pkg)
    }

    /** Without Home Guard, usage stats say what is in front. */
    private fun watchesUsage(): Boolean =
        Restricted.active && !HomeGuardService.isRunning &&
            !homeInFront && app?.let { HomeGuardService.usageStatsAllowed(it) } == true

    private fun keepAwayByUsage(ctx: Context) {
        if (!usageQueryInFlight.compareAndSet(false, true)) return
        val appCtx = ctx.applicationContext
        usageWorker.execute {
            val front = try {
                frontByUsage(appCtx)
            } finally {
                usageQueryInFlight.set(false)
            }
            if (front != null) {
                handler.post {
                    if (!watchesUsage()) return@post
                    if (!homeInFront) {
                        noteForeground(front)
                        return@post
                    }
                    if (!keepsAway(appCtx, front)) return@post
                    noteKeptAway(appCtx, front)
                    bringBack(appCtx, "$front in front (usage stats)")
                }
            }
        }
    }

    private fun frontByUsage(ctx: Context): String? = runCatching {
        if (Build.VERSION.SDK_INT < 22) return null
        val now = System.currentTimeMillis()
        val usm = ctx.getSystemService<UsageStatsManager>() ?: return null
        val events = UsageFront.queryEvents(usm, now - 60_000L, now) ?: return null
        val maxAt = System.currentTimeMillis() + UsageFront.FUTURE_SLACK_MS
        val e = UsageEvents.Event()
        var last: String? = null
        var lastAt = Long.MIN_VALUE
        while (events.hasNextEvent()) {
            events.getNextEvent(e)
            @Suppress("DEPRECATION")
            if (e.eventType == UsageEvents.Event.MOVE_TO_FOREGROUND && e.timeStamp <= maxAt && e.timeStamp >= lastAt) {
                last = e.packageName
                lastAt = e.timeStamp
            }
        }
        last
    }.getOrNull()

    /** What the lock says, for the diagnostics. */
    fun diagnosticState(): String {
        val r = Restricted
        if (!r.active) return "Kids mode off"
        return "Kids mode active appLimits=${r.appLimits.size} due=${r.dueApp ?: "none"} " +
            "sessions=${r.appSessions.size} sessionMs=${r.appSessionMs.values.sum() / 60_000} min " +
            "breakUntil=${r.breakUntil} ticking=$ticking"
    }
}
