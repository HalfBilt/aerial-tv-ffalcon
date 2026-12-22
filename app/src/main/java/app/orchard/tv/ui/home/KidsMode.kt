package app.orchard.tv.ui.home

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.net.toUri
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import app.orchard.tv.R
import app.orchard.tv.apps.AppEntry
import app.orchard.tv.guard.KidsWatch
import app.orchard.tv.settings.KidsLock
import app.orchard.tv.settings.Restricted
import app.orchard.tv.ui.components.FilmSlot
import app.orchard.tv.ui.components.Pressable
import app.orchard.tv.ui.components.consumeTaps
import app.orchard.tv.ui.components.liquidGlass
import app.orchard.tv.ui.components.smoothBackground
import app.orchard.tv.ui.theme.Glyph
import app.orchard.tv.ui.theme.GlyphIcon
import app.orchard.tv.ui.theme.LocalReducedMotion
import app.orchard.tv.ui.theme.Motion
import app.orchard.tv.ui.theme.Palette
import app.orchard.tv.ui.theme.Type
import app.orchard.tv.wallpaper.EyeCareVideos
import app.orchard.tv.wallpaper.ScreensaverVideo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/** "1 h 30 min", "45 min", in the interface's language. */
@Composable
fun durationText(ms: Long): String {
    val minutes = ((ms + 30_000L) / 60_000L).toInt().coerceAtLeast(0)
    val h = minutes / 60
    val m = minutes % 60
    return when {
        h == 0 -> stringResource(R.string.kids_m, m)
        m == 0 -> stringResource(R.string.kids_h, h)
        else -> stringResource(R.string.kids_hm, h, m)
    }
}

/**
 * Children's app limits, reached from Personalize behind the PIN. The normal Home is untouched;
 * this page chooses the global break rule and a daily limit for individual apps.
 */
@Composable
fun KidsSetupSheet(visible: Boolean, candidates: List<AppEntry>, onDismiss: () -> Unit) {
    val limitable = remember(candidates) { candidates.filter { it.source == null && it.folder == null } }
    val limits = Restricted.appLimits
    val continuous = Restricted.continuousMinutes
    val pause = Restricted.breakMinutes
    val limitedCount = limitable.count { app -> (limits[app.appPackage ?: app.packageName] ?: 0) > 0 }
    val first = remember { FocusRequester() }
    LaunchedEffect(visible, limitable.size) {
        if (!visible || limitable.isEmpty()) return@LaunchedEffect
        withFrameNanos { }
        runCatching { first.requestFocus() }
    }
    BackHandler(enabled = visible, onBack = onDismiss)
    AnimatedVisibility(
        visible = visible,
        enter = fadeIn(tween(200, easing = Motion.EaseOut)) + scaleIn(tween(300, easing = Motion.Drawer), initialScale = 0.94f),
        exit = fadeOut(tween(150, easing = Motion.EaseOut)) + scaleOut(tween(150, easing = Motion.EaseOut), targetScale = 0.97f),
        modifier = Modifier.fillMaxSize(),
    ) {
        Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.45f)), contentAlignment = Alignment.Center) {
            Column(
                Modifier
                    .width(912.dp)
                    .height(500.dp)
                    .consumeTaps()
                    .liquidGlass(28.dp)
                    .padding(horizontal = 28.dp, vertical = 22.dp),
            ) {
                SetupHeader(limitedCount)
                Spacer(Modifier.height(10.dp))
                BreakRules(continuous, pause)
                Spacer(Modifier.height(10.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    BasicText(stringResource(R.string.kids_app_limits), style = Type.Headline, modifier = Modifier.weight(1f))
                    if (limitable.isEmpty()) {
                        BasicText(stringResource(R.string.kids_loading), style = Type.Caption.copy(color = Palette.Orange))
                    }
                }
                Spacer(Modifier.height(8.dp))
                AppLimitGrid(limitable, limits, first, Modifier.weight(1f).fillMaxWidth())
                Spacer(Modifier.height(8.dp))
                BasicText(
                    stringResource(R.string.kids_setup_footer),
                    style = Type.Caption.copy(color = Palette.TertiaryLabel),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun BreakRules(continuous: Int, pause: Int) {
    Column(
        Modifier.fillMaxWidth().smoothBackground(Color.White.copy(alpha = 0.05f), 14.dp)
            .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            BasicText(stringResource(R.string.kids_continuous_limit), style = Type.Headline, modifier = Modifier.weight(1f))
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                listOf(15, 30, 45, 60, 90).forEach { m ->
                    SmallChip(stringResource(R.string.kids_continuous_value, m), continuous == m) {
                        Restricted.chooseContinuousMinutes(m); KidsWatch.poke()
                    }
                }
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            BasicText(stringResource(R.string.kids_break), style = Type.Headline, modifier = Modifier.weight(1f))
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                listOf(5, 10, 15, 20).forEach { m ->
                    SmallChip(stringResource(R.string.kids_break_minutes, m), pause == m) {
                        Restricted.chooseBreakMinutes(m); KidsWatch.poke()
                    }
                }
            }
        }
    }
}

@Composable
private fun SmallChip(label: String, on: Boolean, focusRequester: FocusRequester? = null, onClick: () -> Unit) {
    Pressable(onClick = onClick, focusRequester = focusRequester, focusedScale = 1.04f) { state ->
        val bg by animateColorAsState(
            when {
                state.focused -> Palette.Focus
                on -> Palette.FillStrong
                else -> Palette.Fill
            },
            tween(140, easing = Motion.EaseOut), label = "kids-chip",
        )
        val fg = if (state.focused) Palette.OnFocus else Palette.Label
        Row(
            Modifier.clip(RoundedCornerShape(50)).drawBehind { drawRect(bg) }.height(30.dp).padding(horizontal = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            if (on) GlyphIcon(Glyph.Check, fg, 11.dp)
            BasicText(label, style = Type.Caption.copy(color = fg), maxLines = 1)
        }
    }
}

@Composable
private fun SetupHeader(limited: Int) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(
            Modifier.size(46.dp).clip(CircleShape).background(Palette.Orange.copy(alpha = 0.16f)),
            contentAlignment = Alignment.Center,
        ) {
            GlyphIcon(Glyph.Kids, Palette.Orange, 24.dp)
        }
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            BasicText(stringResource(R.string.kids_title), style = Type.LargeTitle)
            BasicText(
                stringResource(R.string.kids_setup_subtitle),
                style = Type.Callout,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(top = 2.dp),
            )
        }
        if (limited > 0) {
            Box(
                Modifier
                    .clip(RoundedCornerShape(50))
                    .background(Palette.Orange.copy(alpha = 0.16f))
                    .padding(horizontal = 14.dp, vertical = 8.dp),
            ) {
                BasicText(
                    stringResource(R.string.kids_setup_count, limited),
                    style = Type.Caption.copy(color = Palette.Orange),
                )
            }
        }
    }
}

@Composable
private fun AppLimitGrid(candidates: List<AppEntry>, limits: Map<String, Int>, first: FocusRequester, modifier: Modifier) {
    Column(modifier.verticalScroll(rememberScrollState()).padding(horizontal = 7.dp, vertical = 4.dp)) {
        candidates.chunked(5).forEachIndexed { rowIndex, row ->
            Row(
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                modifier = Modifier.fillMaxWidth().padding(bottom = 14.dp),
            ) {
                row.forEachIndexed { columnIndex, app ->
                    val pkg = app.appPackage ?: app.packageName
                    AppLimitCell(
                        app = app,
                        minutes = limits[pkg] ?: 0,
                        focusRequester = first.takeIf { rowIndex == 0 && columnIndex == 0 },
                        modifier = Modifier.weight(1f),
                    )
                }
                repeat(5 - row.size) { Spacer(Modifier.weight(1f)) }
            }
        }
    }
}

@Composable
private fun AppLimitCell(
    app: AppEntry,
    minutes: Int,
    focusRequester: FocusRequester?,
    modifier: Modifier,
) {
    val pkg = app.appPackage ?: app.packageName
    val limitText = if (minutes > 0) stringResource(R.string.kids_app_limit_badge, minutes) else stringResource(R.string.kids_no_limit)
    Pressable(
        onClick = { Restricted.cycleAppLimit(pkg); KidsWatch.poke() },
        focusRequester = focusRequester,
        focusedScale = 1.06f,
        modifier = modifier,
        label = stringResource(R.string.kids_app_limits_cell, app.label, limitText),
    ) { state ->
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            MiniTile(app, state.focused, Modifier.fillMaxWidth().aspectRatio(16f / 9f))
            Spacer(Modifier.height(6.dp))
            BasicText(
                app.label,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                style = Type.Caption.copy(
                    color = if (state.focused) Palette.Label else Palette.SecondaryLabel,
                    textAlign = TextAlign.Center,
                ),
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer(Modifier.height(2.dp))
            BasicText(
                limitText,
                maxLines = 1,
                style = Type.Caption.copy(
                    color = when {
                        minutes > 0 -> Palette.Orange
                        state.focused -> Palette.Label
                        else -> Palette.TertiaryLabel
                    }
                ),
            )
        }
    }
}

/**
 * Over Home when a limited app has used its daily time or a continuous watching stretch needs a
 * break. A running break shows the eye-care screen; a daily limit offers the PIN for more time.
 */
@Composable
fun KidsLockScreen(lock: KidsLock?, pinOpen: Boolean, onParent: (onRight: () -> Unit) -> Unit) {
    var shown by remember { mutableStateOf(lock) }
    if (lock != null) shown = lock
    var granting by remember(lock != null) { mutableStateOf(false) }
    val context = LocalContext.current
    BackHandler(enabled = lock != null && !pinOpen) {}
    AnimatedVisibility(
        visible = lock != null,
        enter = fadeIn(tween(300, easing = Motion.EaseOut)),
        exit = fadeOut(tween(220, easing = Motion.EaseOut)),
        modifier = Modifier.fillMaxSize(),
    ) {
        val current = shown ?: return@AnimatedVisibility
        val first = remember { FocusRequester() }
        LaunchedEffect(granting, pinOpen, current) {
            if (pinOpen) return@LaunchedEffect
            withFrameNanos { }
            runCatching { first.requestFocus() }
        }
        if (current is KidsLock.Break) {
            KidsBreakScreen(
                untilMs = current.untilMs,
                pinOpen = pinOpen,
                first = first,
                onParentClick = { onParent { Restricted.endBreak(); KidsWatch.poke() } },
            )
        } else if (current is KidsLock.AppLimit) {
            AppLimitLockScreen(
                current = current,
                context = context,
                granting = granting,
                first = first,
                onParentClick = { onParent { granting = true } },
                onGrant = { minutes ->
                    Restricted.allow(minutes, current.pkg)
                    Restricted.clearAppDue()
                    KidsWatch.poke()
                },
            )
        }
    }
}

@Composable
private fun AppLimitLockScreen(
    current: KidsLock.AppLimit,
    context: android.content.Context,
    granting: Boolean,
    first: FocusRequester,
    onParentClick: () -> Unit,
    onGrant: (Int?) -> Unit,
) {
    // Dark enough that the tiles under it do not read through the buttons.
    Box(Modifier.fillMaxSize().consumeTaps().background(Color.Black.copy(alpha = 0.86f)), contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.widthIn(max = 620.dp)) {
            GlyphIcon(Glyph.Moon, Palette.Label, 44.dp)
            Spacer(Modifier.height(18.dp))
            val label = runCatching {
                context.packageManager.getApplicationLabel(
                    context.packageManager.getApplicationInfo(current.pkg, 0),
                ).toString()
            }.getOrDefault(current.pkg)
            BasicText(stringResource(R.string.kids_lock_app, label), style = Type.LargeTitle.copy(textAlign = TextAlign.Center))
            Spacer(Modifier.height(8.dp))
            BasicText(
                stringResource(R.string.kids_lock_app_sub, durationText(Restricted.appUsed(current.pkg))),
                style = Type.Body.copy(color = Palette.SecondaryLabel, textAlign = TextAlign.Center),
            )
            Spacer(Modifier.height(30.dp))
            if (!granting) {
                WideButton(stringResource(R.string.kids_parent), Glyph.Shield, focusRequester = first, onClick = onParentClick)
                Spacer(Modifier.height(10.dp))
                WideButton(stringResource(R.string.kids_app_back_home), null) { Restricted.clearAppDue() }
            } else {
                BasicText(stringResource(R.string.kids_grant_title), style = Type.Headline)
                Spacer(Modifier.height(12.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    WideButton(stringResource(R.string.kids_grant, 15), null, focusRequester = first) { onGrant(15) }
                    WideButton(stringResource(R.string.kids_grant, 30), null) { onGrant(30) }
                    WideButton(stringResource(R.string.kids_grant, 60), null) { onGrant(60) }
                    WideButton(stringResource(R.string.kids_grant_day), null) { onGrant(null) }
                }
                Spacer(Modifier.height(10.dp))
                WideButton(stringResource(R.string.kids_app_back_home), null) { Restricted.clearAppDue() }
            }
        }
    }
}

private val EYE_STEPS = listOf(
    R.string.kids_break_step_blink,
    R.string.kids_break_step_far,
    R.string.kids_break_step_roll,
    R.string.kids_break_step_posture,
)

/**
 * Full-screen break: a local eye-care video when one was uploaded, else the built-in animation.
 * The countdown is authoritative; when it reaches zero KidsWatch refreshes the lock and this
 * screen closes by itself. The parental PIN can end the break early.
 */
@Composable
private fun KidsBreakScreen(
    untilMs: Long,
    pinOpen: Boolean,
    first: FocusRequester,
    onParentClick: () -> Unit,
) {
    val context = LocalContext.current
    val videos by produceState<List<ScreensaverVideo>?>(null) {
        value = withContext(Dispatchers.IO) { EyeCareVideos.all(context) }
    }
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(untilMs) {
        while (true) {
            now = System.currentTimeMillis()
            if (now >= untilMs) KidsWatch.poke()
            delay(500)
        }
    }
    val left = ((untilMs - now) / 1000L).coerceAtLeast(0L)
    val countdown = "%d:%02d".format(left / 60, left % 60)
    var step by remember { mutableIntStateOf(0) }
    var blink by remember { mutableStateOf(false) }
    val reduced = LocalReducedMotion.current
    LaunchedEffect(Unit) {
        if (reduced) return@LaunchedEffect
        var tick = 0
        while (true) {
            step = (tick / 12) % EYE_STEPS.size
            blink = tick % 12 in setOf(5, 6)
            delay(500)
            tick++
        }
    }
    Box(Modifier.fillMaxSize().consumeTaps().background(Color(0xFF07131F))) {
        val list = videos.orEmpty()
        var videoFailed by remember(list.map { it.id }) { mutableStateOf(false) }
        if (list.isNotEmpty() && !videoFailed) {
            EyeCareFilm(list, Modifier.fillMaxSize()) { videoFailed = true }
            Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.48f)))
        } else {
            if (list.isNotEmpty()) Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.48f)))
            EyeCareAnimation(step, blink, Modifier.fillMaxSize())
        }
        Column(
            Modifier.fillMaxSize().padding(horizontal = 40.dp, vertical = 28.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Box(contentAlignment = Alignment.Center) {
                    Canvas(Modifier.size(84.dp)) {
                        drawArc(
                            color = Palette.Orange,
                            startAngle = -90f,
                            sweepAngle = 360f * (left.toFloat() / (Restricted.breakMinutes * 60f).coerceAtLeast(1f)).coerceIn(0f, 1f),
                            useCenter = false,
                            style = Stroke(width = 5.dp.toPx()),
                        )
                    }
                    BasicText(countdown, style = Type.Title.copy(textAlign = TextAlign.Center))
                }
                Spacer(Modifier.width(16.dp))
                Column(Modifier.weight(1f)) {
                    BasicText(stringResource(R.string.kids_lock_break), style = Type.LargeTitle)
                    BasicText(
                        stringResource(R.string.kids_lock_break_sub, countdown),
                        style = Type.Callout,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            Spacer(Modifier.weight(1f))
            if (list.isEmpty() || videoFailed) {
                BasicText(
                    stringResource(EYE_STEPS[step]),
                    style = Type.Title.copy(textAlign = TextAlign.Center),
                )
                Spacer(Modifier.height(8.dp))
                BasicText(
                    stringResource(R.string.kids_break_eye_title),
                    style = Type.Callout.copy(textAlign = TextAlign.Center),
                )
            }
            Spacer(Modifier.weight(1f))
            if (!pinOpen) {
                WideButton(stringResource(R.string.kids_break_parent_end), Glyph.Shield, focusRequester = first, onClick = onParentClick)
            }
        }
    }
}

@Composable
private fun EyeCareAnimation(step: Int, blink: Boolean, modifier: Modifier = Modifier) {
    Box(modifier.padding(top = 72.dp, bottom = 54.dp), contentAlignment = Alignment.Center) {
        Canvas(Modifier.size(240.dp)) {
            val w = size.width
            val h = size.height
            val cx = w / 2f
            val cy = h / 2f
            // Soft orbit ring and the eye outline.
            drawCircle(Palette.Orange.copy(alpha = 0.12f), radius = w * 0.46f)
            drawArc(
                color = Palette.Orange.copy(alpha = 0.45f),
                startAngle = 200f + step * 38f,
                sweepAngle = 230f,
                useCenter = false,
                topLeft = Offset(w * 0.04f, h * 0.04f),
                size = Size(w * 0.92f, h * 0.92f),
                style = Stroke(width = 4.dp.toPx()),
            )
            val blinkScale = if (blink) 0.12f else 1f
            val lookX = when (step) {
                1 -> w * 0.06f
                2 -> w * 0.04f
                else -> 0f
            }
            val lookY = when (step) {
                2 -> -h * 0.04f
                else -> 0f
            }
            drawOval(
                color = Palette.Label.copy(alpha = 0.92f),
                topLeft = Offset(w * 0.18f, cy - h * 0.16f * blinkScale),
                size = Size(w * 0.64f, h * 0.32f * blinkScale),
                style = Stroke(width = 8.dp.toPx()),
            )
            if (!blink) {
                drawCircle(
                    color = Palette.Orange,
                    radius = w * 0.11f,
                    center = Offset(cx + lookX, cy + lookY),
                )
                drawCircle(
                    color = Color(0xFF07131F),
                    radius = w * 0.052f,
                    center = Offset(cx + lookX, cy + lookY),
                )
                drawCircle(
                    color = Palette.Label,
                    radius = w * 0.018f,
                    center = Offset(cx + lookX - w * 0.025f, cy + lookY - w * 0.025f),
                )
            }
            // Four small dots show the current eye-care step.
            for (i in EYE_STEPS.indices) {
                drawCircle(
                    color = if (i == step) Palette.Orange else Palette.Label.copy(alpha = 0.28f),
                    radius = 5.dp.toPx(),
                    center = Offset(cx + (i - 1.5f) * 22.dp.toPx(), h * 0.9f),
                )
            }
        }
    }
}

@androidx.annotation.OptIn(UnstableApi::class)
@Composable
private fun EyeCareFilm(
    videos: List<ScreensaverVideo>,
    modifier: Modifier = Modifier,
    onUnavailable: () -> Unit,
) {
    val context = LocalContext.current
    val ids = videos.map { it.id }
    val player = remember(ids) {
        LiveFilm.onHome?.letDecoderGo()
        ExoPlayer.Builder(context).setLoadControl(
            DefaultLoadControl.Builder().setTargetBufferBytes(12 * 1024 * 1024)
                .setBufferDurationsMs(5_000, 15_000, 500, 1_000).build(),
        ).build().apply {
            volume = 0f
            trackSelectionParameters = trackSelectionParameters.buildUpon()
                .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, true).build()
            repeatMode = Player.REPEAT_MODE_ALL
            videoScalingMode = C.VIDEO_SCALING_MODE_SCALE_TO_FIT
        }
    }
    DisposableEffect(player) {
        val listener = object : Player.Listener {
            override fun onPlayerError(error: androidx.media3.common.PlaybackException) {
                onUnavailable()
            }
        }
        player.addListener(listener)
        onDispose {
            player.removeListener(listener)
            player.release()
        }
    }
    LaunchedEffect(ids) {
        player.setMediaItems(
            videos.map { MediaItem.Builder().setUri(it.file.toUri()).setMediaId(it.id).build() },
        )
        player.prepare()
        player.playWhenReady = true
    }
    AndroidView(
        modifier = modifier,
        factory = { ctx -> FilmSlot(ctx).also { player.setVideoSurfaceView(it.surface) } },
        onRelease = { player.clearVideoSurfaceView(it.surface) },
    )
}

@Composable
private fun WideButton(
    label: String,
    glyph: Glyph?,
    focusRequester: FocusRequester? = null,
    onClick: () -> Unit,
) {
    Pressable(onClick = onClick, focusRequester = focusRequester, focusedScale = 1.05f) { state ->
        val bg by animateColorAsState(
            if (state.focused) Palette.Focus else Palette.FillStrong,
            tween(140, easing = Motion.EaseOut),
            label = "kids-button",
        )
        val fg = if (state.focused) Palette.OnFocus else Palette.Label
        Row(
            Modifier.smoothBackground({ bg }, 14.dp).height(48.dp).padding(horizontal = 22.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            if (glyph != null) GlyphIcon(glyph, fg, 18.dp)
            BasicText(label, style = Type.Headline.copy(color = fg), maxLines = 1)
        }
    }
}

/** Control Center's line about the app limits: how many are set, or that none are. */
@Composable
fun kidsTimeLine(): String? {
    if (!Restricted.hasAppLimits) return stringResource(R.string.cc_kids_no_limits)
    val now = System.currentTimeMillis()
    val allowed = Restricted.appLimits.keys
        .filter { Restricted.appLimitLock(it, now) == null && Restricted.untilAppLockMs(it, now) != null }
        .mapNotNull { pkg -> Restricted.untilAppLockMs(pkg, now) }
        .minOrNull()
    return if (allowed != null) stringResource(R.string.cc_kids_next_lock, Restricted.appLimits.size, durationText(allowed))
    else stringResource(R.string.cc_kids_apps_limited, Restricted.appLimits.size)
}
