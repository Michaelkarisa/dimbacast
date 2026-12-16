package com.dimbacast.dimbacast.stream

import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/*
 * Android side of the server's "manage net" socket (TCP 5003). See
 * `manage/mod.rs` in arena-stream-rs for the server half and the full protocol.
 *
 *  • While this device is NOT live, it sends the server one IDR frame every
 *    ~10 s ([ManageNetClient]). The server times the transfer, averages the
 *    speeds of all standby cameras to estimate the live camera's uplink, and
 *    tells the live camera to cap its frame rate when that estimate drops.
 *  • While this device IS live, it obeys those `cap_fps` messages by leaving
 *    some frames out of the network stream ([FrameSkipGate]).
 */

/** Frame-rate cap as sent by the server. `skipFrames` are 0-based indices within each
 *  `groupSize`-frame group; index 0 is the IDR and the last index is never listed. */
data class FrameCap(val fps: Int, val baseFps: Int, val groupSize: Int, val skipFrames: IntArray) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (javaClass != other?.javaClass) return false

        other as FrameCap

        if (fps != other.fps) return false
        if (baseFps != other.baseFps) return false
        if (groupSize != other.groupSize) return false
        if (!skipFrames.contentEquals(other.skipFrames)) return false

        return true
    }

    override fun hashCode(): Int {
        var result = fps
        result = 31 * result + baseFps
        result = 31 * result + groupSize
        result = 31 * result + skipFrames.contentHashCode()
        return result
    }
}

/**
 * Decides, frame by frame and in encode order, which frames the network path leaves out
 * to honour the server's cap. Only the encoder thread calls [shouldSend]; [setCap] may be
 * called from any thread.
 *
 * Rules (from the spec):
 *  • Dropped frames are spread out, never adjacent, never an IDR.
 *  • Only frames that nothing else references may be dropped ([droppable]) — dropping a
 *    referenced P-frame would corrupt every frame after it until the next IDR. The encoder
 *    is configured for temporal layering ("android.generic.2") so every other frame is such
 *    a non-reference frame; the server's target positions are therefore shifted onto the
 *    nearest odd index when [layered] is true (e.g. 27 fps: server `[1,14,28]` → `[1,13,27]`).
 *  • A target that lands on a non-droppable frame is carried over to the next droppable
 *    frame in the same group (but never the group's last frame).
 *
 * Only the network path is affected: the local preview and replay buffer keep every frame.
 */
class FrameSkipGate(private val layered: Boolean) {
    private class Plan(val groupSize: Int, val skip: BooleanArray)

    @Volatile private var plan: Plan? = null

    // Encoder-thread-only state.
    private var pos = 0
    private var lastDropped = false
    private var owed = false
    private var unmetInPlan = 0

    /** True while a cap is active (lets the caller skip the droppable-frame scan otherwise). */
    val isCapping: Boolean get() = plan != null

    fun setCap(cap: FrameCap?) {
        if (cap == null || cap.fps >= cap.baseFps || cap.skipFrames.isEmpty() || cap.groupSize < 4) {
            plan = null
            return
        }
        val n = cap.groupSize
        val targets = HashSet<Int>()
        for (raw in cap.skipFrames.sorted()) {
            var t = raw.coerceIn(1, n - 2)
            if (layered && t % 2 == 0) {
                t = when {
                    t - 1 >= 1 && (t - 1) !in targets -> t - 1
                    t + 1 <= n - 2 && (t + 1) !in targets -> t + 1
                    else -> t
                }
            }
            targets.add(t)
        }
        val skip = BooleanArray(n).also { arr -> targets.forEach { arr[it] = true } }
        unmetInPlan = 0
        plan = Plan(n, skip)
    }

    /**
     * Call once per encoded frame, in output order. Returns false if this frame must NOT be
     * sent. [droppable] is evaluated lazily, only while a cap is active and the frame is a
     * candidate — see [isDroppableH264].
     */
    fun shouldSend(isKey: Boolean, droppable: () -> Boolean): Boolean {
        val p = plan
        val groupSize = p?.groupSize ?: 30
        pos = if (isKey) 0 else (pos + 1) % groupSize
        if (isKey || pos == 0) owed = false
        if (p == null || isKey || pos == 0) {
            lastDropped = false
            return true
        }

        val wanted = p.skip[pos] || (owed && pos <= groupSize - 2)
        var drop = false
        if (wanted && !lastDropped && pos <= groupSize - 2) {
            drop = droppable()
        }
        if (drop) {
            owed = false
        } else if (p.skip[pos]) {
            owed = true
            if (++unmetInPlan == 1) {
                ArenaLogger.d("FrameSkipGate: target frame $pos not droppable — carrying over")
            }
        } else if (pos >= groupSize - 2) {
            owed = false
        }
        lastDropped = drop
        return !drop
    }
}

/**
 * True if this H.264 access unit (Annex-B, first [length] bytes of [data]) is a non-IDR
 * slice with `nal_ref_idc == 0`, i.e. no other frame uses it as a reference and it can be
 * discarded without damaging the frames that follow.
 */
fun isDroppableH264(data: ByteArray, length: Int): Boolean {
    val end = minOf(length, data.size)
    var i = 0
    while (i + 3 < end) {
        if (data[i].toInt() == 0 && data[i + 1].toInt() == 0 && data[i + 2].toInt() == 1) {
            val header = data[i + 3].toInt()
            val type = header and 0x1F
            val refIdc = (header shr 5) and 3
            when (type) {
                5 -> return false                 // IDR
                1 -> return refIdc == 0           // all slices of a frame share nal_ref_idc
                // SEI / AUD / SPS / PPS etc.: keep scanning for the slice
            }
            i += 3
        } else i++
    }
    return false
}

/**
 * Persistent connection to the server's manage-net socket: registers this device, sends an
 * IDR probe every [PROBE_INTERVAL_MS] while not live, and delivers `cap_fps` messages to
 * [onFpsCap]. Reconnects with backoff. All network work happens on its own threads.
 */
class ManageNetClient(
    private val host: () -> String,
    private val streamKey: () -> String,
    private val isLive: () -> Boolean,
    /** Most recent IDR access unit, or null if none has been encoded yet. */
    private val latestIdr: () -> ByteArray?,
    /** Ask the encoder for a fresh IDR (used when [latestIdr] is still null). */
    private val requestKeyframe: () -> Unit,
    private val onFpsCap: (FrameCap) -> Unit,
    /** Estimated uplink of the LIVE camera in kbps (server -> this device). Drives encoder bitrate. */
    private val onUplinkEstimate: (Int) -> Unit = {}
) {
    companion object {
        const val PORT = 5003
        const val PROBE_INTERVAL_MS = 10_000L
        private const val CONNECT_TIMEOUT_MS = 5_000
        private const val MIN_PROBE_BYTES = 1024          // server rejects smaller probes
        private const val MAX_PROBE_BYTES = 4 * 1024 * 1024
        private const val RECONNECT_BASE_MS = 1_000L
        private const val RECONNECT_MAX_MS = 15_000L
    }

    private val running = AtomicBoolean(false)
    private var worker: Thread? = null
    private val wake = Semaphore(0)
    private val probeRequested = AtomicBoolean(false)
    @Volatile private var socket: Socket? = null

    fun start() {
        if (!running.compareAndSet(false, true)) return
        worker = Thread({ runLoop() }, "ManageNet").apply { isDaemon = true; start() }
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        try { socket?.close() } catch (_: Exception) {}
        wake.release()
        worker = null
    }

    /** Server-triggered or manual probe: sends one now instead of waiting for the timer. */
    fun probeNow() { probeRequested.set(true); wake.release() }

    private fun runLoop() {
        var backoff = RECONNECT_BASE_MS
        while (running.get()) {
            val h = host(); val key = streamKey()
            if (h.isEmpty() || key.isEmpty()) { sleepOrWake(1_000); continue }
            var s: Socket? = null
            try {
                s = Socket().apply {
                    tcpNoDelay = true
                    connect(InetSocketAddress(h, PORT), CONNECT_TIMEOUT_MS)
                    soTimeout = 0
                }
                socket = s
                val out = s.getOutputStream()
                send(out, JSONObject().put("action", "register").put("matchId", key).toString() + "\n")
                backoff = RECONNECT_BASE_MS
                ArenaLogger.i("manageNet: connected", mapOf("host" to h, "port" to PORT))

                val connection = s
                val reader = Thread({ readLoop(connection) }, "ManageNetRx").apply { isDaemon = true; start() }

                var nextProbeAt = System.currentTimeMillis() + PROBE_INTERVAL_MS
                while (running.get() && !connection.isClosed && reader.isAlive) {
                    val wait = nextProbeAt - System.currentTimeMillis()
                    if (!probeRequested.get() && wait > 0) wake.tryAcquire(minOf(wait, 1_000L), TimeUnit.MILLISECONDS)
                    val forced = probeRequested.getAndSet(false)
                    if (forced || System.currentTimeMillis() >= nextProbeAt) {
                        nextProbeAt = System.currentTimeMillis() + PROBE_INTERVAL_MS
                        sendProbe(out, key)
                    }
                }
            } catch (e: Exception) {
                if (running.get()) ArenaLogger.w("manageNet: connection failed/lost", e)
            } finally {
                try { s?.close() } catch (_: Exception) {}
                socket = null
            }
            if (running.get()) { sleepOrWake(backoff); backoff = (backoff * 2).coerceAtMost(RECONNECT_MAX_MS) }
        }
    }

    private fun sendProbe(out: java.io.OutputStream, key: String) {
        // The live camera's uplink is for the live stream; the server ignores its probes anyway.
        if (isLive()) return
        var idr = latestIdr()
        if (idr == null) {
            requestKeyframe()
            ArenaLogger.d("manageNet: no IDR encoded yet — requested one, will probe next cycle")
            return
        }
        if (idr.size > MAX_PROBE_BYTES) {
            ArenaLogger.w("manageNet: IDR of ${idr.size} bytes exceeds probe limit — skipping")
            return
        }
        // A tiny IDR (e.g. static scene at low resolution) would be rejected by the server,
        // which treats it as a protocol error and hangs up. Pad with zero bytes — trailing
        // zeros are valid Annex-B filler and the probe payload is never decoded.
        if (idr.size < MIN_PROBE_BYTES) idr = idr.copyOf(MIN_PROBE_BYTES)

        val header = JSONObject().put("action", "probe").put("matchId", key).put("bytes", idr.size).toString() + "\n"
        synchronized(out) {
            out.write(header.toByteArray(Charsets.UTF_8))
            out.flush()
            out.write(idr)
            out.flush()
        }
        ArenaLogger.d("manageNet: probe sent", mapOf("bytes" to idr.size))
    }

    private fun send(out: java.io.OutputStream, line: String) {
        synchronized(out) { out.write(line.toByteArray(Charsets.UTF_8)); out.flush() }
    }

    private fun readLoop(s: Socket) {
        try {
            val reader = BufferedReader(InputStreamReader(s.getInputStream(), Charsets.UTF_8))
            while (running.get()) {
                val line = reader.readLine() ?: break
                if (!line.startsWith("{")) continue
                handleServerLine(line)
            }
        } catch (e: Exception) {
            if (running.get() && !s.isClosed) ArenaLogger.w("manageNet: read error", e)
        } finally {
            try { s.close() } catch (_: Exception) {}
        }
    }

    private fun handleServerLine(line: String) {
        try {
            val msg = JSONObject(line)
            when (msg.optString("event")) {
                "cap_fps" -> {
                    val arr = msg.optJSONArray("skip_frames")
                    val skip = IntArray(arr?.length() ?: 0) { arr!!.getInt(it) }
                    val cap = FrameCap(
                        fps = msg.getInt("fps"),
                        baseFps = msg.optInt("base_fps", 30),
                        groupSize = msg.optInt("group_size", 30),
                        skipFrames = skip
                    )
                    ArenaLogger.i("manageNet: fps cap from server", mapOf(
                        "fps" to cap.fps, "skip" to skip.joinToString(","),
                        "dropPercent" to msg.optDouble("drop_percent", 0.0)))
                    onFpsCap(cap)
                    // Optional: the same message may carry the estimate that produced the cap.
                    val est = msg.optDouble("est_kbps", -1.0)
                    if (est > 0) onUplinkEstimate(est.toInt())
                }
                // Sent by the server whenever its live-uplink estimate changes (also when no
                // frame cap is needed), so the bitrate can recover after a cap is lifted.
                "uplink" -> {
                    val kbps = msg.optDouble("kbps", -1.0)
                    if (kbps > 0) {
                        ArenaLogger.d("manageNet: uplink estimate", mapOf("kbps" to kbps))
                        onUplinkEstimate(kbps.toInt())
                    }
                }
                "registered" -> ArenaLogger.d("manageNet: registered", mapOf("role" to msg.optString("role")))
                "probe_ack"  -> ArenaLogger.d("manageNet: probe ack", mapOf(
                    "kbps" to msg.optDouble("kbps", 0.0), "used" to msg.optBoolean("used", false)))
            }
        } catch (e: Exception) {
            ArenaLogger.w("manageNet: bad server message: $line", e)
        }
    }

    private fun sleepOrWake(ms: Long) {
        try { wake.tryAcquire(ms, TimeUnit.MILLISECONDS) } catch (_: InterruptedException) {}
    }
}