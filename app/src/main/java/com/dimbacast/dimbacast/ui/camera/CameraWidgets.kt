package com.dimbacast.dimbacast.ui.camera

import android.graphics.SurfaceTexture
import android.view.TextureView
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.wrapContentSize
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.BookmarkAdd
import androidx.compose.material.icons.filled.Cameraswitch
import androidx.compose.material.icons.filled.Fullscreen
import androidx.compose.material.icons.filled.FullscreenExit
import androidx.compose.material.icons.filled.NetworkCheck
import androidx.compose.material.icons.filled.Thermostat
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import kotlinx.coroutines.launch
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.layout
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.dimbacast.dimbacast.core.AppColors
import com.dimbacast.dimbacast.core.AppConfig
import com.dimbacast.dimbacast.core.AppText
import com.dimbacast.dimbacast.core.DeviceOrientation
import com.dimbacast.dimbacast.core.SystemUi
import com.dimbacast.dimbacast.core.Tap
import com.dimbacast.dimbacast.core.rs
import com.dimbacast.dimbacast.services.CameraService
import com.dimbacast.dimbacast.services.DeviceStats
import com.dimbacast.dimbacast.services.StreamingService
import com.dimbacast.dimbacast.stream.TextureRegistry
import com.dimbacast.dimbacast.ui.common.AdaptiveSpinner
import com.dimbacast.dimbacast.ui.common.ConsoleButton
import com.dimbacast.dimbacast.ui.common.ConsoleTone
import com.dimbacast.dimbacast.ui.common.SharingBadge
import com.dimbacast.dimbacast.ui.common.StatePill
import com.dimbacast.dimbacast.ui.common.value

// ─────────────────────────────────────────────────────────────────────────────
// PREVIEW TEXTURE — shows a SurfaceTexture owned by the encoder pipeline
// ─────────────────────────────────────────────────────────────────────────────
@Composable
fun PreviewTexture(textureId: Long, modifier: Modifier = Modifier) {
    AndroidView(
        modifier = modifier,
        factory = { ctx ->
            TextureView(ctx).apply {
                isOpaque = true
                surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                    override fun onSurfaceTextureAvailable(s: SurfaceTexture, w: Int, h: Int) {}
                    override fun onSurfaceTextureSizeChanged(s: SurfaceTexture, w: Int, h: Int) {}
                    // The encoder owns the SurfaceTexture: never let the view release it.
                    override fun onSurfaceTextureDestroyed(s: SurfaceTexture) = false
                    override fun onSurfaceTextureUpdated(s: SurfaceTexture) {}
                }
            }
        },
        update = { tv ->
            val st = TextureRegistry.lookup(textureId)
            if (st != null && tv.surfaceTexture !== st) {
                try { tv.setSurfaceTexture(st) } catch (_: Exception) {}
            }
        },
    )
}

/**
 * The live picture from this phone. Production shows the camera texture; debug shows the encoder's own
 * output so the encode can be inspected. [cover] fills a small preview; otherwise the true framing is shown.
 */
@Composable
fun CameraFeed(s: StreamingService, modifier: Modifier = Modifier, cover: Boolean = false) {
    val ready = s.camera.isCamera.value()
    val front = s.camera.frontCamera.value()
    val generation = s.camera.generation.value()
    val textures = s.camera.textures.value()
    val orientation = SystemUi.orientation.value()
    Box(modifier.background(Color.Black).clipToBounds0(), contentAlignment = Alignment.Center) {
        if (!ready) { AdaptiveSpinner(color = AppColors.onMediaText); return@Box }
        val id = (if (AppConfig.debug) textures.second else textures.first) ?: return@Box
        val raw = !AppConfig.debug
        val left = orientation == DeviceOrientation.LANDSCAPE_LEFT
        val turns = if (raw) (if (left) -1 else 1) else (if (left) 0 else 2)
        // Keyed on camera facing + generation: a flip gets a fresh TextureView bound to the new texture,
        // instead of waiting for an unrelated recomposition (such as collapsing the page).
        androidx.compose.runtime.key(id, front, generation) {
        BoxWithConstraints(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            // A 180x100 frame scaled to contain/cover the available area (the picture is 16:9).
            val scale = if (cover) maxOf(maxWidth.value / 180f, maxHeight.value / 100f) else minOf(maxWidth.value / 180f, maxHeight.value / 100f)
            val w = (180f * scale).dp; val h = (100f * scale).dp
            Box(Modifier.requiredSize(w, h), contentAlignment = Alignment.Center) {
                if (turns % 2 != 0) {
                    // Quarter turn: lay the texture out with swapped sides, then rotate it into the frame.
                    PreviewTexture(id, Modifier.requiredSize(h, w).rotate(90f * turns))
                } else {
                    PreviewTexture(id, Modifier.requiredSize(w, h).rotate(90f * turns))
                }
            }
        }
        }
    }
}

private fun Modifier.clipToBounds0() = this.clip(androidx.compose.ui.graphics.RectangleShape)

// ─────────────────────────────────────────────────────────────────────────────
// BUTTONS
// ─────────────────────────────────────────────────────────────────────────────

/**
 * Flip camera. The SAME rotating icon is used on the small preview (icon only) and on the expanded camera
 * (icon + label). A tap turns the icon one full turn, clockwise from the front camera, anticlockwise back.
 */
@Composable
fun FlipCameraButton(camera: CameraService, modifier: Modifier = Modifier, labeled: Boolean = false) {
    val r = rs()
    var turns by remember { mutableFloatStateOf(0f) }
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    val animated by animateFloatAsState(turns, tween(700, easing = FastOutSlowInEasing), label = "flip")
    val tap: () -> Unit = {
        turns += if (camera.frontCamera.value) 1f else -1f
        scope.launch { try { camera.flip() } catch (_: Exception) {} }
    }
    val icon: @Composable () -> Unit = {
        Icon(Icons.Filled.Cameraswitch, null, modifier = Modifier.size(r.dp(if (labeled) 26 else 24)).rotate(animated * 360f))
    }
    if (!labeled) {
        ConsoleButton(modifier, tone = ConsoleTone.INK, fill = AppColors.onMediaScrim, width = Tap.MIN, radius = 22f, description = "Flip camera", onTap = tap) { icon() }
    } else {
        ConsoleButton(modifier, width = 68f, height = 64f, description = "Flip camera", onTap = tap) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                icon()
                Spacer(Modifier.height(r.dp(2)))
                Text("Flip", style = AppText.body(r.fs(14), weight = FontWeight.Bold))
            }
        }
    }
}

/** Save the last seconds on every camera as an event clip. */
@Composable
fun SaveEventButton(s: StreamingService, modifier: Modifier = Modifier) {
    val r = rs()
    val saving = s.encoder.eventSaved.value()
    ConsoleButton(modifier, width = 68f, height = 64f, description = "Save event", onTap = if (saving) null else ({ s.saveEvent() })) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            if (saving) AdaptiveSpinner(size = 22f) else Icon(Icons.Filled.BookmarkAdd, null, modifier = Modifier.size(r.dp(26)))
            Spacer(Modifier.height(r.dp(2)))
            Text(if (saving) "Saving" else "Save", style = AppText.body(r.fs(14), weight = FontWeight.Bold))
        }
    }
}

/** Expand (small preview) / Collapse (full camera): one icon pair for both. */
@Composable
fun ExpandToggleButton(expanded: Boolean, onTap: () -> Unit, modifier: Modifier = Modifier) {
    val r = rs()
    ConsoleButton(
        modifier, tone = ConsoleTone.INK, fill = AppColors.onMediaScrim, width = Tap.MIN, radius = 22f,
        description = if (expanded) "Collapse" else "Full screen", onTap = onTap,
    ) { Icon(if (expanded) Icons.Filled.FullscreenExit else Icons.Filled.Fullscreen, null, modifier = Modifier.size(r.dp(24))) }
}

// ─────────────────────────────────────────────────────────────────────────────
// DEVICE WIDGETS
// ─────────────────────────────────────────────────────────────────────────────

/** Heat and battery advice for whoever is holding the phone. Heat first: a hot phone throttles the encoder. */
@Composable
fun DeviceAdvice(s: StreamingService, modifier: Modifier = Modifier) {
    val r = rs()
    val t = s.device.temperature.value()
    val b = s.device.batteryLevel.value()
    val text = when {
        t >= DeviceStats.HOT_CELSIUS -> "${"%.0f".format(t)}°C. Move into shade or quality may drop."
        b in 1..20 -> "Battery $b%. Plug in a power bank."
        else -> return
    }
    val shape = RoundedCornerShape(r.dp(12))
    val shadow = r.dp(3)
    Row(
        modifier.widthIn(max = r.dp(280))
            .drawBehind { drawRoundRect(AppColors.warnShadow, Offset(0f, shadow.toPx()), size, androidx.compose.ui.geometry.CornerRadius(12.dp.toPx())) }
            .clip(shape).background(AppColors.warnFill)
            .padding(horizontal = r.dp(12), vertical = r.dp(8)),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(Icons.Rounded.WarningAmber, null, tint = AppColors.textPrimary, modifier = Modifier.size(r.dp(24)))
        Spacer(Modifier.width(r.dp(8)))
        Text(text, style = AppText.body(r.fs(14), AppColors.textPrimary, FontWeight.Bold))
    }
}

/** Rule-of-thirds lines for framing. */
@Composable
fun ThirdsGrid(modifier: Modifier = Modifier) {
    Canvas(modifier.fillMaxSize()) {
        val c = Color(0x33FFFFFF)
        for (i in 1..2) {
            drawLine(c, Offset(size.width * i / 3, 0f), Offset(size.width * i / 3, size.height), 1f)
            drawLine(c, Offset(0f, size.height * i / 3), Offset(size.width, size.height * i / 3), 1f)
        }
    }
}

/**
 * Signal, battery and heat as three labelled rows with icons. Used on the full camera's side rail and on
 * the streamer's status card, so the same facts look the same in both.
 */
@Composable
fun DeviceStatRows(s: StreamingService, modifier: Modifier = Modifier, onDark: Boolean = false) {
    val r = rs()
    val fg = if (onDark) AppColors.onMediaText else AppColors.textPrimary
    val muted = if (onDark) AppColors.onInkMuted else AppColors.textSecondary
    @Composable fun row(icon: androidx.compose.ui.graphics.vector.ImageVector, iconColor: Color, value: String, label: String) {
        androidx.compose.foundation.layout.Row(Modifier.fillMaxWidth().padding(vertical = r.dp(3)), verticalAlignment = Alignment.CenterVertically) {
            Icon(icon, null, tint = iconColor, modifier = Modifier.size(r.dp(22)))
            Spacer(Modifier.width(r.dp(8)))
            Column(Modifier.weight(1f)) {
                Text(value, style = AppText.display(r.fs(20), fg))
                Text(label, style = AppText.body(r.fs(14), muted))
            }
        }
    }
    s.encoder.networkVideoKbps.value()
    val pct = s.device.batteryLevel.value()
    val t = s.device.temperature.value()
    Column(modifier) {
        row(Icons.Filled.NetworkCheck, fg, "%.1f".format(s.encoder.uploadMbps), "Mbps up")
        row(s.device.batteryIcon(pct), if (pct > 20) fg else AppColors.error, "$pct%", "Battery")
        val hot = t >= DeviceStats.HOT_CELSIUS
        row(Icons.Filled.Thermostat, if (hot) AppColors.warn else fg, "${"%.0f".format(t)}°C", if (hot) "Too hot" else "Heat")
    }
}

// ─────────────────────────────────────────────────────────────────────────────
// CAMERA STAGE — one widget, two sizes, for every role. Red frame = on air.
// ─────────────────────────────────────────────────────────────────────────────
@Composable
fun CameraStage(s: StreamingService, full: Boolean, modifier: Modifier = Modifier, onToggleSize: (() -> Unit)? = null) {
    val r = rs()
    val live = s.isLive.value()
    val outer = RoundedCornerShape(r.dp(if (full) 18 else 16))
    val inner = RoundedCornerShape(r.dp(if (full) 14 else 12))
    Box(modifier.border(r.dp(3), if (live) AppColors.error else AppColors.ink, outer).padding(r.dp(3)).clip(inner)) {
        // The picture is the stable child: live/standby only repaints the frame and pills.
        CameraFeed(s, Modifier.fillMaxSize(), cover = !full)
        if (full) ThirdsGrid()
        if (!full) FlipCameraButton(s.camera, Modifier.align(Alignment.TopEnd).padding(r.dp(6)))
        // Bottom-left, diagonal from Flip, so the two never touch.
        if (onToggleSize != null && !full) ExpandToggleButton(false, onToggleSize, Modifier.align(Alignment.BottomStart).padding(r.dp(6)))
        if (full) {
            Column(Modifier.align(Alignment.CenterStart).padding(start = r.dp(10)), horizontalAlignment = Alignment.CenterHorizontally) {
                FlipCameraButton(s.camera, labeled = true)
                Spacer(Modifier.height(r.dp(10)))
                SaveEventButton(s)
            }
            ZoomPanel(s, Modifier.align(Alignment.BottomEnd).padding(r.dp(10)))
            DeviceAdvice(s, Modifier.align(Alignment.BottomStart).padding(start = r.dp(90), bottom = r.dp(10)))
        }
        Row(Modifier.align(Alignment.TopStart).padding(r.dp(8)), verticalAlignment = Alignment.CenterVertically) {
            StatePill(live, size = if (full) 16f else 13f)
            if (s.isSharing) {
                Spacer(Modifier.width(r.dp(if (full) 8 else 6)))
                SharingBadge(compact = !full, size = if (full) 16f else 13f, description = "Shared with ${s.sharedWithLabel}")
            }
            if (full) {
                Spacer(Modifier.width(r.dp(8))); CameraNumberPill(s)
                Spacer(Modifier.width(r.dp(8)))
                com.dimbacast.dimbacast.ui.common.StreamHealthPill(s.encoder.health.value(), filled = true)
            }
        }
    }
}

@Composable
private fun CameraNumberPill(s: StreamingService) {
    val r = rs()
    s.roster.users.value()
    val n = s.roster.cameraNumber(s.roster.currentUser)
    Box(Modifier.clip(RoundedCornerShape(r.dp(14))).background(AppColors.ink).padding(horizontal = r.dp(10), vertical = r.dp(4))) {
        Text(if (n == 0) "YOU" else "YOU ARE CAM $n", style = AppText.display(r.fs(16), AppColors.onMediaText))
    }
}

@Composable
private fun ZoomPanel(s: StreamingService, modifier: Modifier = Modifier) {
    val r = rs()
    val max = s.camera.maxZoom.value()
    val zoom = s.camera.zoom.value()
    Box(modifier.clip(RoundedCornerShape(r.dp(18))).background(AppColors.onMediaScrim).padding(r.dp(6))) {
        ZoomSlider(value = zoom, min = s.camera.minZoom, max = max, size = 150f, onChanged = { s.camera.setZoom(it) })
    }
}

/** The narrow card beside the full camera: resolution, camera number and the Collapse button. */
@Composable
fun CameraSidePanel(s: StreamingService, onCollapse: () -> Unit, modifier: Modifier = Modifier) {
    val r = rs()
    s.encoder.res.value()
    s.roster.users.value()
    val label = s.encoder.resolutionLabel.ifEmpty { "—" }
    val n = s.roster.cameraNumber(s.roster.currentUser)
    Column(
        modifier.width(r.dp(116)).clip(RoundedCornerShape(r.dp(18))).background(AppColors.panel)
            .border(1.dp, AppColors.border, RoundedCornerShape(r.dp(18))).padding(r.dp(8)),
    ) {
        Column(
            Modifier.fillMaxWidth().clip(RoundedCornerShape(r.dp(12))).background(AppColors.ink).padding(vertical = r.dp(8)),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(label, style = AppText.display(r.fs(26), AppColors.onMediaText))
            Text(if (n == 0) "Camera" else "Cam $n", style = AppText.body(r.fs(14), AppColors.onInkMuted, FontWeight.Bold))
        }
        // Stats live on the rail, off the picture.
        Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
            Column(Modifier.verticalScroll(rememberScrollState())) { DeviceStatRows(s) }
        }
        if (AppConfig.debug) {
            val overlay = com.dimbacast.dimbacast.ui.common.LocalOverlay.current
            ConsoleButton(Modifier.fillMaxWidth(), height = 44f, onTap = { showTelemetry(overlay, s) }) {
                Text("TELEMETRY", style = AppText.display(r.fs(14)), maxLines = 1)
            }
            Spacer(Modifier.height(r.dp(6)))
        }
        ConsoleButton(Modifier.fillMaxWidth(), height = 48f, onTap = onCollapse) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Filled.FullscreenExit, null, modifier = Modifier.size(r.dp(20)))
                Spacer(Modifier.width(r.dp(4)))
                Text("COLLAPSE", style = AppText.display(r.fs(15)), maxLines = 1)
            }
        }
    }
}
