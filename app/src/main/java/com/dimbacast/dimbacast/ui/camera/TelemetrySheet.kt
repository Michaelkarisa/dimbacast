package com.dimbacast.dimbacast.ui.camera

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.outlined.Analytics
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.dimbacast.dimbacast.core.App
import com.dimbacast.dimbacast.core.AppColors
import com.dimbacast.dimbacast.core.AppText
import com.dimbacast.dimbacast.core.rs
import com.dimbacast.dimbacast.services.FrameTelemetry
import com.dimbacast.dimbacast.services.StreamingService
import com.dimbacast.dimbacast.ui.common.BottomSheetDialog
import com.dimbacast.dimbacast.ui.common.ConsoleButton
import com.dimbacast.dimbacast.ui.common.OverlayController
import com.dimbacast.dimbacast.ui.common.value

/** Debug only: opens the telemetry sheet (the amount of work the encoder and network are doing). */
fun showTelemetry(overlay: OverlayController, s: StreamingService) {
    overlay.show { dismiss -> BottomSheetDialog(dismiss, maxWidthDp = 900) { TelemetrySheet(s, dismiss) } }
}

private val THERMAL = listOf("None", "Light", "Moderate", "Severe", "Critical", "Emergency", "Shutdown")

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun TelemetrySheet(s: StreamingService, onClose: () -> Unit) {
    val r = rs()
    val f = s.encoder.frames.value()
    val enc = s.encoder
    val encKbps = enc.encoderKbps.value(); val netKbps = enc.networkVideoKbps.value()
    val audioCap = enc.audioCapKbps.value(); val audioEnc = enc.audioEncodedKbps.value(); val audioNet = enc.networkAudioKbps.value()
    val codec = enc.codec.value(); val res = enc.res.value()
    val selected = enc.selectedBitrate.value(); val nominal = enc.nominalBitrate.value()
    val alive = enc.canStart.value(); val audioAlive = enc.audioAlive.value()
    val temp = s.device.temperature.value(); val battery = s.device.batteryLevel.value(); val net = s.device.networkType.value()
    val thermal by App.bridge.thermalStatus.collectAsState()
    val caps = s.deviceCaps.value()
    val ram = (caps["ram"] as? Number)?.toDouble()

    Column(Modifier.padding(horizontal = r.dp(14), vertical = r.dp(10))) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Outlined.Analytics, null, modifier = Modifier.size(r.dp(24)))
            Spacer(Modifier.width(r.dp(8)))
            Text("TELEMETRY (DEBUG)", style = AppText.display(r.fs(22)), modifier = Modifier.weight(1f))
            ConsoleButton(width = 44f, height = 44f, description = "Close", onTap = onClose) { Icon(Icons.Filled.Close, null, modifier = Modifier.size(r.dp(22))) }
        }
        Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState())) {
            Section("Video frames (encoder)") {
                Stat("Frames / s now", "${f.fps}")
                Stat("Frames / s average", "%.1f".format(f.avgFps))
                Stat("Avg frame size", "%.1f KB".format(f.avgFrameKb))
                Stat("Avg key frame", "%.1f KB".format(f.avgKeyFrameKb))
                Stat("Avg delta frame", "%.1f KB".format(f.avgDeltaFrameKb))
                Stat("Largest frame (1 s)", "%.1f KB".format(f.maxFrameKb))
                Stat("Key frames / s", "${f.keyFrames}")
                Stat("Key frames total", "${f.totalKeyFrames}")
                Stat("Frames encoded", "${f.totalFrames}")
                Stat("Data encoded", "%.2f MB".format(f.totalMb))
                Stat("Session time", formatTime(f.uptimeMs))
            }
            Spark("Frames per second (last ${FrameTelemetry.HISTORY} s)", f.fpsHistory, "fps")

            Section("Stream health") {
                val h = s.encoder.health.value()
                Stat("Health", h.level.name.lowercase())
                Stat("Uplink estimate", "${s.encoder.uplinkKbps.value()} kbps")
                Stat("Workload (5 s avg)", "$encKbps kbps now")
                Stat("Uplink / workload", if (h.ratio > 0) "%.2f".format(h.ratio) else "-")
                Stat("Struggling below", "%.2f".format(com.dimbacast.dimbacast.services.EncoderStats.STRUGGLING_BELOW))
                Stat("Excellent above", "%.2f".format(com.dimbacast.dimbacast.services.EncoderStats.EXCELLENT_ABOVE))
            }

            Section("Network (video)") {
                Stat("Frames sent / s", "${f.framesSent}")
                Stat("Frames sent total", "${f.totalSent}")
                Stat("Dropped by fps cap", "${f.totalDroppedByCap}  (%.1f%%)".format(f.dropShare))
                Stat("Encoder", "$encKbps kbps")
                Stat("On the wire", "$netKbps kbps")
                Stat("Wire / encoder", if (encKbps > 0) "%.0f%%".format(netKbps * 100.0 / encKbps) else "-")
                Stat("Target bitrate", "${selected / 1000} kbps")
                Stat("Nominal bitrate", "${nominal / 1000} kbps")
                Stat("Connection", if (alive) "connected" else "not connected")
            }
            Spark("Video kbps: encoder (solid) / network (faint)", f.encoderKbpsHistory, "kbps", f.networkKbpsHistory)

            Section("Audio") {
                Stat("Mic capture", "$audioCap kbps")
                Stat("AAC output", "$audioEnc kbps")
                Stat("On the wire", "$audioNet kbps")
                Stat("Connection", if (audioAlive) "connected" else "not connected")
            }

            Section("Pipeline") {
                Stat("Codec", codec)
                Stat("Resolution", res.ifEmpty { "-" })
                Stat("Replay buffer", "${enc.replay.value()} s")
                Stat("Rate step", "${enc.currentRS.value()}")
            }

            Section("This phone") {
                Stat("Battery temp", "%.1f °C".format(temp))
                Stat("Thermal state", THERMAL.getOrElse(thermal) { "$thermal" })
                Stat("Battery", "$battery%")
                Stat("Network", net)
                Stat("RAM", ram?.let { "%.1f GB".format(it) } ?: "-")
            }
            Spacer(Modifier.height(r.dp(8)))
        }
    }
}

private fun formatTime(ms: Long): String {
    val sec = ms / 1000
    return "%d:%02d:%02d".format(sec / 3600, (sec / 60) % 60, sec % 60)
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Section(title: String, content: @Composable () -> Unit) {
    val r = rs()
    Spacer(Modifier.height(r.dp(10)))
    Text(title.uppercase(), style = AppText.display(r.fs(14), AppColors.textSecondary))
    Spacer(Modifier.height(r.dp(6)))
    FlowRow(horizontalArrangement = Arrangement.spacedBy(r.dp(8)), verticalArrangement = Arrangement.spacedBy(r.dp(8))) { content() }
}

@Composable
private fun Stat(label: String, value: String) {
    val r = rs()
    val shape = RoundedCornerShape(r.dp(12))
    Column(Modifier.width(r.dp(150)).clip(shape).background(AppColors.bg).border(1.dp, AppColors.border, shape).padding(horizontal = r.dp(10), vertical = r.dp(8))) {
        Text(value, style = AppText.display(r.fs(20), AppColors.textPrimary), maxLines = 1)
        Text(label, style = AppText.body(r.fs(12), AppColors.textSecondary, FontWeight.Medium), maxLines = 2)
    }
}

/** Tiny line chart. [second] is drawn fainter on the same scale. */
@Composable
private fun Spark(title: String, values: List<Int>, unit: String, second: List<Int>? = null) {
    val r = rs()
    Spacer(Modifier.height(r.dp(8)))
    Text(title, style = AppText.body(r.fs(12), AppColors.textSecondary, FontWeight.Medium))
    val top = maxOf(1, (values + (second ?: emptyList())).maxOrNull() ?: 1)
    Row(verticalAlignment = Alignment.Bottom) {
        Canvas(Modifier.weight(1f).height(r.dp(56)).clip(RoundedCornerShape(r.dp(8))).background(AppColors.bg)) {
            fun draw(list: List<Int>, color: Color, w: Float) {
                if (list.size < 2) return
                val path = Path()
                list.forEachIndexed { i, v ->
                    val x = size.width * i / (FrameTelemetry.HISTORY - 1).toFloat() + size.width * (FrameTelemetry.HISTORY - list.size) / (FrameTelemetry.HISTORY - 1).toFloat()
                    val y = size.height - size.height * v / top.toFloat()
                    if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
                }
                drawPath(path, color, style = Stroke(w))
            }
            second?.let { draw(it, AppColors.home.copy(alpha = 0.35f), 2.dp.toPx()) }
            draw(values, AppColors.home, 2.5f.dp.toPx())
        }
        Spacer(Modifier.width(r.dp(8)))
        Text("max $top $unit", style = AppText.body(r.fs(12), AppColors.textSecondary))
    }
}
