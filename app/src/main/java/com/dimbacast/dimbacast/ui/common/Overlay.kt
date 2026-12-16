package com.dimbacast.dimbacast.ui.common

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import android.os.Build
import android.view.WindowManager
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.window.DialogWindowProvider
import com.dimbacast.dimbacast.core.LocalSafeInsets
import com.dimbacast.dimbacast.core.SystemUi
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.dimbacast.dimbacast.core.AppColors
import com.dimbacast.dimbacast.core.rs

/**
 * A stack of imperative overlays (bottom sheets, dialogs) that flows can open from anywhere without
 * threading state through every layout: `overlay.show { dismiss -> MySheet(onClose = dismiss) }`.
 */
class OverlayController {
    class Entry(val id: Long, val content: @Composable (dismiss: () -> Unit) -> Unit)

    internal val entries = mutableStateListOf<Entry>()
    private var next = 0L

    fun show(content: @Composable (dismiss: () -> Unit) -> Unit): () -> Unit {
        val e = Entry(next++, content)
        entries.add(e)
        return { entries.remove(e) }
    }

    fun clear() = entries.clear()
}

val LocalOverlay = compositionLocalOf<OverlayController> { error("OverlayHost missing") }

/** Renders every open overlay on top of [content]. */
@Composable
fun OverlayHost(controller: OverlayController, content: @Composable () -> Unit) {
    androidx.compose.runtime.CompositionLocalProvider(LocalOverlay provides controller) {
        Box(Modifier.fillMaxSize()) {
            content()
            controller.entries.toList().forEach { e ->
                key(e.id) { e.content { controller.entries.remove(e) } }
            }
        }
    }
}

/** Keeps this dialog window out of the punch hole area, like the main window, and follows the full-screen state. */
@Composable
private fun DialogExtendsIntoCutout() {
    val view = LocalView.current
    SideEffect {
        val window = (view.parent as? DialogWindowProvider)?.window ?: return@SideEffect
        SystemUi.applyToDialog(window)
    }
}

private fun PaddingValues.start() = calculateLeftPadding(LayoutDirection.Ltr)
private fun PaddingValues.end() = calculateRightPadding(LayoutDirection.Ltr)

/** A bottom sheet: dimmed scrim, rounded panel pinned to the bottom, tap outside to dismiss. */
@Composable
fun BottomSheetDialog(onDismiss: () -> Unit, maxWidthDp: Int = 640, content: @Composable () -> Unit) {
    val r = rs()
    val safe = LocalSafeInsets.current
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        DialogExtendsIntoCutout()
        Box(
            Modifier.fillMaxSize().background(Color(0x66000000))
                .clickable(interactionSource = remember0(), indication = null, onClick = onDismiss)
                // Keep the sheet itself clear of the punch hole on the left and right.
                .padding(start = safe.start(), end = safe.end(), top = safe.calculateTopPadding()),
            contentAlignment = Alignment.BottomCenter,
        ) {
            Box(
                Modifier.widthIn(max = maxWidthDp.dp).fillMaxWidth().heightIn(max = r.hp(0.95f))
                    .clip(RoundedCornerShape(topStart = r.dp(22), topEnd = r.dp(22))).background(AppColors.panel)
                    .clickable(interactionSource = remember0(), indication = null, onClick = {})
                    // The panel colour runs under the navigation bar; its content stops above it.
                    .padding(bottom = safe.calculateBottomPadding()),
            ) { content() }
        }
    }
}

/** A full-screen page (the old pushed routes): opaque background, back press closes it. */
@Composable
fun FullScreenDialog(onDismiss: () -> Unit, content: @Composable () -> Unit) {
    val safe = LocalSafeInsets.current
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        DialogExtendsIntoCutout()
        // The background fills the whole window (under the punch hole); the content is padded clear of it.
        Box(Modifier.fillMaxSize().background(AppColors.bg).padding(safe)) { content() }
    }
}

/** A centred card dialog. */
@Composable
fun CardDialog(onDismiss: () -> Unit, maxWidthDp: Int = 420, content: @Composable () -> Unit) {
    val r = rs()
    val safe = LocalSafeInsets.current
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        DialogExtendsIntoCutout()
        Box(
            Modifier.widthIn(max = maxWidthDp.dp).padding(safe).padding(r.dp(16)).heightIn(max = r.hp(0.92f))
                .clip(RoundedCornerShape(r.dp(20))).background(AppColors.panel),
        ) { content() }
    }
}

@Composable
private fun remember0() = androidx.compose.runtime.remember { MutableInteractionSource() }
