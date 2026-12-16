package com.dimbacast.dimbacast.core

import android.graphics.Typeface
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.union
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.max

/**
 * Sunlight-optimised light theme. App chrome is light/white; anything drawn over live
 * video uses the dark translucent "on-media" surface with white text.
 */
object AppColors {
    val bg = Color(0xFFF4F5F6)
    val panel = Color(0xFFFFFFFF)
    val panelAlt = Color(0xFFEDEFF1)
    val border = Color(0xFFD7DBDE)

    val textPrimary = Color(0xFF14171A)
    val textSecondary = Color(0xFF484E51)

    val accentPrimary = Color(0xFF104BA0)
    val accentAlert = Color(0xFFA65A17)
    val success = Color(0xFF14602A)
    val error = Color(0xFF9C231B)
    val teal = Color(0xFF0E8C82)

    val onMediaScrim = Color(0xCC14171A)
    val onMediaBorder = Color(0x33FFFFFF)
    val onMediaText = Color(0xFFFFFFFF)
    val onMediaTextSecondary = Color(0xFFC7CBCE)

    val ink = Color(0xFF0B1F3A)
    val home = accentPrimary
    val away = Color(0xFFD7751E)
    val awayFill = Color(0xFFEBAA70)
    val homeTint = Color(0xFFE8F0FD)
    val awayTint = Color(0xFFFDF0E3)
    val homeDark = Color(0xFF0C4395)
    val awayDark = Color(0xFF733E0B)
    val homeOnInk = Color(0xFF79ADF7)
    val awayOnInk = Color(0xFFF2A04D)
    val borderStrong = Color(0xFFC5CBCF)

    val yellowCard = Color(0xFFF5C400)
    val gold = Color(0xFF886308)
    val redCard = Color(0xFFD93025)
    val pitchLight = Color(0xFF2F8148)
    val pitchDark = Color(0xFF2A7842)
    val pitchLine = Color(0xB3FFFFFF)
    val viewfinderA = Color(0xFF1E4D31)
    val viewfinderB = Color(0xFF193F29)
    val warn = Color(0xFFA65A17)
    val warnFill = awayFill
    val warnShadow = Color(0xFF8A4A0D)
    val liveOnInk = Color(0xFFFF8A80)
    val onInkMuted = Color(0xFFC5D2E3)
}

object AppText {
    /** Barlow Condensed is not bundled; the platform condensed face is the closest fallback. */
    private val displayFamily = FontFamily(Typeface.create("sans-serif-condensed", Typeface.BOLD))

    fun display(
        size: TextUnit,
        color: Color = Color.Unspecified,
        weight: FontWeight = FontWeight.Bold,
        letterSpacing: TextUnit = 0.6.sp,
    ) = TextStyle(
        fontFamily = displayFamily,
        fontSize = size,
        fontWeight = weight,
        color = color,
        letterSpacing = letterSpacing,
        lineHeight = size * 1.05f,
    )

    fun body(size: TextUnit, color: Color = Color.Unspecified, weight: FontWeight = FontWeight.Medium) =
        TextStyle(fontSize = size, fontWeight = weight, color = color)
}

object Tap { const val MIN = 48f }

/**
 * Responsive sizing. Every fixed design value is a "base" number tuned for a ~400dp phone, scaled
 * by the shortest screen side (clamped 0.8–1.45).
 */
@Immutable
class Responsive(val widthDp: Float, val heightDp: Float) {
    val shortestSide get() = minOf(widthDp, heightDp)
    val longestSide get() = maxOf(widthDp, heightDp)
    val uiScale: Float get() = (shortestSide / 400f).coerceIn(0.8f, 1.45f)

    /** Scaled fixed size as Dp (icons, radii, gaps, strokes, control diameters). */
    fun dp(base: Float): Dp = (base * uiScale).dp
    fun dp(base: Int): Dp = dp(base.toFloat())

    /** Scaled font size. */
    fun fs(base: Float): TextUnit = (base * uiScale).sp
    fun fs(base: Int): TextUnit = fs(base.toFloat())

    /** Size of something that is TAPPED: never below 48dp. */
    fun tap(base: Float): Dp = max(base * uiScale, Tap.MIN).dp
    fun tap(base: Int): Dp = tap(base.toFloat())

    fun wp(fraction: Float): Dp = (widthDp * fraction).dp
    fun hp(fraction: Float): Dp = (heightDp * fraction).dp
}

val LocalResponsive = compositionLocalOf { Responsive(400f, 800f) }

/**
 * System bars + display cutout (punch hole / notch) insets, measured on the activity window and shared with
 * everything below it, INCLUDING dialogs and bottom sheets, which are separate windows that do not always
 * receive insets themselves.
 */
val LocalSafeInsets = compositionLocalOf { PaddingValues(0.dp) }

/** Shorthand: `val r = rs()` then `r.dp(12)`, `r.fs(14)`. */
@Composable
fun rs(): Responsive = LocalResponsive.current

@Composable
fun DimbaCastTheme(content: @Composable () -> Unit) {
    val cfg = LocalConfiguration.current
    val scheme = lightColorScheme(
        primary = AppColors.accentPrimary,
        error = AppColors.error,
        surface = AppColors.panel,
        background = AppColors.bg,
        onSurface = AppColors.textPrimary,
        onBackground = AppColors.textPrimary,
    )
    val safe = WindowInsets.systemBars.union(WindowInsets.displayCutout).asPaddingValues()
    CompositionLocalProvider(
        LocalResponsive provides Responsive(cfg.screenWidthDp.toFloat(), cfg.screenHeightDp.toFloat()),
        LocalSafeInsets provides safe,
    ) {
        MaterialTheme(colorScheme = scheme, content = content)
    }
}
