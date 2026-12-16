package com.dimbacast.dimbacast.ui.camera

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableDoubleStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Fill
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.dp
import com.dimbacast.dimbacast.core.rs
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/**
 * Semicircular zoom dial drawn over the video feed (white-on-video palette). Dragging maps the angle on
 * the bottom semicircle directly to a zoom value; a tap animates to that angle; a fast drag keeps coasting.
 * [size] is a design-reference size, scaled once inside.
 */
@Composable
fun ZoomSlider(
    value: Double,
    min: Double,
    max: Double,
    onChanged: (Double) -> Unit,
    modifier: Modifier = Modifier,
    size: Float = 120f,
    enableMomentum: Boolean = true,
) {
    val r = rs()
    val dim = r.dp(size)
    val scope = rememberCoroutineScope()
    var zoom by remember { mutableDoubleStateOf(value.coerceIn(min, max)) }
    // Follow external changes (e.g. reset to 1x after a camera flip).

    class Drag { var lastNotify = 0L; var velocity = 0.0; var lastAngle = 0.0; var lastPanTime = 0L; var firstPan = true; var dragging = false; var animJob: Job? = null }
    val d = remember { Drag() }
    val currentOnChanged by androidx.compose.runtime.rememberUpdatedState(onChanged)
    // Follow external changes (e.g. reset to 1x after a camera flip), but never while a drag or a tap-glide is
    // in progress: the camera echoes back older, throttled values that would drag the dial backwards.
    androidx.compose.runtime.LaunchedEffect(value) {
        val busy = d.dragging || d.animJob?.isActive == true
        if (!busy && abs(value - zoom) > 0.01) zoom = value.coerceIn(min, max)
    }

    fun apply(newZoom: Double) {
        val c = newZoom.coerceIn(min, max)
        if (abs(c - zoom) < 0.001) return
        zoom = c
        val now = System.currentTimeMillis()
        if (now - d.lastNotify > 33) { d.lastNotify = now; currentOnChanged(zoom) }
    }

    fun angleToZoom(angle: Double) = min + ((angle - PI) / PI) * (max - min)
    fun normalize(a: Double): Double { var x = a; while (x < 0) x += 2 * PI; while (x >= 2 * PI) x -= 2 * PI; return x }
    fun delta(n: Double, o: Double): Double { var d = n - o; if (d > PI) d -= 2 * PI; if (d < -PI) d += 2 * PI; return d }

    Box(modifier.size(dim), contentAlignment = Alignment.Center) {
        Canvas(Modifier.size(dim)) { drawDial(zoom, min, max) }
        Box(
            Modifier.size(dim)
                .pointerInput(min, max) {
                    val sizePx = this.size.width.toFloat()
                    val cx = sizePx / 2; val cy = sizePx / 2
                    fun onSlider(p: Offset): Boolean {
                        val rad = sizePx / 2 - 8.dp.toPx()
                        val dx = p.x - cx; val dy = p.y - cy
                        if (abs(kotlin.math.sqrt(dx * dx + dy * dy) - rad) > 24.dp.toPx()) return false
                        var a = atan2(dy.toDouble(), dx.toDouble()); if (a < 0) a += 2 * PI
                        return a in PI..(2 * PI)
                    }
                    fun angleAt(p: Offset) = normalize(atan2((p.y - cy).toDouble(), (p.x - cx).toDouble()))
                    detectTapGestures(onTap = { p ->
                        if (onSlider(p)) {
                            val a = angleAt(p)
                            if (a in PI..(2 * PI)) {
                                d.animJob?.cancel()
                                val from = zoom; val to = angleToZoom(a).coerceIn(min, max)
                                d.animJob = scope.launch {
                                    // `this.value` is the animation progress 0..1. A bare `value` here would resolve to the
                                    // composable's own `value` parameter (a constant) and the dial would jump.
                                    Animatable(0f).animateTo(1f, tween(320, easing = FastOutSlowInEasing)) {
                                        apply(from + (to - from) * this.value)
                                    }
                                    apply(to)
                                    currentOnChanged(zoom)   // the last frame can fall inside the notify throttle
                                }
                            }
                        }
                    })
                }
                .pointerInput(min, max) {
                    val sizePx = this.size.width.toFloat()
                    val cx = sizePx / 2; val cy = sizePx / 2
                    detectDragGestures(
                        onDragStart = { p ->
                            val rad = sizePx / 2 - 8.dp.toPx()
                            val dx = p.x - cx; val dy = p.y - cy
                            var a = atan2(dy.toDouble(), dx.toDouble()); if (a < 0) a += 2 * PI
                            d.dragging = abs(kotlin.math.sqrt(dx * dx + dy * dy) - rad) <= 24.dp.toPx() && a in PI..(2 * PI)
                            if (d.dragging) {
                                d.animJob?.cancel(); d.firstPan = true; d.velocity = 0.0
                                d.lastAngle = normalize(atan2(dy.toDouble(), dx.toDouble())); d.lastPanTime = System.currentTimeMillis()
                            }
                        },
                        onDrag = { change, _ ->
                            if (!d.dragging) return@detectDragGestures
                            val p = change.position
                            val angle = normalize(atan2((p.y - cy).toDouble(), (p.x - cx).toDouble()))
                            if (angle < PI || angle > 2 * PI) return@detectDragGestures
                            val now = System.currentTimeMillis(); val ms = now - d.lastPanTime
                            if (ms > 0 && !d.firstPan) d.velocity = (delta(angle, d.lastAngle) * 1000 / ms) * 0.85
                            d.lastAngle = angle; d.lastPanTime = now; d.firstPan = false
                            apply(angleToZoom(angle))
                        },
                        onDragEnd = {
                            if (!d.dragging) return@detectDragGestures
                            d.dragging = false
                            if (enableMomentum && abs(d.velocity) > 0.3) {
                                val v = d.velocity
                                d.animJob?.cancel()
                                d.animJob = scope.launch {
                                    val steps = 50
                                    for (i in 1..steps) {
                                        delay(16)
                                        val progress = 1.0 - (1.0 - i / steps.toDouble()).let { it * it }  // decelerate
                                        apply(zoom + v * (1 - progress) * 0.016)
                                    }
                                    currentOnChanged(zoom)
                                }
                            } else currentOnChanged(zoom)
                        },
                    )
                },
        )
        Text(
            "${"%.1f".format(zoom)}x",
            style = TextStyle(color = Color.White, fontWeight = FontWeight.SemiBold),
            modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = dim * 0.4f),
        )
    }
}

private fun DrawScope.drawDial(current: Double, minV: Double, maxV: Double) {
    val c = Offset(size.width / 2, size.height / 2)
    val r = min(size.width, size.height) / 2 - 8.dp.toPx()
    val arcTopLeft = Offset(c.x - r, c.y - r)
    val arcSize = Size(r * 2, r * 2)
    val sw = 6.dp.toPx()

    drawArc(Color.White.copy(alpha = 0.5f), 180f, 180f, false, arcTopLeft, arcSize, style = Stroke(sw, cap = StrokeCap.Round))
    drawTicks(c, r)
    val norm = ((current - minV) / (maxV - minV)).coerceIn(0.0, 1.0)
    val active = norm * PI
    drawArc(Color.White, 180f, (norm * 180).toFloat(), false, arcTopLeft, arcSize, style = Stroke(sw, cap = StrokeCap.Round))

    val ta = PI + active
    val tx = c.x + r * cos(ta).toFloat()
    val ty = c.y + r * sin(ta).toFloat()
    drawCircle(Color.Black.copy(alpha = 0.3f), 8.dp.toPx(), Offset(tx + 1.dp.toPx(), ty + 1.dp.toPx()))
    drawCircle(Color.White, 8.dp.toPx(), Offset(tx, ty), style = Fill)
    drawCircle(Color.White.copy(alpha = 0.8f), 8.dp.toPx(), Offset(tx, ty), style = Stroke(2.dp.toPx()))
    drawCircle(Color.White.copy(alpha = 0.6f), 4.dp.toPx(), Offset(tx, ty))
}

private fun DrawScope.drawTicks(c: Offset, r: Float) {
    val n = 11
    for (i in 0 until n) {
        val a = PI + i * PI / (n - 1)
        val main = i % 2 == 0
        val center = i == n / 2
        val len = (if (center) 20 else if (main) 15 else 10).dp.toPx()
        val s = Offset(c.x + (r - len) * cos(a).toFloat(), c.y + (r - len) * sin(a).toFloat())
        val e = Offset(c.x + (r - 5.dp.toPx()) * cos(a).toFloat(), c.y + (r - 5.dp.toPx()) * sin(a).toFloat())
        if (center) drawLine(Color.White.copy(alpha = 0.8f), s, e, 2.5.dp.toPx(), StrokeCap.Round)
        else drawLine(Color.White.copy(alpha = 0.6f), s, e, 1.5.dp.toPx(), StrokeCap.Round)
    }
}
