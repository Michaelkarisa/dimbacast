package com.dimbacast.dimbacast.stream

/**
 * Turns the server's uplink estimate (kbps, from manage-net) into a video encoder bitrate.
 *
 *     target = (uplinkKbps - audioReserveKbps) * safetyFactor
 *
 * e.g. 2000 kbps uplink -> (2000 - 150) * 0.8 = 1480 kbps for the video encoder
 * (150 kbps = the AAC audio bitrate, see AudioConfig.DEFAULT_BITRATE_BPS).
 *
 * This works alongside [FrameSkipGate]: frame drops are the fast, network-only reaction;
 * this is the slower reaction that makes the encoder itself produce less data.
 *
 * Behaviour
 *  • Only acts while this device is live. Standby cameras keep the nominal bitrate because
 *    their IDR frames are the manage-net probe payload — a shrunken IDR would distort the
 *    server's speed measurement.
 *  • Never goes above the nominal bitrate chosen for the resolution, and never below [minBps].
 *  • Reduces immediately (when the target is at least 5 % below the current bitrate) but
 *    raises slowly: at most +25 % per [UP_INTERVAL_MS], and only when the target is 10 %
 *    or more above the current bitrate. This avoids oscillation around the link limit.
 *  • [tick] re-evaluates against the last estimate, so the ramp-up continues even if the
 *    server only sends an estimate when it changes.
 *
 * [apply] must push the bitrate to the running MediaCodec and return true on success.
 * All methods are thread-safe (manage-net, encoder and bridge threads all call in).
 */
class UplinkBitrateController(
    private val nominalBps: () -> Int,
    private val apply: (Int) -> Boolean,
    private val audioReserveKbps: Int = AUDIO_RESERVE_KBPS,
    private val safetyFactor: Double = SAFETY_FACTOR,
    private val minBps: Int = MIN_BPS,
    private val clock: () -> Long = { System.currentTimeMillis() }
) {
    companion object {
        /** Follows the real AAC bitrate (AudioConfig), so the two can't drift apart. */
        const val AUDIO_RESERVE_KBPS = AudioConfig.DEFAULT_BITRATE_BPS / 1000
        const val SAFETY_FACTOR = 0.8
        const val MIN_BPS = 300_000

        private const val DOWN_THRESHOLD = 0.95
        private const val UP_THRESHOLD = 1.10
        private const val UP_STEP = 1.25
        private const val UP_INTERVAL_MS = 4_000L

        /** Raw target in bps, before clamping to [min, nominal]. Can be <= 0 on a very slow link. */
        fun rawTargetBps(estKbps: Int, audioReserveKbps: Int, safetyFactor: Double): Int =
            ((estKbps - audioReserveKbps) * safetyFactor * 1000.0).toInt()
    }

    private var estimateKbps = 0          // 0 = no estimate received yet
    private var currentBps = 0            // 0 = unknown, treated as nominal
    private var live = false
    private var lastRaiseMs = 0L

    /** Last uplink estimate from the server in kbps (what the network can carry); 0 until one arrives. */
    @Synchronized
    fun lastEstimateKbps(): Int = estimateKbps

    /** New uplink estimate from the server. */
    @Synchronized
    fun onEstimate(kbps: Int) {
        if (kbps <= 0) return
        estimateKbps = kbps
        evaluate()
    }

    /** Call about once a second (the encoder's stats timer is fine). Drives the ramp-up. */
    @Synchronized
    fun tick() = evaluate()

    @Synchronized
    fun setLive(isLive: Boolean) {
        if (live == isLive) return
        live = isLive
        if (isLive) {
            lastRaiseMs = 0L
            evaluate()                    // apply the last known estimate straight away
        } else {
            restoreNominal()              // standby cameras probe with full-size IDRs
        }
    }

    /**
     * A new encoder was created (it starts at the nominal bitrate), or the session ended.
     * Keeps the last estimate unless [clearEstimate] is true; the next [tick] re-applies it.
     */
    @Synchronized
    fun reset(clearEstimate: Boolean = false) {
        currentBps = nominalBps()
        lastRaiseMs = 0L
        if (clearEstimate) { estimateKbps = 0; live = false }
    }

    private fun restoreNominal() {
        val nominal = nominalBps()
        if (currentBps != nominal && apply(nominal)) {
            ArenaLogger.i("Bitrate restored to nominal", mapOf("bps" to nominal))
            currentBps = nominal
        }
    }

    private fun evaluate() {
        if (!live || estimateKbps <= 0) return
        val nominal = nominalBps()
        if (nominal <= 0) return
        val floor = minOf(minBps, nominal)
        val target = rawTargetBps(estimateKbps, audioReserveKbps, safetyFactor).coerceIn(floor, nominal)
        val cur = if (currentBps > 0) currentBps else nominal
        val now = clock()

        val next = when {
            target < cur * DOWN_THRESHOLD -> target
            (target > cur * UP_THRESHOLD || (target == nominal && cur < nominal)) &&
                    now - lastRaiseMs >= UP_INTERVAL_MS ->
                minOf(target, (cur * UP_STEP).toInt())
            else -> return
        }
        if (next == cur) return
        if (apply(next)) {
            ArenaLogger.i("Encoder bitrate adapted", mapOf(
                "uplinkKbps" to estimateKbps, "fromBps" to cur, "toBps" to next, "targetBps" to target))
            currentBps = next
            if (next > cur) lastRaiseMs = now
        }
    }
}