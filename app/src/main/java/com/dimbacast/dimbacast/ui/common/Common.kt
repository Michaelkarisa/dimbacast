package com.dimbacast.dimbacast.ui.common

import android.view.HapticFeedbackConstants
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CastConnected
import androidx.compose.material.icons.filled.SignalWifiOff
import androidx.compose.material.icons.filled.Wifi
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.ProvideTextStyle
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.scale
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.SubcomposeAsyncImage
import com.dimbacast.dimbacast.core.AppColors
import com.dimbacast.dimbacast.core.AppConfig
import com.dimbacast.dimbacast.core.AppText
import com.dimbacast.dimbacast.core.Tap
import com.dimbacast.dimbacast.core.rs
import com.dimbacast.dimbacast.models.Team
import kotlinx.coroutines.flow.StateFlow
import androidx.compose.runtime.collectAsState
import kotlin.random.Random

@Composable
fun AdaptiveSpinner(modifier: Modifier = Modifier, color: Color = AppColors.accentPrimary, size: Float = 36f, strokeWidth: Float = 4f) {
    val r = rs()
    CircularProgressIndicator(modifier = modifier.size(r.dp(size)), color = color, strokeWidth = r.dp(strokeWidth))
}

/** Collects a StateFlow as Compose state. */
@Composable
fun <T> StateFlow<T>.value(): T = collectAsState().value

// ─────────────────────────────────────────────────────────────────────────────
// CLUB CREST
// The club's logo in a fixed-height slot so the layout never jumps when a logo loads. With no logo it
// shows a text mark chosen so two clubs are never confused: short displayName first, otherwise initials
// (three letters when both clubs would collide).
// ─────────────────────────────────────────────────────────────────────────────
@Composable
fun ClubCrest(
    team: Team,
    side: String,
    modifier: Modifier = Modifier,
    size: Float = 28f,
    framed: Boolean = true,
    other: Team? = null,
    nameShownBeside: Boolean = false,
    maxWidth: Float? = null,
) {
    val r = rs()
    val home = side == "Home"
    val accent = if (home) AppColors.home else AppColors.away
    val tint = if (home) AppColors.homeTint else AppColors.awayTint
    val textColor = if (home) AppColors.homeDark else AppColors.awayDark
    val hasLogo = team.url.isNotEmpty() && (android.net.Uri.parse(team.url).path?.isNotEmpty() == true)

    val h = r.dp(size)
    val shape = RoundedCornerShape(h * 0.28f)

    var label = team.initials(other)
    var width = h
    if (!hasLogo && !nameShownBeside && team.hasShortName) {
        val short = team.shortLabel.uppercase()
        val w = (size * 0.6f + short.length * size * 0.30f).coerceIn(size, size * 3.4f)
        if (short.length <= 4) label = short
        else if (maxWidth == null || w <= maxWidth) { label = short; width = r.dp(w) }
    }

    @Composable fun fallback() = Box(
        Modifier.fillMaxSize().background(tint).padding(horizontal = h * 0.1f),
        contentAlignment = Alignment.Center,
    ) {
        Text(label, style = AppText.display((h.value * 0.42f).sp, textColor), maxLines = 1, softWrap = false)
    }

    Box(
        modifier
            .width(if (hasLogo) h else width).height(h)
            .then(if (framed) Modifier.border(r.dp(2), accent, shape) else Modifier)
            .clip(shape).background(Color.White),
    ) {
        if (hasLogo) {
            SubcomposeAsyncImage(
                model = team.url, contentDescription = null,
                modifier = Modifier.fillMaxSize().padding(h * 0.08f),
                loading = { fallback() }, error = { fallback() },
            )
        } else fallback()
    }
}

// ─────────────────────────────────────────────────────────────────────────────
// CONSOLE BUTTON
// Visual weight of a console button. Every button in both layouts is one of these.
// ─────────────────────────────────────────────────────────────────────────────
enum class ConsoleTone { NEUTRAL, PRIMARY, DARK, DANGER, INK }

private class ToneColors(val fill: Color, val border: Color, val shadow: Color, val fg: Color)

private fun toneColors(t: ConsoleTone, enabled: Boolean): ToneColors {
    if (!enabled && t != ConsoleTone.INK) return ToneColors(AppColors.panelAlt, AppColors.border, Color.Transparent, AppColors.textSecondary)
    return when (t) {
        ConsoleTone.NEUTRAL -> ToneColors(AppColors.panel, AppColors.borderStrong, AppColors.borderStrong, AppColors.textPrimary)
        ConsoleTone.PRIMARY -> ToneColors(AppColors.accentPrimary, AppColors.homeDark, AppColors.homeDark, AppColors.onMediaText)
        ConsoleTone.DARK -> ToneColors(AppColors.textPrimary, AppColors.textPrimary, Color.Transparent, AppColors.onMediaText)
        ConsoleTone.DANGER -> ToneColors(AppColors.error, Color(0xFF6E1812), Color(0xFF6E1812), AppColors.onMediaText)
        ConsoleTone.INK -> ToneColors(Color(0x1FFFFFFF), Color(0x55FFFFFF), Color.Transparent, AppColors.onMediaText)
    }
}

/**
 * The one tappable surface of the console: glove-sized (48dp minimum) with the slightly raised edge from
 * the design. Children inherit text and icon colour from the tone.
 */
@Composable
fun ConsoleButton(
    modifier: Modifier = Modifier,
    onTap: (() -> Unit)? = null,
    tone: ConsoleTone = ConsoleTone.NEUTRAL,
    height: Float? = null,
    width: Float? = null,
    radius: Float = 12f,
    padding: PaddingValues = PaddingValues(0.dp),
    fill: Color? = null,
    border: Color? = null,
    description: String? = null,
    /** Fill whatever space the parent gives (keypad cells) instead of a fixed height. */
    expand: Boolean = false,
    content: @Composable BoxScope.() -> Unit,
) {
    val r = rs()
    val enabled = onTap != null
    val c = toneColors(tone, enabled)
    val shape = RoundedCornerShape(r.dp(radius))
    val raised = c.shadow != Color.Transparent
    val view = LocalView.current
    val shadowPx = r.dp(3)

    var m = modifier
    m = if (expand) m.fillMaxSize() else m.height(r.tap(height ?: Tap.MIN))
    if (width != null) m = m.width(r.tap(width))
    if (description != null) m = m.semantics { contentDescription = description }

    Box(
        m.drawBehind {
            if (raised) drawRoundRect(c.shadow, Offset(0f, shadowPx.toPx()), size, CornerRadius(r.dp(radius).toPx()))
        }
            .clip(shape)
            .background(if (enabled) (fill ?: c.fill) else c.fill)
            .border(BorderStroke(r.dp(2), if (enabled) (border ?: c.border) else c.border), shape)
            .then(
                if (enabled) Modifier.clickable {
                    // A short tick on every press: the confirmation you can feel when you cannot look down.
                    view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                    onTap?.invoke()
                } else Modifier
            )
            .padding(padding),
        contentAlignment = Alignment.Center,
    ) {
        CompositionLocalProvider(LocalContentColor provides c.fg) {
            ProvideTextStyle(AppText.display(r.fs(17), c.fg)) { content() }
        }
    }
}

/** Dashed, quiet button for optional steps ("+ Add assist", "Coach or bench"). */
@Composable
fun DashedButton(modifier: Modifier = Modifier, onTap: (() -> Unit)? = null, height: Float = 48f, content: @Composable BoxScope.() -> Unit) {
    val r = rs()
    val color = if (onTap == null) AppColors.border else AppColors.borderStrong
    val shape = RoundedCornerShape(r.dp(12))
    val strokePx = r.dp(2)
    val radiusPx = r.dp(12)
    Box(
        modifier.height(r.tap(height)).clip(shape)
            .drawBehind {
                val sw = strokePx.toPx()
                drawRoundRect(
                    color, cornerRadius = CornerRadius(radiusPx.toPx()),
                    style = Stroke(sw, pathEffect = PathEffect.dashPathEffect(floatArrayOf(sw * 2.2f, sw * 2.2f))),
                )
            }
            .then(if (onTap != null) Modifier.clickable { onTap() } else Modifier),
        contentAlignment = Alignment.Center,
    ) {
        ProvideTextStyle(AppText.body(r.fs(15), AppColors.textPrimary, FontWeight.Bold)) { content() }
    }
}

// ─────────────────────────────────────────────────────────────────────────────
// INITIAL AVATAR
// `radius` is the design-reference value (scaled inside), so callers pass the raw base number.
// ─────────────────────────────────────────────────────────────────────────────
private fun generateColor(seed: String): Color = try {
    var hash = 0L
    for (ch in seed) hash = kotlin.math.abs(hash * 31 + ch.code)
    val rng = Random(hash)
    // RGB between 40 and 169: medium to dark, avoiding light/pastel shades.
    Color(255, 40 + rng.nextInt(130), 40 + rng.nextInt(130), 40 + rng.nextInt(130))
} catch (_: Exception) { AppColors.success }

private fun modifiedName(name: String): String =
    if (name.length > 10) "${name[0].uppercaseChar()}${name.substring(1, 9).lowercase()}..."
    else "${name[0].uppercaseChar()}${name.substring(1).lowercase()}"

@Composable
fun InitialAvatar(
    name: String,
    modifier: Modifier = Modifier,
    radius: Float = 10f,
    textColor: Color? = null,
    large: Boolean = false,
    bgColor: Color? = null,
    /** Teams read better as a small rounded badge than a circle. */
    isCircular: Boolean = true,
) {
    val r = rs()
    val initial = if (name.isNotEmpty()) name[0].uppercase() else "?"
    val rad = r.dp(radius)
    val fg = textColor ?: AppColors.onMediaText
    if (large && name.isNotEmpty()) {
        Box(modifier.clip(RoundedCornerShape(rad * 0.5f)).background(generateColor(name)).padding(horizontal = r.dp(5)), contentAlignment = Alignment.Center) {
            Text(modifiedName(name), style = AppText.body((rad.value * 0.9f).sp, fg, FontWeight.Bold))
        }
    } else {
        val shape = if (isCircular) CircleShape else RoundedCornerShape(rad * 0.35f)
        Box(modifier.size(rad * 2).clip(shape).background(bgColor ?: generateColor(name)), contentAlignment = Alignment.Center) {
            Text(initial, style = AppText.body((rad.value * 0.9f).sp, fg, FontWeight.Bold))
        }
    }
}

/** Scales down on press and springs back, so every tappable control feels the same. */
@Composable
fun PressScale(onTap: () -> Unit, modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    var pressed by remember { mutableStateOf(false) }
    val scale by animateFloatAsState(if (pressed) 0.9f else 1f, tween(120), label = "press")
    Box(
        modifier.scale(scale).pointerInput(Unit) {
            detectTapGestures(onPress = { pressed = true; tryAwaitRelease(); pressed = false }, onTap = { onTap() })
        },
    ) { content() }
}

// ─────────────────────────────────────────────────────────────────────────────
// REPLAY RING
// Sized by callers to the space they actually have so it never overflows its tap zone.
// ─────────────────────────────────────────────────────────────────────────────
@Composable
fun ReplayButton(
    onSet: () -> Unit,
    color: Color,
    left: StateFlow<Int>,
    counting: StateFlow<Boolean>,
    modifier: Modifier = Modifier,
    size: Float = 60f,
) {
    val r = rs()
    val renderSize = r.dp(size)
    val strokeWidth = r.dp(4)
    val isCounting = counting.value()
    val secondsLeft = left.value()
    Box(
        modifier.size(renderSize).clip(CircleShape).then(if (!isCounting) Modifier.clickable { onSet() } else Modifier),
        contentAlignment = Alignment.Center,
    ) {
        val progress = if (isCounting) secondsLeft.toFloat() / AppConfig.REPLAY_SECONDS else 1f
        androidx.compose.foundation.Canvas(Modifier.fillMaxSize()) {
            val sw = strokeWidth.toPx()
            val radius = this.size.width / 2 - sw
            drawArc(
                AppColors.accentAlert, startAngle = -90f, sweepAngle = 360f * progress, useCenter = false,
                topLeft = Offset(this.size.width / 2 - radius, this.size.height / 2 - radius),
                size = Size(radius * 2, radius * 2), style = Stroke(sw, cap = StrokeCap.Round),
            )
        }
        Text(
            if (isCounting) "$secondsLeft" else "${AppConfig.REPLAY_SECONDS}",
            style = AppText.body(r.fs(12), color, FontWeight.Bold),
        )
    }
}

// ─────────────────────────────────────────────────────────────────────────────
// STATUS MARKS
// ─────────────────────────────────────────────────────────────────────────────

/** Small numbered square used for camera numbers in lists and strips. */
@Composable
fun IndexBadge(number: Int, modifier: Modifier = Modifier, size: Float = 22f, muted: Boolean = false) {
    val r = rs()
    Box(
        modifier.size(r.dp(size)).clip(RoundedCornerShape(r.dp(6))).background(if (muted) AppColors.textSecondary else AppColors.ink),
        contentAlignment = Alignment.Center,
    ) { Text("$number", style = AppText.body(r.fs(size * 0.58f), AppColors.onMediaText, FontWeight.Bold)) }
}

/** The red square that means "this camera is on air". Same mark everywhere. */
@Composable
fun OnAirMark(modifier: Modifier = Modifier, size: Float = 16f) {
    val r = rs()
    Box(
        modifier.size(r.dp(size)).semantics { contentDescription = "On air" }
            .clip(RoundedCornerShape(r.dp(size * 0.32f))).background(AppColors.error),
    )
}

/** Connected / offline signal glyph. */
@Composable
fun LinkMark(connected: Boolean, modifier: Modifier = Modifier, size: Float = 20f) {
    val r = rs()
    Icon(
        if (connected) Icons.Filled.Wifi else Icons.Filled.SignalWifiOff,
        contentDescription = if (connected) "Connected" else "Offline",
        tint = if (connected) AppColors.success else AppColors.error,
        modifier = modifier.size(r.dp(size)),
    )
}

/**
 * "This session is shared with another match" badge for the camera picture. A dark translucent on-media
 * chip (the footage underneath is unpredictable), icon only when [compact].
 */
@Composable
fun SharingBadge(modifier: Modifier = Modifier, compact: Boolean = false, size: Float = 14f, description: String? = null) {
    val r = rs()
    Row(
        modifier.semantics { contentDescription = description ?: "Shared stream session" }
            .clip(RoundedCornerShape(r.dp(14))).background(AppColors.onMediaScrim)
            .border(r.dp(1), AppColors.onMediaBorder, RoundedCornerShape(r.dp(14)))
            .padding(horizontal = r.dp(if (compact) 6 else 10), vertical = r.dp(4)),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(Icons.Filled.CastConnected, null, tint = AppColors.onMediaText, modifier = Modifier.size(r.dp(size + 4)))
        if (!compact) {
            Spacer(Modifier.width(r.dp(6)))
            Text("SHARED", style = AppText.display(r.fs(size + 2), AppColors.onMediaText))
        }
    }
}

/** ON AIR / STANDBY pill, the same on every layout. */
@Composable
fun StatePill(live: Boolean, modifier: Modifier = Modifier, size: Float = 14f) {
    val r = rs()
    Row(
        modifier.clip(RoundedCornerShape(r.dp(14))).background(if (live) AppColors.error else AppColors.ink)
            .padding(horizontal = r.dp(10), vertical = r.dp(4)),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center,
    ) {
        if (live) {
            Box(Modifier.size(r.dp(8)).clip(CircleShape).background(Color.White))
            Spacer(Modifier.width(r.dp(6)))
        }
        Text(if (live) "ON AIR" else "STANDBY", style = AppText.display(r.fs(size + 2), AppColors.onMediaText))
    }
}
