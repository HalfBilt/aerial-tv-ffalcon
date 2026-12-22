package app.orchard.tv.ui.home

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.orchard.tv.R
import app.orchard.tv.apps.AppEntry
import app.orchard.tv.guard.KidsWatch
import app.orchard.tv.settings.KidsLock
import app.orchard.tv.settings.Restricted
import app.orchard.tv.ui.components.Pressable
import app.orchard.tv.ui.components.consumeTaps
import app.orchard.tv.ui.components.liquidGlass
import app.orchard.tv.ui.components.smoothBackground
import app.orchard.tv.ui.theme.Glyph
import app.orchard.tv.ui.theme.GlyphIcon
import app.orchard.tv.ui.theme.Motion
import app.orchard.tv.ui.theme.Palette
import app.orchard.tv.ui.theme.Type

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
 * this page only chooses a daily watching limit for individual apps.
 */
@Composable
fun KidsSetupSheet(visible: Boolean, candidates: List<AppEntry>, onDismiss: () -> Unit) {
    val limitable = remember(candidates) { candidates.filter { it.source == null && it.folder == null } }
    val limits = Restricted.appLimits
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
                Spacer(Modifier.height(16.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    BasicText(stringResource(R.string.kids_app_limits), style = Type.Headline, modifier = Modifier.weight(1f))
                    if (limitable.isEmpty()) {
                        BasicText(stringResource(R.string.kids_loading), style = Type.Caption.copy(color = Palette.Orange))
                    }
                }
                Spacer(Modifier.height(10.dp))
                AppLimitGrid(limitable, limits, first, Modifier.weight(1f).fillMaxWidth())
                Spacer(Modifier.height(10.dp))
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
 * Over Home when a limited app has used its daily time: a parent's PIN gives that app more time,
 * or back to Home. Home Guard (or KidsWatch) keeps that app away meanwhile.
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
        val current = (shown as? KidsLock.AppLimit) ?: return@AnimatedVisibility
        val first = remember { FocusRequester() }
        LaunchedEffect(granting, pinOpen) {
            if (pinOpen) return@LaunchedEffect
            withFrameNanos { }
            runCatching { first.requestFocus() }
        }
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
                val title = stringResource(R.string.kids_lock_app, label)
                val sub = stringResource(R.string.kids_lock_app_sub, durationText(Restricted.appUsed(current.pkg)))
                BasicText(title, style = Type.LargeTitle.copy(textAlign = TextAlign.Center))
                Spacer(Modifier.height(8.dp))
                BasicText(sub, style = Type.Body.copy(color = Palette.SecondaryLabel, textAlign = TextAlign.Center))
                Spacer(Modifier.height(30.dp))
                if (!granting) {
                    WideButton(stringResource(R.string.kids_parent), Glyph.Shield, focusRequester = first) {
                        onParent { granting = true }
                    }
                    Spacer(Modifier.height(10.dp))
                    WideButton(stringResource(R.string.kids_app_back_home), null) {
                        Restricted.clearAppDue()
                    }
                } else {
                    BasicText(stringResource(R.string.kids_grant_title), style = Type.Headline)
                    Spacer(Modifier.height(12.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        val grant = { minutes: Int? ->
                            Restricted.allow(minutes, current.pkg)
                            Restricted.clearAppDue()
                            KidsWatch.poke()
                        }
                        WideButton(stringResource(R.string.kids_grant, 15), null, focusRequester = first) { grant(15) }
                        WideButton(stringResource(R.string.kids_grant, 30), null) { grant(30) }
                        WideButton(stringResource(R.string.kids_grant, 60), null) { grant(60) }
                        WideButton(stringResource(R.string.kids_grant_day), null) { grant(null) }
                    }
                    Spacer(Modifier.height(10.dp))
                    WideButton(stringResource(R.string.kids_app_back_home), null) {
                        Restricted.clearAppDue()
                    }
                }
            }
        }
    }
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
        .filter { Restricted.appLockNow(it, now) == null && Restricted.untilAppLockMs(it, now) != null }
        .mapNotNull { pkg -> Restricted.untilAppLockMs(pkg, now) }
        .minOrNull()
    return if (allowed != null) stringResource(R.string.cc_kids_next_lock, Restricted.appLimits.size, durationText(allowed))
    else stringResource(R.string.cc_kids_apps_limited, Restricted.appLimits.size)
}
