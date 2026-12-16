package com.dimbacast.dimbacast.services

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.math.abs

/** How well the network is coping with the video being produced. */
enum class HealthLevel { MEASURING, OFFLINE, STRUGGLING, GOOD, EXCELLENT }

/** [ratio] = network capacity / video workload (both in kbps); 0 while there is nothing to compare yet. */
data class StreamHealth(val level: HealthLevel = HealthLevel.MEASURING, val ratio: Double = 0.0)

/** One second of frame-level work, as reported by the encoder. */
data class FrameTelemetry(
    val fps: Int = 0,
    val keyFrames: Int = 0,
    val keyBytes: Long = 0,
    val framesSent: Int = 0,
    val droppedByCap: Int = 0,
    val maxFrameBytes: Long = 0,
    val totalFrames: Long = 0,
    val totalBytes: Long = 0,
    val totalKeyFrames: Long = 0,
    val totalKeyBytes: Long = 0,
    val totalSent: Long = 0,
    val totalDroppedByCap: Long = 0,
    val uptimeMs: Long = 0,
    /** Encoder kbps / network kbps / fps for the last [HISTORY] seconds, oldest first (sparklines). */
    val fpsHistory: List<Int> = emptyList(),
    val encoderKbpsHistory: List<Int> = emptyList(),
    val networkKbpsHistory: List<Int> = emptyList(),
) {
    val avgFps: Double get() = if (uptimeMs <= 0) 0.0 else totalFrames * 1000.0 / uptimeMs
    val avgFrameKb: Double get() = if (totalFrames == 0L) 0.0 else totalBytes / 1024.0 / totalFrames
    val avgKeyFrameKb: Double get() = if (totalKeyFrames == 0L) 0.0 else totalKeyBytes / 1024.0 / totalKeyFrames
    val avgDeltaFrameKb: Double
        get() { val n = totalFrames - totalKeyFrames; return if (n <= 0) 0.0 else (totalBytes - totalKeyBytes) / 1024.0 / n }
    val maxFrameKb: Double get() = maxFrameBytes / 1024.0
    val totalMb: Double get() = totalBytes / 1024.0 / 1024.0
    val dropShare: Double get() = if (totalSent + totalDroppedByCap == 0L) 0.0 else totalDroppedByCap * 100.0 / (totalSent + totalDroppedByCap)

    companion object { const val HISTORY = 60 }
}

/** Numbers the native encoder reports through the data stream. */
class EncoderStats {
    private val _frames = MutableStateFlow(FrameTelemetry())

    /** Frame-level telemetry for the debug sheet. */
    val frames: StateFlow<FrameTelemetry> = _frames.asStateFlow()
    val audioEncodedKbps = MutableStateFlow(0)

    /** The server's estimate of what the uplink can carry, in kbps (0 until the first estimate). */
    val uplinkKbps = MutableStateFlow(0)
    private val _health = MutableStateFlow(StreamHealth())

    /**
     * Stream health = uplink capacity / video workload. Below [STRUGGLING_BELOW] the network cannot carry
     * what is being produced; around 1 it just keeps up; above [EXCELLENT_ABOVE] there is headroom.
     */
    val health: StateFlow<StreamHealth> = _health.asStateFlow()
    private val workloadSamples = ArrayDeque<Int>()
    private var pendingLevel: HealthLevel? = null
    private var pendingCount = 0
    val nominalBitrate = MutableStateFlow(0)
    val audioAlive = MutableStateFlow(false)

    val bitrate = MutableStateFlow(0)
    val canStart = MutableStateFlow(false)
    val codec = MutableStateFlow("UNKNOWN")
    val res = MutableStateFlow("")
    val supported = MutableStateFlow("")
    val available = MutableStateFlow("")
    val encoderKbps = MutableStateFlow(0)
    val networkVideoKbps = MutableStateFlow(0)
    val audioCapKbps = MutableStateFlow(0)
    val networkAudioKbps = MutableStateFlow(0)
    val selectedBitrate = MutableStateFlow(0)
    val currentRS = MutableStateFlow(20)
    val replay = MutableStateFlow(0)
    val isLocalReplaying = MutableStateFlow(false)

    /** True while a snapshot is being written; flips to false when saved. */
    val eventSaved = MutableStateFlow(false)

    /** Recomputed once per encoder report. A new level must hold for [CONFIRM_SECONDS] before it is shown, so the indicator does not flicker. */
    private fun updateHealth() {
        workloadSamples.addLast(encoderKbps.value)
        while (workloadSamples.size > WORKLOAD_WINDOW) workloadSamples.removeFirst()
        val workload = workloadSamples.average()
        val uplink = uplinkKbps.value
        val ratio = if (uplink > 0 && workload > 0) uplink / workload else 0.0
        val target = when {
            !canStart.value -> HealthLevel.OFFLINE
            ratio <= 0.0 -> HealthLevel.MEASURING
            ratio < STRUGGLING_BELOW -> HealthLevel.STRUGGLING
            ratio <= EXCELLENT_ABOVE -> HealthLevel.GOOD
            else -> HealthLevel.EXCELLENT
        }
        val shown = _health.value.level
        if (target == shown || target == HealthLevel.OFFLINE || target == HealthLevel.MEASURING) {
            pendingLevel = null; pendingCount = 0
            _health.value = StreamHealth(target, ratio)
            return
        }
        if (pendingLevel == target) pendingCount++ else { pendingLevel = target; pendingCount = 1 }
        // Bad news is shown faster than good news.
        val needed = if (target == HealthLevel.STRUGGLING) 2 else CONFIRM_SECONDS
        if (pendingCount >= needed) { pendingLevel = null; pendingCount = 0; _health.value = StreamHealth(target, ratio) }
        else _health.value = StreamHealth(shown, ratio)
    }

    private fun applyFrames(d: Map<String, Any?>) {
        fun l(k: String) = (d[k] as? Number)?.toLong() ?: 0L
        val prev = _frames.value
        fun hist(old: List<Int>, v: Int) = (old + v).takeLast(FrameTelemetry.HISTORY)
        _frames.value = FrameTelemetry(
            fps = l("t_fps").toInt(), keyFrames = l("t_key_frames").toInt(), keyBytes = l("t_key_bytes"),
            framesSent = l("t_frames_sent").toInt(), droppedByCap = l("t_frames_dropped_cap").toInt(),
            maxFrameBytes = l("t_max_frame_bytes"), totalFrames = l("t_total_frames"), totalBytes = l("t_total_bytes"),
            totalKeyFrames = l("t_total_key_frames"), totalKeyBytes = l("t_total_key_bytes"),
            totalSent = l("t_total_sent"), totalDroppedByCap = l("t_total_dropped_cap"), uptimeMs = l("t_uptime_ms"),
            fpsHistory = hist(prev.fpsHistory, l("t_fps").toInt()),
            encoderKbpsHistory = hist(prev.encoderKbpsHistory, encoderKbps.value),
            networkKbpsHistory = hist(prev.networkKbpsHistory, networkVideoKbps.value),
        )
    }

    fun apply(d: Map<String, Any?>) {
        fun i(k: String): Int? = (d[k] as? Number)?.toInt()
        if (d.containsKey("uplink_kbps")) i("uplink_kbps")?.let { uplinkKbps.value = it }
        if (d.containsKey("audio_encoded_kbps")) i("audio_encoded_kbps")?.let { audioEncodedKbps.value = it }
        if (d.containsKey("audio_alive")) (d["audio_alive"] as? Boolean)?.let { audioAlive.value = it }
        if (d.containsKey("nominalBitrate")) i("nominalBitrate")?.let { nominalBitrate.value = it }
        if (d.containsKey("bitrate")) i("bitrate")?.let { bitrate.value = it }
        if (d.containsKey("alive")) (d["alive"] as? Boolean)?.let { canStart.value = it }
        if (d.containsKey("codec")) (d["codec"] as? String)?.let { codec.value = it }
        if (d.containsKey("res")) (d["res"] as? String)?.let { res.value = it }
        if (d.containsKey("supported")) (d["supported"] as? String)?.let { supported.value = it }
        if (d.containsKey("available")) (d["available"] as? String)?.let { available.value = it }
        if (d.containsKey("encoder_kbps")) i("encoder_kbps")?.let { encoderKbps.value = it }
        if (d.containsKey("network_kbps")) i("network_kbps")?.let { networkVideoKbps.value = it }
        if (d.containsKey("audio_capture_kbps")) i("audio_capture_kbps")?.let { audioCapKbps.value = it }
        if (d.containsKey("audio_network_kbps")) i("audio_network_kbps")?.let { networkAudioKbps.value = it }
        if (d.containsKey("localReplay")) (d["localReplay"] as? Boolean)?.let { isLocalReplaying.value = it }
        if (d.containsKey("currentRS")) i("currentRS")?.let { currentRS.value = it }
        if (d.containsKey("replay")) i("replay")?.let { replay.value = it }
        if (d.containsKey("eventSaved")) (d["eventSaved"] as? Boolean)?.let { eventSaved.value = it }
        if (d.containsKey("selectedBitrate")) i("selectedBitrate")?.let { selectedBitrate.value = it }
        if (d.containsKey("eventSaveOk")) {
            com.dimbacast.dimbacast.core.AppToast.show(
                if (d["eventSaveOk"] == true) "Event saved on this phone" else "Nothing to save yet. Try again in a moment.",
            )
        }
        if (d.containsKey("t_fps")) applyFrames(d)
        if (d.containsKey("encoder_kbps")) updateHealth()
    }

    /** "1080p" from "1920X1080". */
    val resolutionLabel: String
        get() {
            val v = res.value
            if (v.isEmpty()) return ""
            val h = v.split('x', 'X').last().toIntOrNull() ?: 0
            if (h == 0) return ""
            // Encoders align height to 16 (1080 -> 1088); show the standard name.
            for (std in listOf(480, 720, 1080, 1440, 2160)) if (abs(h - std) <= 16) return "${std}p"
            return "${h}p"
        }

    /** Upload in Mbps, from what the encoder actually sent. */
    val uploadMbps: Double get() = networkVideoKbps.value / 1000.0

    companion object {
        /** Below this the uplink cannot carry the video being produced. */
        const val STRUGGLING_BELOW = 0.95
        /** Above this there is headroom. Between the two the link just keeps up. */
        const val EXCELLENT_ABOVE = 1.05
        private const val WORKLOAD_WINDOW = 5     // seconds averaged for the workload
        private const val CONFIRM_SECONDS = 3
    }
}
