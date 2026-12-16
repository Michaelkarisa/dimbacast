package com.dimbacast.dimbacast.stream

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.util.LruCache
import android.util.Size
import android.view.Surface
import androidx.core.app.ActivityCompat
import java.io.DataOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketException
import java.security.SecureRandom
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedDeque
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import timber.log.Timber
import kotlin.collections.mutableListOf
import kotlin.math.abs
import kotlin.math.ln

// SrtpProfile, ConnectionState, SrtpSession defined in Shared.kt

enum class H264FrameType { SPS, PPS, IDR, P_FRAME, B_FRAME, UNKNOWN, INVALID }

// ===== CONFIGURATION =====
data class StreamConfig(
    // Default streaming resolution is 1080p. The real resolution is chosen at start-up
    // by CameraPlugin.buildLadder(): the camera sizes that an H.264 encoder can ALSO
    // encode, ordered by closeness to the requested size. These two fields are only the
    // value used when no width/height is supplied at all.
    var videoWidth: Int = 800,
    var videoHeight: Int = 480,
    val videoBitrate: Int = 830_000,
    val videoFps: Int = 30,
    val mtu: Int = 1200,
    val srtpProfile: SrtpProfile = SrtpProfile.AES_GCM_128,
    val rtcpEnabled: Boolean = true,
    val reconnectAttempts: Int = 5,
    val reconnectDelayMs: Long = 2000,
    val healthCheckIntervalMs: Long = 5000,
    val metricsEnabled: Boolean = true,
    var enableDebugPreview: Boolean = true,
    // Last-resort default for initializeEncoderAsync() when no explicit list is supplied.
    val candidateResolutions: List<CodecSelector.ResolutionChoice> = listOf(
        CodecSelector.ResolutionChoice(1920, 1080)
    )

)

// ===== STRUCTURED LOGGING =====
object ArenaLogger {
    enum class Level { DEBUG, INFO, WARN, ERROR }
    fun log(level: Level, message: String, throwable: Throwable? = null, metadata: Map<String, Any> = emptyMap()) {
        val msg = "[${level.name}] [${System.currentTimeMillis()}] $message ${if (metadata.isNotEmpty()) "| meta: $metadata" else ""}"
        print(msg)
        when (level) {
            Level.DEBUG -> Timber.d(throwable, msg)
            Level.INFO  -> Timber.i(throwable, msg)
            Level.WARN  -> Timber.w(throwable, msg)
            Level.ERROR -> Timber.e(throwable, msg)
        }
    }
    fun d(msg: String, meta: Map<String, Any> = emptyMap()) = log(Level.DEBUG, msg, metadata = meta)
    fun i(msg: String, meta: Map<String, Any> = emptyMap()) = log(Level.INFO,  msg, metadata = meta)
    fun w(msg: String, t: Throwable? = null, meta: Map<String, Any> = emptyMap()) = log(Level.WARN, msg, t, meta)
    fun e(msg: String, t: Throwable? = null, meta: Map<String, Any> = emptyMap()) = log(Level.ERROR, msg, t, meta)
}

// ===== SUPPORTED RESOLUTION MODELS =====
/** One resolution that BOTH the camera can output AND an H.264 encoder can encode. */
data class SupportedResolution(
    val width: Int,
    val height: Int,
    val hardware: Boolean,      // best encoder for this size is hardware-accelerated
    val encoderName: String     // codec that would be used for this size
) {
    val label: String get() = when {
        height >= 2160 -> "4K"
        else           -> "${height}p"
    }
    fun toMap(): Map<String, Any> = mapOf(
        "w" to width, "h" to height, "res" to "${width}X${height}",
        "label" to label, "hardware" to hardware, "encoder" to encoderName
    )
}

/**
 * Result of intersecting camera output sizes with encoder capabilities for one camera.
 *  - cameraSizes: every (listed) size the camera can output
 *  - supported:   the subset an H.264 encoder can also encode (what the user can really pick)
 */
data class ResolutionSupport(
    val cameraSizes: List<CodecSelector.ResolutionChoice>,
    val supported: List<SupportedResolution>
)

// ===== CODEC SELECTOR =====
/**
 * Scans the device MediaCodec list at runtime and picks the best H.264 encoder.
 *
 * H.264/AVC ONLY — HEVC is intentionally excluded. HEVC hardware support, licensing,
 * and RTP/decoder interop vary a lot across manufacturers, so restricting to AVC
 * maximizes compatibility across receiving devices/players.
 *
 * Selection strategy: hardware-accelerated encoders are always tried before software
 * ones. For a given encoder, resolutions are tried in the order given (the caller passes
 * them closest-to-request first) and the first ones the encoder actually declares
 * support for (size, size+framerate, bitrate) are used.
 *
 * MediaCodecList is instantiated once (lazy) and shared across all lookups.
 */
object CodecSelector {

    private val codecList: MediaCodecList by lazy { MediaCodecList(MediaCodecList.REGULAR_CODECS) }

    data class ResolutionChoice(val width: Int, val height: Int)

    data class CodecChoice(
        val mimeType: String,
        val codecName: String,
        val isHardwareAccelerated: Boolean,
        val isHevc: Boolean, // always false now — kept so downstream code doesn't need to change shape
        val maxWidth: Int,
        val maxHeight: Int,
        val maxBitrate: Int,
    ) {
        val label: String get() =
            "H.264 (${if (isHardwareAccelerated) "HW" else "SW"}) — $codecName"
    }

    /**
     * Builds an ordered list of (encoder, resolution) candidates to actually try
     * initializing, in priority order:
     *   1. Hardware H.264 encoders, in the given resolution order
     *   2. Software H.264 encoders, in the given resolution order
     *
     * Every rejection is logged with its reason so a size never disappears silently.
     * Pass quiet = true when probing many sizes (e.g. building the supported list).
     */
    fun buildH264Candidates(
        candidateResolutions: List<ResolutionChoice>,
        bitrate: Int, fps: Int,
        quiet: Boolean = false
    ): List<Pair<CodecChoice, ResolutionChoice>> {
        fun dbg(m: String) { if (!quiet) ArenaLogger.d(m) }

        val avcInfos = codecList.codecInfos
            .filter { info ->
                info.isEncoder && info.supportedTypes.any {
                    it.equals(MediaFormat.MIMETYPE_VIDEO_AVC, ignoreCase = true)
                }
            }
            // Hardware encoders first — Boolean is Comparable in Kotlin, true > false
            .sortedByDescending { it.isHardwareAccelerated }

        val result = mutableListOf<Pair<CodecChoice, ResolutionChoice>>()
        for (info in avcInfos) {
            val caps = try {
                info.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC)
            } catch (e: Exception) {
                dbg("CodecSelector: skipped ${info.name} — ${e.message}")
                continue
            }
            val vidCaps = caps.videoCapabilities ?: run {
                dbg("CodecSelector: skipped ${info.name} — no video capabilities")
                continue
            }
            val isHw = info.isHardwareAccelerated

            for (res in candidateResolutions) {
                try {
                    if (!vidCaps.isSizeSupported(res.width, res.height)) {
                        dbg("CodecSelector: ${info.name} rejected ${res.width}x${res.height} — size not supported " +
                                "(alignW=${vidCaps.widthAlignment} alignH=${vidCaps.heightAlignment} " +
                                "w=${vidCaps.supportedWidths} h=${vidCaps.supportedHeights})")
                        continue
                    }
                    if (!vidCaps.areSizeAndRateSupported(res.width, res.height, fps.toDouble())) {
                        dbg("CodecSelector: ${info.name} rejected ${res.width}x${res.height} — ${fps}fps not supported")
                        continue
                    }
                    if (vidCaps.bitrateRange.upper < bitrate) {
                        dbg("CodecSelector: ${info.name} rejected ${res.width}x${res.height} — bitrate $bitrate > ${vidCaps.bitrateRange.upper}")
                        continue
                    }

                    val choice = CodecChoice(
                        mimeType              = MediaFormat.MIMETYPE_VIDEO_AVC,
                        codecName             = info.name,
                        isHardwareAccelerated = isHw,
                        isHevc                = false,
                        maxWidth              = vidCaps.supportedWidths.upper,
                        maxHeight             = vidCaps.supportedHeights.upper,
                        maxBitrate            = vidCaps.bitrateRange.upper
                    )
                    if (!quiet) ArenaLogger.d("CodecSelector candidate",
                        mapOf("codec" to info.name, "hw" to isHw, "w" to res.width, "h" to res.height))
                    result.add(choice to res)
                } catch (e: Exception) {
                    dbg("CodecSelector: ${info.name} rejected ${res.width}x${res.height} — ${e.message}")
                }
            }
        }

        if (!quiet) {
            if (result.isEmpty()) {
                ArenaLogger.w("CodecSelector: no H.264 encoder declared support for any candidate resolution")
            } else {
                val top = result.first()
                ArenaLogger.i("CodecSelector: top candidate ${top.first.label} @ ${top.second.width}x${top.second.height}")
            }
        }
        return result
    }

    /**
     * Returns (profile, level?) for the given H.264 encoder.
     * The level is the HIGHEST level the codec reports for the chosen profile — not a
     * hardcoded one — so 1080p/4K aren't blocked by an artificially low level
     * (e.g. Level 3.1 caps at 720p). Level is null if the codec reports none.
     */
    fun resolveProfileLevel(codecName: String, mimeType: String): Pair<Int, Int?>? {
        return try {
            val caps = codecList.codecInfos
                .firstOrNull { it.name == codecName }
                ?.getCapabilitiesForType(mimeType)
                ?: return null

            if (mimeType != MediaFormat.MIMETYPE_VIDEO_AVC) return null

            val hasHigh = caps.profileLevels.any {
                it.profile == MediaCodecInfo.CodecProfileLevel.AVCProfileHigh
            }
            val profile = if (hasHigh)
                MediaCodecInfo.CodecProfileLevel.AVCProfileHigh
            else
                MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline
            val level = caps.profileLevels
                .filter { it.profile == profile }
                .maxOfOrNull { it.level }
            Pair(profile, level)
        } catch (e: Exception) {
            ArenaLogger.w("resolveProfileLevel failed for $codecName", e); null
        }
    }
}

// ===== METRICS =====
class StreamMetrics(private val enabled: Boolean) {
    private val framesSent         = AtomicLong(0)
    private val bytesSent          = AtomicLong(0)
    private val packetsLost        = AtomicLong(0)
    private val rttMs              = AtomicLong(0)
    private val lastFrameTimestamp = AtomicLong(0)

    fun onFrameSent(size: Int) {
        if (!enabled) return
        framesSent.incrementAndGet(); bytesSent.addAndGet(size.toLong())
        lastFrameTimestamp.set(System.currentTimeMillis())
    }
    fun onPacketLost(count: Int) { if (enabled) packetsLost.addAndGet(count.toLong()) }
    fun updateRtt(rtt: Long)     { if (enabled) rttMs.set(rtt) }
    fun getStats(): Map<String, Any> = if (!enabled) emptyMap() else mapOf(
        "frames_sent" to framesSent.get(), "bytes_sent" to bytesSent.get(),
        "packets_lost" to packetsLost.get(), "rtt_ms" to rttMs.get(),
        "fps" to calculateFps(),
        "last_frame_age_ms" to (System.currentTimeMillis() - lastFrameTimestamp.get())
    )
    private fun calculateFps(): Double {
        val age = System.currentTimeMillis() - lastFrameTimestamp.get()
        return if (age in 1..4999) 1000.0 / age else 0.0
    }
    fun reset() { framesSent.set(0); bytesSent.set(0); packetsLost.set(0); rttMs.set(0); lastFrameTimestamp.set(0) }
}

// ===== RTP PACKET =====
// getBuffer() may hand back a recycled buffer that is larger than the bytes actually
// written into it (headroom is reserved for the SRTP auth tag). RtpPacket carries the
// real length everywhere so `data.size` (capacity) and `length` (valid bytes) can never
// be confused.
data class RtpPacket(val data: ByteArray, val length: Int)

// ===== FRAME CACHE =====
data class CachedFrame(
    val rtpPacket: RtpPacket,
    val frameType: H264FrameType,
    val presentationTimeUs: Long,
    val sequenceNumber: Int
)

class CriticalFrameCache(maxSize: Int = 150) {
    private val cache = LruCache<Int, CachedFrame>(maxSize)
    private val lock  = Any()
    fun put(seq: Int, frame: CachedFrame) = synchronized(lock) { cache.put(seq, frame) }
    fun get(seq: Int): CachedFrame? = cache.get(seq)
    fun clear() = cache.evictAll()
    fun size(): Int = cache.size()
}

// ===== RTCP HANDLER =====
/**
 * FIX #15 — PT parsed with and 0xFF (Byte is signed in Kotlin; 205 → -51 without the mask).
 * FIX #16 — FMT extracted from bits [4:0] of byte 0, not bits [7:3].
 * FIX #18 — NACK FCI starts at byte 12 (offset+4), not byte 16 (offset+8).
 */
class SelectiveRtcpHandler(
    private val frameCache: CriticalFrameCache,
    private val onRetransmit: (CachedFrame) -> Unit,
    private val onRequestKeyframe: () -> Unit,
    private val onRttUpdate: (rtt: Long) -> Unit
) {
    companion object {
        private const val RTCP_PT_NACK = 205; private const val RTCP_FMT_NACK = 1
        private const val RTCP_PT_PLI  = 206; private const val RTCP_FMT_PLI  = 1
        private const val RTCP_PT_SR   = 200
    }

    fun processPacket(data: ByteArray) {
        if (data.size < 8) return
        val pt  = data[1].toInt() and 0xFF
        val fmt = data[0].toInt() and 0x1F
        when {
            pt == RTCP_PT_NACK && fmt == RTCP_FMT_NACK -> handleNack(data)
            pt == RTCP_PT_PLI  && fmt == RTCP_FMT_PLI  -> onRequestKeyframe()
            pt == RTCP_PT_SR                            -> handleSenderReport(data)
        }
    }

    private fun handleNack(data: ByteArray) {
        // RFC 4585 FCI starts at byte 12 (fixed header=4, SSRC sender=4, SSRC media=4)
        val fciStart = 12
        val retransmit = mutableListOf<CachedFrame>()
        var pos = fciStart
        while (pos + 3 < data.size) {
            val pid = ((data[pos].toInt() and 0xFF) shl 8) or (data[pos + 1].toInt() and 0xFF)
            val blp = ((data[pos + 2].toInt() and 0xFF) shl 8) or (data[pos + 3].toInt() and 0xFF)
            pos += 4
            val lost = mutableListOf(pid)
            for (i in 0..15) if ((blp shr i) and 1 == 1) lost.add((pid + i + 1) and 0xFFFF)
            for (seq in lost) frameCache.get(seq)?.let { if (isCritical(it.frameType)) retransmit.add(it) }
        }
        if (retransmit.isNotEmpty()) retransmit.forEach { onRetransmit(it) } else onRequestKeyframe()
    }

    private fun handleSenderReport(data: ByteArray) {
        if (data.size < 24) return
        val ntpSeconds = ((data[8].toLong() and 0xFF) shl 24) or
                ((data[9].toLong() and 0xFF) shl 16) or
                ((data[10].toLong() and 0xFF) shl 8) or
                (data[11].toLong() and 0xFF)
        val unixMs = (ntpSeconds - 2208988800L) * 1000L
        val rtt    = (System.currentTimeMillis() - unixMs).coerceAtLeast(0)
        onRttUpdate(rtt)
    }

    private fun isCritical(t: H264FrameType) =
        t == H264FrameType.SPS || t == H264FrameType.PPS || t == H264FrameType.IDR
}

// ===== MAIN PLUGIN =====
class CameraPlugin(
    private val context: Context,
    private val textureRegistry: TextureRegistry,
    private val config: StreamConfig = StreamConfig()
) {
    companion object {
        private const val RTP_PAYLOAD_TYPE     = 96
        private const val RTP_HEADER_SIZE      = 12
        private const val RTCP_HEADER_SIZE     = 8
        private const val MAX_NALU_SIZE        = 2_000_000
        private const val DEBUG_QUEUE_CAPACITY = 60
        private const val BITRATE_REPORT_MS    = 1000L

        // Bitrate is scaled linearly with pixel count relative to a 1280x720 baseline
        // (config.videoBitrate is the 720p figure), then clamped to this range.
        private const val BASELINE_PIXELS      = 800L * 480L
        private const val MIN_VIDEO_BITRATE    = 900_000
        private const val MAX_VIDEO_BITRATE    = 25_000_000

        // Sizes below this are not offered to the user / probed (tiny legacy camera sizes).
        private const val MIN_LISTED_WIDTH     = 320
        private const val MIN_LISTED_HEIGHT    = 240

        // If the camera session fails for a candidate, try this many further candidates.
        private const val MAX_CAMERA_FALLBACKS = 3

        // The manage-net socket (TCP 5003) — probe + frame-rate-cap channel — lives in
        // ManageNet.kt (ManageNetClient / FrameSkipGate).

        // Only used if the camera can't be queried at all (see buildLadder). All sizes are
        // multiples of 16 in width so hardware encoders accept them (848 not 854 for 480p).
        private val STANDARD_FALLBACKS = listOf(
            CodecSelector.ResolutionChoice(1920, 1080),
            CodecSelector.ResolutionChoice(1280, 720),
            CodecSelector.ResolutionChoice(848, 480),
            CodecSelector.ResolutionChoice(640, 360)
        )

        /**
         * Parses the "quality" map sent from Dart: {"w": 854, "h": 480}.
         * Returns null if it isn't a map or either key is missing/invalid, meaning
         * "use StreamConfig defaults". Odd values are rounded up (H.264 needs even dimensions).
         * The value is only a REQUEST: the nearest size the camera and encoder both support is used.
         */
        fun parseQuality(raw: Any?): CodecSelector.ResolutionChoice? {
            val map = raw as? Map<*, *> ?: return null
            var w = (map["w"] as? Number)?.toInt() ?: return null
            var h = (map["h"] as? Number)?.toInt() ?: return null
            if (w % 2 != 0) w += 1
            if (h % 2 != 0) h += 1
            if (w !in 16..7680 || h !in 16..4320) return null
            return CodecSelector.ResolutionChoice(w, h)
        }
    }

    // ===== ENCODER STATE =====
    private var mediaCodecEncoder: MediaCodec? = null
    private var inputSurface: Surface? = null
    private var encoderThread: HandlerThread? = null
    private var encoderHandler: Handler? = null
    private var selectedCodec: CodecSelector.CodecChoice? = null
    // Actual resolution in use — updated once the encoder actually starts.
    @Volatile private var activeWidth: Int = config.videoWidth
    @Volatile private var activeHeight: Int = config.videoHeight
    // Codec config bytes (SPS/PPS) stored for out-of-band signalling.

    /** Bitrate the encoder is running at right now (changes with uplink adaptation). */
    @Volatile private var videoBitrate: Int = config.videoBitrate
    /** Bitrate chosen for this resolution at encoder start — the ceiling for adaptation. */
    @Volatile private var nominalBitrate: Int = config.videoBitrate
    @Volatile private var codecConfigData: ByteArray? = null

    // ===== NETWORK STATE =====
    private var networkThread: HandlerThread? = null
    private var networkHandler: Handler? = null
    private var udpSocket: DatagramSocket? = null
    private var rtcpSocket: DatagramSocket? = null
    private var remoteAddress: InetSocketAddress? = null
    private var srtpContext: ProductionSrtpContext? = null
    private var rtcpHandler: SelectiveRtcpHandler? = null
    private val connectionState  = AtomicReference(ConnectionState.DISCONNECTED)
    private val isNetworkRunning = AtomicBoolean(false)
    // Manage-net: while NOT live, sends the server an IDR every ~10 s so it can estimate the
    // live camera's uplink; while live, obeys the server's frame-rate cap by leaving frames
    // out of the network stream (see ManageNet.kt).
    private var manageNetClient: ManageNetClient? = null
    private var manageEvent: EventManager = EventManager(context)
    /** Most recent IDR access unit (exact size, no param sets) — the probe payload. */
    @Volatile private var lastIdr: ByteArray? = null
    /** Temporal layering is requested in buildVideoMediaFormat on API 29+; the gate shifts the
     *  server's skip positions onto the droppable (odd) frames when it is. */
    private val skipGate = FrameSkipGate(layered = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q)
    /** Frame drops (skipGate) react fast on the network path; this lowers what the encoder produces. */
    private val bitrateController = UplinkBitrateController(
        nominalBps = { nominalBitrate },
        apply = ::applyEncoderBitrate
    )

    // Decoupled network queue prevents blocking the encoder thread on udpSocket.send()
    private val networkPacketQueue = ArrayBlockingQueue<RtpPacket>(4096)

    // ===== ENCODER PIPELINE STATE =====
    private val isEncoderRunning   = AtomicBoolean(false)
    private val rtpSequence        = AtomicInteger(0)
    private val rtpTimestampOffset = AtomicLong(0)
    private val ssrc               = SecureRandom().nextInt() and 0x7FFFFFFF
    private val frameCache         = CriticalFrameCache(maxSize = 150)
    private val encoderBufferInfo  = MediaCodec.BufferInfo()
    private val bufferPool         = ArrayBlockingQueue<ByteArray>(config.mtu * 2)

    // ===== ENCODED PREVIEW TEXTURE =====
    private var debugDecoder: MediaCodec? = null
    private var debugSurface: Surface? = null
    private var debugTextureEntry: TextureRegistry.SurfaceTextureEntry? = null
    private var debugDecoderThread: HandlerThread? = null
    private var debugDecoderHandler: Handler? = null
    private var debugTextureId: Long = -1L
    private val debugDecoderBufferInfo = MediaCodec.BufferInfo()
    private val debugQueue             = ArrayBlockingQueue<EncodedFrame>(DEBUG_QUEUE_CAPACITY)

    // ===== BITRATE TRACKING =====
    private val encoderBytesThisSec = AtomicLong(0)

    // ── Debug telemetry: how much work the encoder is doing ──
    private val framesEncodedThisSec   = AtomicLong(0)   // access units produced by the encoder
    private val keyFramesThisSec       = AtomicLong(0)
    private val keyFrameBytesThisSec   = AtomicLong(0)
    private val framesSentThisSec      = AtomicLong(0)   // actually packetised to the network
    private val framesCapDroppedThisSec = AtomicLong(0)  // skipped by the manage-net fps cap
    private val maxFrameBytesThisSec   = AtomicLong(0)
    private val totalFramesEncoded     = AtomicLong(0)
    private val totalBytesEncoded      = AtomicLong(0)
    private val totalKeyFrames         = AtomicLong(0)
    private val totalKeyFrameBytes     = AtomicLong(0)
    private val totalFramesSent        = AtomicLong(0)
    private val totalFramesCapDropped  = AtomicLong(0)
    private val telemetryStartMs       = AtomicLong(0)
    private val networkBytesThisSec = AtomicLong(0)
    private val lastBitrateReportMs = AtomicLong(0)
    private val latestEncoderKbps   = AtomicLong(0)
    private val latestNetworkKbps   = AtomicLong(0)

    // ===== REPLAY =====
    private val videoReplayBuffer    = ReplayBuffer()
    private var videoReplayIterator: Iterator<EncodedFrame>? = null
    // Timestamp offset applied to replay frames so RTP timestamps are always
    // monotonically increasing relative to the live stream's last timestamp.
    @Volatile private var replayTimestampOffsetUs: Long = 0L
    @Volatile private var lastLiveTimestampUs:     Long = 0L  // updated every live frame
    @Volatile private var isLive   = false
    @Volatile private var isReplay = false

    // ===== LOCAL REPLAY (testing only) =====
    // Diverts the local debug/preview decoder feed from live encoder output to the
    // in-memory replay buffer, purely for local visual testing. Does NOT touch the
    // network path (RTP/SRTP) — that's what setReplay(true) is for.
    private val isLocalReplaying   = AtomicBoolean(false)
    private var localReplayThread: HandlerThread? = null
    private var localReplayHandler: Handler? = null

    // ===== SESSION INFO =====
    private var streamKey   = ""
    private var videoHost   = ""
    private var videoPort   = 0
    private var sessionData: Map<String, Any> = emptyMap()

    // ===== CAMERA =====
    @Volatile private var currentCameraHandle: CameraHandle? = null
    private val isSwitchingCamera = AtomicBoolean(false)

    // ===== MISC =====
    private val metrics  = StreamMetrics(config.metricsEnabled)
    private var encodingCallback: EncodingCallback? = null
    private val mainHandler  = Handler(Looper.getMainLooper())
    private val lastPacketSentTime   = AtomicLong(0)
    private val healthCheckScheduled = AtomicBoolean(false)

    // ===== CALLBACK INTERFACE =====
    interface EncodingCallback {
        fun onLogs(log: String)
        fun onEvents(data: Map<String, Any>)
        fun onError(error: String, recoverable: Boolean = true)
        fun onConnectionStateChanged(state: ConnectionState)
        fun onMetrics(stats: Map<String, Any>)
    }

    fun setEncodingCallback(cb: EncodingCallback?) { encodingCallback = cb }

    // ===== QUALITY / RESOLUTION HELPERS =====
    /**
     * Resolution the current warm (or warming) pipeline was *asked* for. Compared against
     * the quality sent with startCamera. Deliberately not activeWidth/activeHeight: if 1080p
     * was requested but the device used a nearby size, the warm pipeline is still the right
     * one for a repeat request of the same quality.
     */
    @Volatile private var warmRequestedRes: CodecSelector.ResolutionChoice? = null

    /** Cached camera ∩ encoder support, per camera facing. Device capabilities don't change at runtime. */
    private val supportCache = ConcurrentHashMap<CameraFacing, ResolutionSupport>()

    /**
     * Camera output sizes for [facing], and the subset an H.264 encoder can also encode.
     * Does MediaCodec/Camera2 queries, so call it off the main thread. Cached after first success.
     */
    private fun resolutionSupport(facing: CameraFacing): ResolutionSupport {
        supportCache[facing]?.let { return it }
        val support = try {
            val mgr  = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
            val lens = if (facing == CameraFacing.BACK)
                CameraCharacteristics.LENS_FACING_BACK else CameraCharacteristics.LENS_FACING_FRONT
            val id = mgr.cameraIdList.firstOrNull {
                mgr.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) == lens
            }
            val sizes = id?.let {
                mgr.getCameraCharacteristics(it)
                    .get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                    ?.getOutputSizes(SurfaceTexture::class.java)
            } ?: emptyArray()

            val cameraSizes = sizes
                .map { CodecSelector.ResolutionChoice(it.width, it.height) }
                .distinct()
                .filter { it.width >= MIN_LISTED_WIDTH && it.height >= MIN_LISTED_HEIGHT }
                .sortedByDescending { it.width.toLong() * it.height }

            val supported = cameraSizes.mapNotNull { res ->
                CodecSelector.buildH264Candidates(
                    listOf(res), bitrateFor(res), config.videoFps, quiet = true
                ).firstOrNull()?.let { (codec, _) ->
                    SupportedResolution(res.width, res.height, codec.isHardwareAccelerated, codec.codecName)
                }
            }
            ResolutionSupport(cameraSizes, supported)
        } catch (e: Exception) {
            ArenaLogger.w("resolutionSupport failed for $facing", e)
            return ResolutionSupport(emptyList(), emptyList())   // don't cache a failure
        }
        if (support.supported.isNotEmpty()) {
            supportCache[facing] = support
            ArenaLogger.i("Supported (camera ∩ encoder) for $facing", mapOf(
                "supported" to support.supported.joinToString { "${it.width}x${it.height}${if (it.hardware) "(hw)" else "(sw)"}" },
                "camera"    to support.cameraSizes.joinToString { "${it.width}x${it.height}" }
            ))
        }
        return support
    }

    /** Lower = closer. Area difference (log scale) plus a heavier penalty for aspect-ratio mismatch. */
    private fun closeness(res: CodecSelector.ResolutionChoice, req: CodecSelector.ResolutionChoice): Double {
        val areaDiff   = abs(ln((res.width.toDouble() * res.height) / (req.width.toDouble() * req.height)))
        val aspectDiff = abs(res.width.toDouble() / res.height - req.width.toDouble() / req.height)
        return areaDiff + 3.0 * aspectDiff
    }

    /**
     * Sizes supported by BOTH the camera and an H.264 encoder, ordered closest-first to the
     * request (e.g. 1280x719 -> 1280x720, 1955x1099 -> 1920x1080). null request -> closest to 1080p.
     * Does hardware queries on first call — call off the main thread.
     */
    private fun buildLadder(
        requested: CodecSelector.ResolutionChoice?,
        facing: CameraFacing = CameraFacing.BACK
    ): List<CodecSelector.ResolutionChoice> {
        var req = requested ?: CodecSelector.ResolutionChoice(config.videoWidth, config.videoHeight)
        // Camera sizes are landscape; normalise a portrait request so it compares correctly
        if (req.height > req.width) req = CodecSelector.ResolutionChoice(req.height, req.width)

        val supported = resolutionSupport(facing).supported
        if (supported.isEmpty()) {
            // Camera/encoder query failed: fall back to a fixed ladder rather than failing outright
            ArenaLogger.w("buildLadder: no camera∩encoder sizes — using fixed fallback ladder")
            return listOf(req) + STANDARD_FALLBACKS.filter { it != req }
        }
        val ladder = supported
            .map { CodecSelector.ResolutionChoice(it.width, it.height) }
            .sortedBy { closeness(it, req) }
        ArenaLogger.i("Ladder for ${req.width}x${req.height}",
            mapOf("top" to ladder.take(3).joinToString { "${it.width}x${it.height}" }))
        return ladder
    }

    /** config.videoBitrate is the 720p figure; scale by pixel count for other sizes. */
    private fun bitrateFor(res: CodecSelector.ResolutionChoice): Int {
        val scaledBitrate = (
                config.videoBitrate.toLong() *
                        res.width *
                        res.height / BASELINE_PIXELS
                ).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()

        val (minBitrate, maxBitrate) = when {
            res.width <= 854 && res.height <= 480 ->
                800_000 to 1_500_000

            res.width <= 1280 && res.height <= 720 ->
                2_000_000 to 3_500_000

            res.width <= 1920 && res.height <= 1088 ->
                4_000_000 to 6_000_000

            res.width <= 2560 && res.height <= 1440 ->
                8_000_000 to 12_000_000

            else ->
                15_000_000 to 25_000_000
        }

        return scaledBitrate.coerceIn(
            maxOf(MIN_VIDEO_BITRATE, minBitrate),
            minOf(MAX_VIDEO_BITRATE, maxBitrate)
        )
    }

    // ===== SUPPORTED-RESOLUTION EVENTS =====
    /**
     * Tells the UI which resolutions the user can actually pick for [facing]
     * (camera AND encoder both support them), plus what is in use right now.
     *
     * Event shape (delivered through EncodingCallback.onEvents):
     *   "event":        "supported_resolutions"
     *   "facing":       "BACK" | "FRONT"
     *   "active_w/h":   resolution currently being encoded (+ "active": "1920X1080")
     *   "resolutions":  List<Map> sorted largest-first, each {w, h, res, label, hardware, encoder}
     *   "camera_only":  List<Map> sizes the camera offers but NO H.264 encoder can encode ({w, h, res, label})
     *   "requested_w/h" + "adjusted": present when a quality was requested; adjusted=true if the
     *                   size used differs from the request (nearest supported size was chosen)
     *
     * Computed on a worker thread (first call does the hardware queries), posted on the main thread.
     */
    private fun postSupportedResolutions(facing: CameraFacing) {
        Thread({
            try {
                val sup = resolutionSupport(facing)
                val supportedKeys = sup.supported.map { it.width to it.height }.toSet()
                val cameraOnly = sup.cameraSizes
                    .filter { (it.width to it.height) !in supportedKeys }
                    .map {
                        mapOf<String, Any>(
                            "w" to it.width, "h" to it.height, "res" to "${it.width}X${it.height}",
                            "label" to if (it.height >= 2160) "4K" else "${it.height}p"
                        )
                    }

                val event = mutableMapOf<String, Any>(
                    "event"       to "supported_resolutions",
                    "facing"      to facing.name,
                    "active_w"    to activeWidth,
                    "active_h"    to activeHeight,
                    "active"      to "${activeWidth}X${activeHeight}",
                    "resolutions" to sup.supported.map { it.toMap() },
                    "camera_only" to cameraOnly
                )
                warmRequestedRes?.let { r ->
                    val rw = maxOf(r.width, r.height); val rh = minOf(r.width, r.height)  // normalise orientation
                    event["requested_w"] = r.width
                    event["requested_h"] = r.height
                    event["adjusted"]    = (rw != activeWidth || rh != activeHeight)
                }
                postEvent(event)
                ArenaLogger.i("Posted supported_resolutions", mapOf(
                    "facing" to facing.name, "count" to sup.supported.size, "active" to "${activeWidth}x${activeHeight}"))
            } catch (e: Exception) {
                ArenaLogger.w("postSupportedResolutions failed", e)
            }
        }, "SupportedResolutionsThread").start()
    }

    /** Lets the UI (re)request the supported-resolution event, e.g. when a settings screen opens. */
    fun requestSupportedResolutions(facing: CameraFacing? = null) {
        postSupportedResolutions(facing ?: currentCameraHandle?.currentFacing ?: CameraFacing.BACK)
    }

    /** Tears down a pre-warmed encoder + camera that doesn't match what was requested. */
    private fun discardWarmPipeline() {
        ArenaLogger.i("Discarding warm pipeline",
            mapOf("warmRequested" to (warmRequestedRes?.let { "${it.width}x${it.height}" } ?: "default")))
        warmState = WarmState.COLD
        isEncoderRunning.set(false)
        encoderHandler?.removeCallbacksAndMessages(null); encoderThread?.quitSafely()
        encoderThread = null; encoderHandler = null
        currentCameraHandle?.let { h ->
            try {
                h.captureSession.stopRepeating(); h.captureSession.close(); h.cameraDevice.close()
                h.previewSurface.release()
                h.getSurfaceTexture()?.release(); h.surfaceTextureEntry.release()
                h.backgroundThread.quitSafely()
            } catch (_: Exception) {}
        }
        currentCameraHandle = null
        cleanupEncoder(); cleanupEncodedPreviewTexture()
        selectedCodec = null; warmRequestedRes = null
    }

    // ===== PRE-WARM =====
    private enum class WarmState { COLD, WARMING, WARM }
    @Volatile private var warmState = WarmState.COLD

    fun prewarmEncoder(requested: CodecSelector.ResolutionChoice?, debug: Boolean) {
        if (warmState == WarmState.WARM && requested != warmRequestedRes) {
            // Already warm, but for a different quality than is now wanted — rebuild.
            discardWarmPipeline()
        }
        if (warmState != WarmState.COLD) { ArenaLogger.d("prewarmEncoder: already ${warmState.name} — skipped"); return }
        warmState = WarmState.WARMING
        warmRequestedRes = requested
        ArenaLogger.i("Pre-warming encoder + camera pipeline",
            mapOf("requested" to (requested?.let { "${it.width}x${it.height}" } ?: "default")))
        config.enableDebugPreview = debug

        // Building the ladder queries camera + codec capabilities — keep that off the main thread.
        Thread({
            val ladder = buildLadder(requested, CameraFacing.BACK)
            mainHandler.post {
                initializeEncoderAsync(ladder, config.videoFps) { surface, selW, selH ->
                    if (surface == null) { warmState = WarmState.COLD; warmRequestedRes = null; return@initializeEncoderAsync }
                    val camCfg = CameraConfig(cameraFacing = CameraFacing.BACK, width = selW, height = selH)
                    try {
                        initializeCameraWithEncoderSurface(context, textureRegistry, surface, camCfg) { handle ->
                            if (handle != null) { currentCameraHandle = handle; warmState = WarmState.WARM
                                ArenaLogger.i("Pre-warm complete", mapOf("camTexId" to handle.textureId, "encTexId" to debugTextureId))
                                postSupportedResolutions(CameraFacing.BACK)
                            } else { warmState = WarmState.COLD; warmRequestedRes = null }
                        }
                    } catch (e: Exception) { ArenaLogger.e("Pre-warm camera init failed", e); warmState = WarmState.COLD; warmRequestedRes = null }
                }
            }
        }, "PrewarmLadderThread").start()
    }

    private fun postLogs(log: String)                        { mainHandler.post { encodingCallback?.onLogs(log) } }
    private fun postEvent(data: Map<String, Any>)            { mainHandler.post { encodingCallback?.onEvents(data) } }
    private fun postError(msg: String, recoverable: Boolean) { mainHandler.post { encodingCallback?.onError(msg, recoverable) } }
    private fun postConnectionState(s: ConnectionState)      { mainHandler.post { encodingCallback?.onConnectionStateChanged(s) } }

    fun getDebugTextureId(): Long = debugTextureId
    fun setTemp(temp: Double) { ArenaLogger.d("Device temp: $temp°C") }

    // ===== BUFFER POOL =====
    /**
     * Allocates size + 64 bytes to provide headroom for SRTP authentication tags.
     * AES-GCM adds a 16-byte tag, but we add 64 to be safe for other profiles or future extensions.
     */
    private fun getBuffer(size: Int): ByteArray {
        val b = bufferPool.poll()
        return if (b != null && b.size >= size + 64) b else ByteArray((size + 64).coerceAtLeast(config.mtu + 64))
    }

    private fun returnBuffer(b: ByteArray) {
        // Only return buffers that are within our expected max size to prevent pool bloat
        if (bufferPool.size < config.mtu * 2 && b.size <= MAX_NALU_SIZE + 64) bufferPool.offer(b)
    }

    // ===== MEDIA FORMAT BUILDER =====
    /**
     * Single source of truth for MediaFormat construction.
     *
     * minimal = true strips the optional/quirky keys (temporal layering, latency, operating
     * rate, explicit level). It is used as a second attempt when the full format makes
     * configure() throw, so a fussy encoder doesn't force a drop to a lower resolution.
     */
    private fun buildVideoMediaFormat(
        codec: CodecSelector.CodecChoice, w: Int, h: Int, br: Int, fps: Int,
        minimal: Boolean = false
    ): MediaFormat = MediaFormat.createVideoFormat(codec.mimeType, w, h).apply {
        setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
        setInteger(MediaFormat.KEY_BIT_RATE,    br)
        setInteger(MediaFormat.KEY_FRAME_RATE,  fps)
        setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
        setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR)
        if (!minimal) {
            setInteger(MediaFormat.KEY_LATENCY, 2)
            setInteger(MediaFormat.KEY_OPERATING_RATE, fps)
            // L1T2: every other frame is a non-reference frame, so the network path can drop
            // frames for the server's fps cap (manage net) without damaging the ones after
            // them. Encoders that don't support it ignore the key; the nal_ref_idc check in
            // isDroppableH264 then finds nothing droppable and the cap is simply not applied.
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                setString(MediaFormat.KEY_TEMPORAL_LAYERING, "android.generic.2")
            }
        }
        val pl = CodecSelector.resolveProfileLevel(codec.codecName, codec.mimeType)
        if (pl != null) {
            setInteger(MediaFormat.KEY_PROFILE, pl.first)
            // Highest level the codec reports for this profile (not hardcoded). Skipped on the
            // minimal retry so the codec can pick a level itself.
            if (!minimal) pl.second?.let { setInteger(MediaFormat.KEY_LEVEL, it) }
        }
    }

    /**
     * Creates, configures and starts one encoder (by exact codec name). Tries the full
     * format first, then a minimal one, before giving up on this (codec, resolution) pair.
     * Throws the last error if both attempts fail.
     */
    private fun createAndStartEncoder(
        codec: CodecSelector.CodecChoice, res: CodecSelector.ResolutionChoice, bitrate: Int, fps: Int
    ): Pair<MediaCodec, Surface> {
        var lastError: Exception? = null
        for (minimal in listOf(false, true)) {
            var encoder: MediaCodec? = null
            try {
                val fmt = buildVideoMediaFormat(codec, res.width, res.height, bitrate, fps, minimal)
                // Always the exact codec that was selected (createEncoderByType could silently pick another).
                encoder = MediaCodec.createByCodecName(codec.codecName)
                encoder.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                val surface = encoder.createInputSurface()
                encoder.start()
                if (minimal) ArenaLogger.w("Encoder ${codec.codecName} @ ${res.width}x${res.height} started with MINIMAL format " +
                        "(layering/latency/operating-rate/level dropped — fps cap may be unavailable)")
                return encoder to surface
            } catch (e: Exception) {
                lastError = e
                try { encoder?.release() } catch (_: Exception) {}
                ArenaLogger.w("Encoder ${codec.codecName} @ ${res.width}x${res.height} " +
                        "${if (minimal) "minimal" else "full"} format failed", e)
            }
        }
        throw lastError ?: IllegalStateException("encoder init failed")
    }

    // ===== ENCODER INITIALIZATION =====
    /**
     * H.264-only, hardware-first encoder init over a resolution ladder.
     *
     * Builds an ordered candidate list via CodecSelector.buildH264Candidates
     * (hardware before software, ladder order within each) and actually attempts
     * configure()+start() on each in order, keeping the first one that succeeds.
     *
     * onReady receives the Surface plus the width/height that was actually selected.
     * NOTE: buildH264Candidates runs on the init thread, not the caller's.
     */
    private fun initializeEncoderAsync(
        ladder: List<CodecSelector.ResolutionChoice>, fps: Int,
        onReady: (surface: Surface?, width: Int, height: Int) -> Unit
    ) {
        cleanupEncoder()
        encoderThread  = HandlerThread("EncoderThread", Thread.MAX_PRIORITY).apply { start() }
        encoderHandler = Handler(encoderThread!!.looper)
        isEncoderRunning.set(false)

        Thread({
            val candidates = CodecSelector.buildH264Candidates(ladder, ladder.maxOf { bitrateFor(it) }, fps)
            if (candidates.isEmpty()) {
                ArenaLogger.e("No H.264 encoder supports any candidate resolution",
                    meta = mapOf("candidates" to ladder.map { "${it.width}x${it.height}" }))
                mainHandler.post { postError("No compatible H.264 encoder found", false); onReady(null, 0, 0) }
                return@Thread
            }

            var succeeded = false
            for ((codec, res) in candidates) {
                val bitrate = bitrateFor(res)
                try {
                    ArenaLogger.i("Trying H.264 encoder ${codec.label} @ ${res.width}x${res.height}",
                        mapOf("bps" to bitrate, "fps" to fps))
                    val (encoder, surface) = createAndStartEncoder(codec, res, bitrate, fps)

                    codecConfigData = null; idrSent = false; networkSynced = false  // new encoder -> new SPS/PPS, decoders resync at next IDR
                    mediaCodecEncoder = encoder; inputSurface = surface; isEncoderRunning.set(true)
                    selectedCodec = codec; activeWidth = res.width; activeHeight = res.height
                    videoBitrate = bitrate; nominalBitrate = bitrate; bitrateController.reset()
                    ArenaLogger.i("Encoder started — ${codec.label} @ ${res.width}x${res.height} ${bitrate}")

                    mainHandler.post {
                        if (config.enableDebugPreview) setupEncodedPreviewTexture(res.width, res.height)
                        onReady(surface, res.width, res.height)
                    }
                    succeeded = true
                    break
                } catch (e: Exception) {
                    ArenaLogger.w("Encoder candidate ${codec.codecName} @ ${res.width}x${res.height} failed — trying next", e)
                }
            }

            if (!succeeded) {
                ArenaLogger.e("All H.264 encoder candidates failed to initialize")
                mainHandler.post { postError("Encoder init failed: no working H.264 candidate", false); onReady(null, 0, 0) }
            }
        }, "EncoderInitThread").apply { priority = Thread.MAX_PRIORITY; start() }
    }

    // ===== ENCODED PREVIEW TEXTURE =====
    private fun setupEncodedPreviewTexture(width: Int, height: Int) {
        try {
            val entry = textureRegistry.createSurfaceTexture()
            debugTextureId = entry.id(); debugTextureEntry = entry
            val st = entry.surfaceTexture() ?: throw IllegalStateException("null SurfaceTexture")
            st.setDefaultBufferSize(width, height)
            debugSurface = Surface(st)
            val mime = selectedCodec?.mimeType ?: MediaFormat.MIMETYPE_VIDEO_AVC
            debugDecoder = MediaCodec.createDecoderByType(mime).apply {
                configure(MediaFormat.createVideoFormat(mime, width, height).apply {
                    setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                }, debugSurface, null, 0); start()
            }
            debugDecoderThread  = HandlerThread("DebugDecoderThread").apply { start() }
            debugDecoderHandler = Handler(debugDecoderThread!!.looper)
            debugDecoderHandler?.post(::driveDebugDecoder)
            ArenaLogger.i("Encoded preview texture ready", mapOf("textureId" to debugTextureId, "mime" to mime))
        } catch (e: Exception) {
            ArenaLogger.e("Encoded preview texture setup failed — preview disabled", e)
            cleanupEncodedPreviewTexture()
        }
    }

    private fun driveDebugDecoder() {
        val decoder = debugDecoder ?: return
        try {
            val frame = debugQueue.poll(0, TimeUnit.MILLISECONDS)
            if (frame != null) {
                val idx = decoder.dequeueInputBuffer(0)
                if (idx >= 0) {
                    val buf = decoder.getInputBuffer(idx)
                    if (buf != null && buf.remaining() >= frame.data.size) {
                        buf.put(frame.data)
                        decoder.queueInputBuffer(idx, 0, frame.data.size, frame.presentationTimeUs, 0)
                    } else {
                        ArenaLogger.w("Debug decoder input buffer too small (${frame.data.size} bytes) — dropping frame")
                        decoder.queueInputBuffer(idx, 0, 0, 0, 0)
                    }
                }
            }
            val out = decoder.dequeueOutputBuffer(debugDecoderBufferInfo, 0)
            if (out >= 0) decoder.releaseOutputBuffer(out, true)
            if (frame != null || out >= 0 || !debugQueue.isEmpty())
                debugDecoderHandler?.post(::driveDebugDecoder)
            else
                debugDecoderHandler?.postDelayed(::driveDebugDecoder, 16)
        } catch (e: MediaCodec.CodecException) {
            ArenaLogger.w("Debug decoder codec error", e)
            if (e.isRecoverable) debugDecoderHandler?.postDelayed(::driveDebugDecoder, 50)
            else { ArenaLogger.w("Debug decoder fatal — rebuilding"); tryRebuildDebugDecoder() }
        } catch (e: IllegalStateException) { ArenaLogger.d("Debug decoder stopped cleanly")
        } catch (e: Exception) { ArenaLogger.e("Debug decoder loop error", e); debugDecoderHandler?.postDelayed(::driveDebugDecoder, 100) }
    }

    private fun tryRebuildDebugDecoder() {
        try { debugDecoder?.stop(); debugDecoder?.release() } catch (_: Exception) {}
        debugDecoder = null; debugQueue.clear()
        val mime = selectedCodec?.mimeType ?: MediaFormat.MIMETYPE_VIDEO_AVC
        val fmt  = mediaCodecEncoder?.outputFormat
        val w    = fmt?.getInteger(MediaFormat.KEY_WIDTH)  ?: activeWidth
        val h    = fmt?.getInteger(MediaFormat.KEY_HEIGHT) ?: activeHeight
        try {
            debugDecoder = MediaCodec.createDecoderByType(mime).apply {
                configure(MediaFormat.createVideoFormat(mime, w, h), debugSurface, null, 0); start()
            }
            idrSent = false                       // fresh decoder instance -> resync at next keyframe
            debugDecoderHandler?.postDelayed(::driveDebugDecoder, 50)
            ArenaLogger.i("Debug decoder rebuilt", mapOf("mime" to mime))
        } catch (e: Exception) { ArenaLogger.e("Debug decoder rebuild failed", e) }
    }

    private fun queueEncodedPreviewFrame(data: ByteArray, timestamp: Long) {
        if (debugDecoder == null) return
        if (debugQueue.remainingCapacity() == 0) debugQueue.poll()
        debugQueue.offer(EncodedFrame(data.copyOf(), timestamp))
    }

    private fun cleanupEncodedPreviewTexture() {
        // Hand the old decoder + its own thread/handler to the teardown so stop()/release()
        // runs there, not on whichever thread called this. removeCallbacksAndMessages only
        // cancels FUTURE posts — it does not wait for a driveDebugDecoder() call already in
        // flight, so stopping the codec here directly could still race it.
        val oldDecoder = debugDecoder
        val oldHandler = debugDecoderHandler
        val oldThread  = debugDecoderThread
        debugDecoder = null; debugDecoderHandler = null; debugDecoderThread = null
        debugQueue.clear()
        if (oldDecoder != null && oldHandler != null) {
            oldHandler.removeCallbacksAndMessages(null)
            oldHandler.post {
                try { oldDecoder.stop(); oldDecoder.release() } catch (_: Exception) {}
                oldThread?.quitSafely()
            }
        } else {
            try { oldDecoder?.stop(); oldDecoder?.release() } catch (_: Exception) {}
            oldThread?.quitSafely()
        }
        debugSurface?.release(); debugTextureEntry?.release()
        debugSurface = null; debugTextureEntry = null; debugTextureId = -1L
    }

    // ===== DECODER START-UP SEQUENCE HELPERS =====
    /** Splits an Annex-B buffer into [start,end) ranges, one per NAL unit (start code excluded). */
    private fun splitAnnexBNals(data: ByteArray): List<IntArray> {
        val out = ArrayList<IntArray>(4)
        var nalStart = -1
        var i = 0
        while (i + 2 < data.size) {
            if (data[i] == 0.toByte() && data[i + 1] == 0.toByte() && data[i + 2] == 1.toByte()) {
                if (nalStart >= 0) out.add(intArrayOf(nalStart, i))
                nalStart = i + 3
                i += 3
            } else i++
        }
        if (nalStart in 0 until data.size) out.add(intArrayOf(nalStart, data.size))
        return out.filter { it[1] > it[0] }
    }

    /**
     * For a keyframe access unit that doesn't already carry SPS in-band, returns a NEW
     * array [SPS][PPS][original data]. Returns the original array unchanged when nothing
     * needs adding (SPS already in-band, HEVC, or no cached codec config yet).
     */
    private fun prependParamSetsIfMissing(data: ByteArray): ByteArray {
        if (selectedCodec?.isHevc == true) return data
        val cfg = codecConfigData ?: return data
        val hasSps = splitAnnexBNals(data).any { (data[it[0]].toInt() and 0x1F) == 7 }
        if (hasSps) return data
        return cfg + data
    }

    /**
     * Fallback for encoders that never emit a BUFFER_FLAG_CODEC_CONFIG buffer: build the
     * SPS/PPS (Annex-B) from the output format's csd-0 / csd-1 once it's available.
     */
    private fun captureCodecConfigFromFormat(fmt: MediaFormat) {
        if (codecConfigData != null || selectedCodec?.isHevc == true) return
        var out = ByteArray(0)
        for (key in listOf("csd-0", "csd-1")) {
            val b = (if (fmt.containsKey(key)) fmt.getByteBuffer(key) else null)?.duplicate() ?: continue
            b.rewind()
            val arr = ByteArray(b.remaining()); b.get(arr)
            out += arr
        }
        if (out.isNotEmpty()) {
            codecConfigData = out
            ArenaLogger.d("Codec config captured from output format (${out.size} bytes)")
        }
    }

    // ===== ENCODER PIPELINE LOOP =====
    private fun startEncoderPipeline() {
        if (!isEncoderRunning.get()) { ArenaLogger.w("Encoder not ready — pipeline not started"); return }
        lastBitrateReportMs.set(System.currentTimeMillis())
        encoderHandler?.post(::processEncoderLoop)
        ArenaLogger.i("Encoder pipeline started")
    }
    /** Local preview-decoder gate: true once a keyframe has been fed to the debug decoder. */
    @Volatile var idrSent: Boolean = false
    /** Network-path gate: true once a keyframe has been sent since the connection went live. */
    @Volatile private var networkSynced = false
    @Volatile private var lastKeyframeRequestMs = 0L

    /** Rate-limited so a closed gate waiting on a keyframe can't cause an IDR request storm. */
    private fun requestKeyframeThrottled(minIntervalMs: Long = 500L) {
        val now = System.currentTimeMillis()
        if (now - lastKeyframeRequestMs < minIntervalMs) return
        lastKeyframeRequestMs = now
        requestKeyframe()
    }

    private fun processEncoderLoop() {
        if (!isEncoderRunning.get()) return
        val encoder = mediaCodecEncoder ?: return
        try {
            val idx = encoder.dequeueOutputBuffer(encoderBufferInfo, 10_000L)
            when {
                idx >= 0 -> {
                    val buf = encoder.getOutputBuffer(idx)
                    if (buf != null && encoderBufferInfo.size in 1 until MAX_NALU_SIZE) {
                        // Exact-size array, NOT a pooled one: pooled buffers are larger than the frame
                        // and may hold stale bytes, which packetizeNalu/replay would treat as payload.
                        val nalu = ByteArray(encoderBufferInfo.size)
                        try {
                            buf.position(encoderBufferInfo.offset)
                            buf.get(nalu, 0, encoderBufferInfo.size)
                            buf.rewind()

                            val isConfig = (encoderBufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0

                            // BUFFER_FLAG_CODEC_CONFIG frames contain SPS/PPS/VPS, not picture data.
                            // Store them for out-of-band signalling and do NOT send them as RTP NALUs.
                            if (isConfig) {
                                codecConfigData = nalu.copyOf(encoderBufferInfo.size)
                                ArenaLogger.d("Codec config stored (${encoderBufferInfo.size} bytes)")
                                encoder.releaseOutputBuffer(idx, false)
                                encoderHandler?.post(::processEncoderLoop)
                                return
                            }

                            val pts = encoderBufferInfo.presentationTimeUs

                            // ── Decoder start-up sequence: SPS → PPS → IDR ─────────────────
                            // A decoder — local preview or remote — can only begin decoding at
                            // a sync point, and needs the parameter sets before it. So the first
                            // data any decoder sees here is always [SPS][PPS][IDR] as one access
                            // unit (`au`), never a bare IDR or (worse) a P-frame with nothing to
                            // reference. BUFFER_FLAG_KEY_FRAME — not NAL-type scanning — is the
                            // source of truth for "is this a keyframe", since `nalu` here may be
                            // a whole access unit bundling several NAL units.
                            val isKey = (encoderBufferInfo.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0
                            val au = if (isKey) prependParamSetsIfMissing(nalu) else nalu
                            val frameType = if (isKey) H264FrameType.IDR else detectFrameType(nalu)
                            if (isKey) lastIdr = nalu.copyOf(encoderBufferInfo.size)

                            // Manage-net fps cap: should this frame go out on the network?
                            // (Always advances the gate so its position tracks the IDR.)
                            val capKeep = skipGate.shouldSend(isKey) { isDroppableH264(nalu, encoderBufferInfo.size) }

                            // Apply replay timestamp offset when in replay mode so
                            // RTP timestamps are monotonically increasing from the last
                            // live frame, not backwards to original capture time.
                            val adjustedPts = if (isReplay) pts + replayTimestampOffsetUs else pts

                            val tsOffset  = rtpTimestampOffset.get()
                            val rtpTs     = if (tsOffset == 0L) {
                                rtpTimestampOffset.set(adjustedPts); 0
                            } else {
                                ((adjustedPts - tsOffset) * 90L / 1000L).toInt()
                            }

                            encoderBytesThisSec.addAndGet(encoderBufferInfo.size.toLong())
                            run {
                                val sz = encoderBufferInfo.size.toLong()
                                telemetryStartMs.compareAndSet(0L, System.currentTimeMillis())
                                framesEncodedThisSec.incrementAndGet(); totalFramesEncoded.incrementAndGet()
                                totalBytesEncoded.addAndGet(sz)
                                if (isKey) {
                                    keyFramesThisSec.incrementAndGet(); totalKeyFrames.incrementAndGet()
                                    keyFrameBytesThisSec.addAndGet(sz); totalKeyFrameBytes.addAndGet(sz)
                                }
                                maxFrameBytesThisSec.updateAndGet { if (sz > it) sz else it }
                            }

                            // ── Local preview-decoder gate ─────────────────────────────────
                            // Closed until a keyframe arrives; held closed while localReplay()
                            // owns the decoder so live resumes cleanly at the next IDR.
                            var previewWaiting = false
                            if (debugDecoder != null) {
                                if (isLocalReplaying.get()) {
                                    idrSent = false
                                } else {
                                    if (!idrSent && isKey) idrSent = true
                                    if (idrSent) queueEncodedPreviewFrame(au, pts) else previewWaiting = true
                                }
                            }

                            // ── Network gate ───────────────────────────────────────────────
                            // Closed whenever we aren't sending; reopens only on a keyframe, so
                            // the remote decoder's first packets are always SPS, PPS, IDR.
                            val sending = connectionState.get() == ConnectionState.CONNECTED && isLive
                            if (!sending) networkSynced = false
                            else if (!networkSynced && isKey) networkSynced = true
                            val networkWaiting = sending && !networkSynced

                            if (!isKey && (previewWaiting || networkWaiting)) requestKeyframeThrottled()

                            if (sending && networkSynced) {
                                if (capKeep) { framesSentThisSec.incrementAndGet(); totalFramesSent.incrementAndGet() }
                                else { framesCapDroppedThisSec.incrementAndGet(); totalFramesCapDropped.incrementAndGet() }
                            }

                            // Decouple network I/O and cache PROTECTED packets
                            if (sending && networkSynced && capKeep) {
                                lastLiveTimestampUs = pts  // track for replay timestamp continuity
                                val firstSeq = rtpSequence.get()
                                val packets  = packetizeNalu(au, rtpTs)
                                srtpContext?.let { srtp ->
                                    packets.forEachIndexed { index, pkt ->
                                        val protectedPkt = srtp.protect(pkt, rtpTs.toLong()) ?: pkt

                                        // Cache the FIRST protected packet for NACK retransmission.
                                        // Copy only the valid `length` bytes — protectedPkt.data
                                        // may be a larger recycled buffer with stale trailing bytes.
                                        if (index == 0) {
                                            val cachedData = protectedPkt.data.copyOf(protectedPkt.length)
                                            frameCache.put(firstSeq, CachedFrame(
                                                RtpPacket(cachedData, cachedData.size), frameType, pts, firstSeq))
                                        }

                                        // Offload to network thread instantly. Do not block the encoder.
                                        if (!networkPacketQueue.offer(protectedPkt)) {
                                            ArenaLogger.w("Network queue full, dropping packet")
                                            returnBuffer(protectedPkt.data)
                                        }
                                    }
                                }
                                lastPacketSentTime.set(System.currentTimeMillis())
                            }

                            // Keyframes are stored self-contained ([SPS][PPS][IDR]) so replay can start on any of them.
                            if (!isReplay) addToReplay(EncodedFrame(au.copyOf(), pts))
                            metrics.onFrameSent(encoderBufferInfo.size)
                        } finally {
                            // Frame buffer is a plain array now (nothing to return to the pool).
                            // Packet buffers are owned by the network queue or already returned.
                        }
                    }
                    encoder.releaseOutputBuffer(idx, false)
                    reportBitrates()
                    encoderHandler?.post(::processEncoderLoop)
                }
                idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    ArenaLogger.i("Encoder output format changed — reconfiguring preview decoder")
                    captureCodecConfigFromFormat(encoder.outputFormat)
                    // debugDecoder is driven exclusively by driveDebugDecoder() on
                    // debugDecoderHandler. Calling stop()/release()/configure() on it from
                    // this (encoder) thread while driveDebugDecoder() may be mid-call on its
                    // own thread is a MediaCodec cross-thread race. Route the reconfigure onto
                    // the decoder's own thread so every call on it is serialised through one Handler.
                    val fmtSnapshot = encoder.outputFormat
                    debugDecoderHandler?.post { reconfigurePreviewDecoderWithFormat(fmtSnapshot) }
                    encoderHandler?.post(::processEncoderLoop)
                }
                idx == MediaCodec.INFO_TRY_AGAIN_LATER -> encoderHandler?.postDelayed(::processEncoderLoop, 16)
            }
        } catch (e: MediaCodec.CodecException) {
            ArenaLogger.e("MediaCodec error in encoder loop", e)
            if (e.isRecoverable) encoderHandler?.postDelayed(::processEncoderLoop, 50)
            else handleEncoderFatalError(e)
        } catch (e: Exception) {
            ArenaLogger.e("Encoder loop error", e)
            if (isEncoderRunning.get()) encoderHandler?.postDelayed(::processEncoderLoop, 50)
        }
    }

    private fun reconfigurePreviewDecoderWithFormat(encoderOutputFormat: MediaFormat) {
        if (debugDecoder == null) return
        val mime = selectedCodec?.mimeType ?: MediaFormat.MIMETYPE_VIDEO_AVC
        try {
            val w = encoderOutputFormat.getInteger(MediaFormat.KEY_WIDTH)
            val h = encoderOutputFormat.getInteger(MediaFormat.KEY_HEIGHT)
            val newFmt = MediaFormat.createVideoFormat(mime, w, h).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                // Rewind CSD buffers before passing to decoder (position is at end after encoder emits them)
                for (key in listOf("csd-0", "csd-1", "csd-2")) {
                    if (encoderOutputFormat.containsKey(key)) {
                        encoderOutputFormat.getByteBuffer(key)?.let { csd -> csd.rewind(); setByteBuffer(key, csd) }
                    }
                }
            }
            try { debugDecoder?.stop(); debugDecoder?.release() } catch (_: Exception) {}
            debugDecoder = MediaCodec.createDecoderByType(mime).apply { configure(newFmt, debugSurface, null, 0); start() }
            debugQueue.clear(); idrSent = false   // fresh decoder instance -> resync at next keyframe
            debugDecoderHandler?.post(::driveDebugDecoder)
            ArenaLogger.d("Preview decoder reconfigured", mapOf("mime" to mime, "w" to w, "h" to h))
        } catch (e: Exception) { ArenaLogger.w("Preview decoder reconfigure failed", e) }
    }

    /**
     * Once-a-second stats. "supported" / "available" keep their old keys (as strings of
     * [{res: "1920X1080"}, ...]) but now come from the cached camera∩encoder result, so this
     * no longer re-queries MediaCodec every second:
     *   "supported" — sizes the camera AND an H.264 encoder both support (what the user can pick)
     *   "available" — every size the camera offers
     * For structured data use the one-off "supported_resolutions" event.
     */
    private fun reportBitrates() {
        val now = System.currentTimeMillis(); val last = lastBitrateReportMs.get()
        if (now - last < BITRATE_REPORT_MS) return
        if (!lastBitrateReportMs.compareAndSet(last, now)) return
        val encBytes = encoderBytesThisSec.getAndSet(0); val netBytes = networkBytesThisSec.getAndSet(0)
        val encKbps  = encBytes * 8L / 1000L;            val netKbps  = netBytes * 8L / 1000L
        latestEncoderKbps.set(encKbps); latestNetworkKbps.set(netKbps)
        bitrateController.tick()          // continues the bitrate ramp-up between server estimates

        val facing = currentCameraHandle?.currentFacing ?: CameraFacing.BACK
        val sup = supportCache[facing]   // cached only — never recompute on the encoder thread
        val supported = sup?.supported?.map { mapOf("res" to "${it.width}X${it.height}") } ?: emptyList()
        val available = sup?.cameraSizes?.map { mapOf("res" to "${it.width}X${it.height}") } ?: emptyList()

        postEvent(
            mapOf(
                "bitrate" to encBytes.toInt(), "encoder_kbps" to encKbps, "network_kbps" to netKbps,
                "codec"   to (selectedCodec?.label ?: "unknown"),
                "alive"   to (connectionState.get() == ConnectionState.CONNECTED),
                "res"     to "${activeWidth}X${activeHeight}",
                "supported" to supported.toString(),
                "available" to available.toString(),
                "selectedBitrate" to videoBitrate,
                "nominalBitrate" to nominalBitrate,
            ) + telemetrySnapshot()
        )
    }

    /** Frame-level work done by the encoder: per-second figures (reset each call) plus session totals. */
    private fun telemetrySnapshot(): Map<String, Any> {
        val frames = framesEncodedThisSec.getAndSet(0)
        val keys = keyFramesThisSec.getAndSet(0)
        val keyBytes = keyFrameBytesThisSec.getAndSet(0)
        val sent = framesSentThisSec.getAndSet(0)
        val dropped = framesCapDroppedThisSec.getAndSet(0)
        val maxBytes = maxFrameBytesThisSec.getAndSet(0)
        val start = telemetryStartMs.get()
        return mapOf(
            "t_fps" to frames, "t_key_frames" to keys, "t_key_bytes" to keyBytes,
            "t_frames_sent" to sent, "t_frames_dropped_cap" to dropped, "t_max_frame_bytes" to maxBytes,
            "uplink_kbps" to bitrateController.lastEstimateKbps(),
            "t_total_frames" to totalFramesEncoded.get(), "t_total_bytes" to totalBytesEncoded.get(),
            "t_total_key_frames" to totalKeyFrames.get(), "t_total_key_bytes" to totalKeyFrameBytes.get(),
            "t_total_sent" to totalFramesSent.get(), "t_total_dropped_cap" to totalFramesCapDropped.get(),
            "t_uptime_ms" to (if (start == 0L) 0L else System.currentTimeMillis() - start),
        )
    }

    // ===== NETWORK =====
    /**
     * srtpContext is created here, immediately after the UDP socket connects. Without this
     * every packet was silently dropped by the srtpContext?.let guard in the encoder loop.
     */
    fun initializeSocket(host: String, port: Int, streamKey: String) {
        if (isNetworkRunning.get()) return
        if (networkThread == null || networkThread?.isAlive == false) {
            networkThread  = HandlerThread("NetworkThread").apply { start() }
            networkHandler = Handler(networkThread!!.looper)
        }
        videoHost = host; videoPort = port; this.streamKey = streamKey
        remoteAddress = InetSocketAddress(host, port)
        connectionState.set(ConnectionState.CONNECTING); postConnectionState(ConnectionState.CONNECTING)

        networkHandler?.post {
            try {
                udpSocket = DatagramSocket().apply {
                    connect(remoteAddress); sendBufferSize = 512 * 1024
                    receiveBufferSize = 512 * 1024; trafficClass = 0x10
                }
                val srtpSession = SrtpSession.Builder()
                    .setSrtpProtectionProfile(SrtpSession.SRTP_PROFILE_AES_GCM_128)
                    .build()
                srtpContext = ProductionSrtpContext(srtpSession, ssrc)

                if (config.rtcpEnabled) {
                    rtcpSocket = DatagramSocket().apply {
                        connect(InetSocketAddress(host, port + 1)); receiveBufferSize = 256 * 1024
                    }
                    rtcpHandler = SelectiveRtcpHandler(frameCache,
                        // Zero-copy retransmission. The cached packet is already a dedicated copy.
                        onRetransmit      = { cached ->
                            if (!networkPacketQueue.offer(cached.rtpPacket)) {
                                returnBuffer(cached.rtpPacket.data)
                            }
                        },
                        onRequestKeyframe = ::requestKeyframe,
                        onRttUpdate       = { metrics.updateRtt(it) }
                    )
                    startRtcpReceiver()
                }

                // Dedicated network sender loop to prevent blocking the encoder thread
                networkHandler?.post(object : Runnable {
                    override fun run() {
                        if (!isNetworkRunning.get()) {
                            // Drain queue and return buffers to pool on shutdown
                            while (true) {
                                val pkt = networkPacketQueue.poll() ?: break
                                returnBuffer(pkt.data)
                            }
                            return
                        }
                        try {
                            val packet = networkPacketQueue.poll(10, TimeUnit.MILLISECONDS)
                            if (packet != null) {
                                try {
                                    val addr = remoteAddress
                                    if (addr != null) {
                                        // Send packet.length (valid bytes), not packet.data.size
                                        // (buffer capacity) — otherwise stale bytes from a previously
                                        // recycled, larger buffer get appended to the wire packet.
                                        udpSocket?.send(DatagramPacket(packet.data, packet.length, addr))
                                        networkBytesThisSec.addAndGet(packet.length.toLong())
                                    }
                                } catch (e: SocketException) {
                                    ArenaLogger.w("UDP send failed — will reconnect", e)
                                    handleNetworkError(e)
                                } catch (e: Exception) {
                                    ArenaLogger.w("UDP send error (dropped packet)", e)
                                } finally {
                                    returnBuffer(packet.data) // ALWAYS return to pool after sending
                                }
                            }
                        } catch (e: Exception) { ArenaLogger.w("Network sender loop error", e) }

                        networkHandler?.post(this) // Loop continuously
                    }
                })

                isNetworkRunning.set(true)
                connectionState.set(ConnectionState.CONNECTED); postConnectionState(ConnectionState.CONNECTED)
                ArenaLogger.i("Network connected", mapOf("host" to host, "port" to port))
                startHealthMonitoring()
            } catch (e: Exception) { ArenaLogger.e("Network init failed", e); handleConnectionFailed(e) }
        }
    }

    /**
     * Manage-net lifecycle. The client keeps one TCP connection to the server's manage socket
     * (see ManageNet.kt): it registers this device, sends an IDR probe every ~10 s while not
     * live, and delivers the server's `cap_fps` messages to [skipGate]. Safe to call repeatedly.
     */
    private fun ensureManageNet() {
        if (manageNetClient != null) return
        manageNetClient = ManageNetClient(
            host = { videoHost },
            streamKey = { streamKey },
            isLive = { isLive },
            latestIdr = { lastIdr },
            requestKeyframe = ::requestKeyframe,
            onFpsCap = { cap -> skipGate.setCap(cap) },
            onUplinkEstimate = { kbps -> bitrateController.onEstimate(kbps) }
        ).also { it.start() }
    }

    /**
     * Sends a probe right away instead of waiting for the 10 s timer (the "manageNet" control
     * command still routes here). Like the timer, it does nothing while this device is live.
     */
    fun manageNet() {
        ensureManageNet()
        manageNetClient?.probeNow()
    }

    private fun startRtcpReceiver() {
        networkHandler?.post(object : Runnable {
            override fun run() {
                try {
                    val buf = ByteArray(config.mtu); val pkt = DatagramPacket(buf, buf.size)
                    rtcpSocket?.receive(pkt)
                    if (pkt.length >= RTCP_HEADER_SIZE) rtcpHandler?.processPacket(buf.copyOf(pkt.length))
                    networkHandler?.postDelayed(this, 10)
                } catch (e: SocketException) { if (isNetworkRunning.get()) networkHandler?.postDelayed(this, 100)
                } catch (e: Exception) { networkHandler?.postDelayed(this, 200) }
            }
        })
    }

    private fun startHealthMonitoring() {
        if (healthCheckScheduled.getAndSet(true)) return
        networkHandler?.post(object : Runnable {
            override fun run() {
                try {
                    val staleSince = System.currentTimeMillis() - lastPacketSentTime.get()
                    if (staleSince > 10_000L && isLive) {
                        ArenaLogger.w("No packets sent for ${staleSince}ms — attempting reconnect"); attemptReconnect()
                    }
                    if (connectionState.get() == ConnectionState.CONNECTED)
                        networkHandler?.postDelayed(this, config.healthCheckIntervalMs)
                    else healthCheckScheduled.set(false)
                } catch (e: Exception) { networkHandler?.postDelayed(this, config.healthCheckIntervalMs) }
            }
        })
    }

    private fun handleNetworkError(e: Exception) { if (connectionState.get() == ConnectionState.CONNECTED) attemptReconnect() }
    private fun handleConnectionFailed(e: Exception) {
        connectionState.set(ConnectionState.FAILED); postConnectionState(ConnectionState.FAILED)
        postError("Connection failed: ${e.message}", true)
    }

    private fun attemptReconnect() {
        if (connectionState.get() != ConnectionState.CONNECTED) return
        connectionState.set(ConnectionState.RECONNECTING); postConnectionState(ConnectionState.RECONNECTING)
        var attempts = 0
        fun tryConnect() {
            if (!isNetworkRunning.get()) return
            if (attempts++ >= config.reconnectAttempts) { handleConnectionFailed(Exception("Max reconnect attempts reached")); return }
            try {
                udpSocket?.close()
                udpSocket = DatagramSocket().apply { connect(remoteAddress); sendBufferSize = 512 * 1024; receiveBufferSize = 512 * 1024 }
                // rebuild SRTP context on reconnect too
                val srtpSession = SrtpSession.Builder().setSrtpProtectionProfile(SrtpSession.SRTP_PROFILE_AES_GCM_128).build()
                srtpContext = ProductionSrtpContext(srtpSession, ssrc)
                connectionState.set(ConnectionState.CONNECTED); postConnectionState(ConnectionState.CONNECTED)
                ArenaLogger.i("Reconnected after $attempts attempt(s)")
            } catch (e: Exception) {
                ArenaLogger.w("Reconnect attempt $attempts failed", e)
                networkHandler?.postDelayed(::tryConnect, config.reconnectDelayMs)
            }
        }
        networkHandler?.post(::tryConnect)
    }

    private fun handleEncoderFatalError(e: Exception) {
        ArenaLogger.e("Fatal encoder error — restarting (network untouched)", e)
        isEncoderRunning.set(false)
        mainHandler.postDelayed({
            // Pin to the resolution already in use so the restart doesn't change size.
            val pinned = listOf(CodecSelector.ResolutionChoice(activeWidth, activeHeight))
            initializeEncoderAsync(pinned, config.videoFps) { surface, _, _ ->
                if (surface != null) startEncoderPipeline()
                else postError("Encoder restart failed after fatal error", false)
            }
        }, 1000)
    }

    private fun requestKeyframe() {
        try { mediaCodecEncoder?.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) }) }
        catch (_: Exception) {

        }
    }
    /**
     * Changes the running encoder's target bitrate without restarting it (CBR honours this
     * on all common hardware encoders; the change takes effect within a few frames).
     * Returns true if the codec accepted the parameter. Safe to call from any thread.
     */
    private fun applyEncoderBitrate(bps: Int): Boolean {
        val enc = mediaCodecEncoder ?: return false
        return try {
            enc.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, bps) })
            videoBitrate = bps
            postEvent(mapOf("event" to "bitrate_changed", "bitrate_bps" to bps, "nominal_bps" to nominalBitrate))
            true
        } catch (e: Exception) {
            ArenaLogger.w("applyEncoderBitrate($bps) failed", e)
            false
        }
    }

    // ===== RTP PACKETISATION =====
    /**
     * Dispatches to the correct RFC implementation based on selected codec.
     * H.264 → RFC 6184, H.265 → RFC 7798.
     */
    private fun packetizeNalu(nalu: ByteArray, timestamp: Int): List<RtpPacket> =
        if (selectedCodec?.isHevc == true) packetizeHevcNalu(nalu, timestamp)
        else                               packetizeAvcNalu(nalu, timestamp)

    /**
     * RFC 6184 — H.264 RTP packetization.
     *
     * FIX #1  — RTP PT is always RTP_PAYLOAD_TYPE (96), never the NAL unit type.
     * FIX #3  — FU-A payload starts at offset = start + 1, skipping the 1-byte
     *           NAL header (it is re-encoded in the FU indicator / FU header).
     * FIX #5  — bounds check: start >= nalu.size guard prevents AIOOB when a
     *           4-byte start code sits at the very end of the buffer.
     */
    private fun packetizeAvcNalu(nalu: ByteArray, timestamp: Int): List<RtpPacket> {
        val packets = mutableListOf<RtpPacket>()
        val start   = findNalStart(nalu)
        if (start == -1 || start >= nalu.size) return packets

        val header     = nalu[start]
        val naluType   = header.toInt() and 0x1F
        val fBit       = (header.toInt() shr 7) and 1
        val nri        = (header.toInt() shr 5) and 3
        val maxPayload = config.mtu - RTP_HEADER_SIZE - 2

        if (nalu.size - start <= maxPayload) {
            // Single NALU packet
            val len = RTP_HEADER_SIZE + nalu.size - start
            val pkt = getBuffer(len)
            buildRtpHeader(pkt, timestamp, RTP_PAYLOAD_TYPE, marker = true)
            System.arraycopy(nalu, start, pkt, RTP_HEADER_SIZE, nalu.size - start)
            packets.add(RtpPacket(pkt, len))
        } else {
            // FU-A fragmentation — skip the 1-byte NAL header; its fields are re-encoded in FU indicator/header
            var offset       = start + 1
            val totalPayload = nalu.size - offset
            var sent         = 0
            while (sent < totalPayload) {
                val remaining   = totalPayload - sent
                val isLast      = remaining <= maxPayload
                val payloadSize = if (isLast) remaining else maxPayload
                val fuIndicator = ((fBit shl 7) or (nri shl 5) or 28).toByte()
                val fuHeader    = when {
                    sent == 0 && isLast -> 0xC0 or naluType   // S=1, E=1
                    sent == 0           -> 0x80 or naluType   // S=1
                    isLast              -> 0x40 or naluType   // E=1
                    else                -> 0x00 or naluType
                }
                val len = RTP_HEADER_SIZE + 2 + payloadSize
                val pkt = getBuffer(len)
                buildRtpHeader(pkt, timestamp, RTP_PAYLOAD_TYPE, marker = isLast)
                pkt[RTP_HEADER_SIZE]     = fuIndicator
                pkt[RTP_HEADER_SIZE + 1] = fuHeader.toByte()
                System.arraycopy(nalu, offset + sent, pkt, RTP_HEADER_SIZE + 2, payloadSize)
                packets.add(RtpPacket(pkt, len))
                sent += payloadSize
            }
        }
        return packets
    }

    /**
     * RFC 7798 — H.265 RTP packetization.
     *
     * FIX #4  — single-NALU MTU threshold corrected to (mtu - RTP_HEADER_SIZE - 2).
     * FIX #6  — fuPayloadHdr0 preserves bit 0 (nuh_layer_id MSB); only bit 7 is cleared.
     */
    private fun packetizeHevcNalu(nalu: ByteArray, timestamp: Int): List<RtpPacket> {
        val packets = mutableListOf<RtpPacket>()
        val start   = findNalStart(nalu)
        if (start + 1 >= nalu.size) return packets

        val headerByte0  = nalu[start]
        val headerByte1  = nalu[start + 1]
        val naluType     = (headerByte0.toInt() shr 1) and 0x3F
        val payloadStart = start + 2   // skip 2-byte H.265 NAL header
        val maxPayload   = config.mtu - RTP_HEADER_SIZE - 3  // 2-byte PayloadHdr + 1-byte FU header

        if (nalu.size - payloadStart <= config.mtu - RTP_HEADER_SIZE - 2) {
            val len = RTP_HEADER_SIZE + nalu.size - start
            val pkt = getBuffer(len)
            buildRtpHeader(pkt, timestamp, RTP_PAYLOAD_TYPE, marker = true)
            System.arraycopy(nalu, start, pkt, RTP_HEADER_SIZE, nalu.size - start)
            packets.add(RtpPacket(pkt, len))
        } else {
            val fuPayloadHdr0 = ((49 shl 1) or (headerByte0.toInt() and 0x01)).toByte()
            val fuPayloadHdr1 = headerByte1

            var offset  = payloadStart
            var isFirst = true
            while (offset < nalu.size) {
                val remaining   = nalu.size - offset
                val isLast      = remaining <= maxPayload
                val payloadSize = if (isLast) remaining else maxPayload
                val fuHeader    = when {
                    isFirst && isLast -> (0x60 or naluType).toByte()
                    isFirst           -> (0x80 or naluType).toByte()
                    isLast            -> (0x40 or naluType).toByte()
                    else              -> naluType.toByte()
                }
                val len = RTP_HEADER_SIZE + 3 + payloadSize
                val pkt = getBuffer(len)
                buildRtpHeader(pkt, timestamp, RTP_PAYLOAD_TYPE, marker = isLast)
                pkt[RTP_HEADER_SIZE]     = fuPayloadHdr0
                pkt[RTP_HEADER_SIZE + 1] = fuPayloadHdr1
                pkt[RTP_HEADER_SIZE + 2] = fuHeader
                System.arraycopy(nalu, offset, pkt, RTP_HEADER_SIZE + 3, payloadSize)
                packets.add(RtpPacket(pkt, len)); offset += payloadSize; isFirst = false
            }
        }
        return packets
    }

    private fun buildRtpHeader(pkt: ByteArray, ts: Int, pt: Int, marker: Boolean) {
        pkt[0] = 0x80.toByte()
        pkt[1] = ((if (marker) 0x80 else 0) or (pt and 0x7F)).toByte()
        val seq = rtpSequence.getAndIncrement()
        pkt[2] = (seq shr 8).toByte(); pkt[3] = seq.toByte()
        pkt[4] = (ts shr 24).toByte(); pkt[5] = (ts shr 16).toByte()
        pkt[6] = (ts shr 8).toByte();  pkt[7] = ts.toByte()
        pkt[8]  = (ssrc shr 24).toByte(); pkt[9]  = (ssrc shr 16).toByte()
        pkt[10] = (ssrc shr 8).toByte();  pkt[11] = ssrc.toByte()
    }

    private fun findNalStart(data: ByteArray): Int {
        for (i in 0..data.size - 4)
            if (data[i] == 0.toByte() && data[i+1] == 0.toByte() &&
                data[i+2] == 0.toByte() && data[i+3] == 1.toByte()) return i + 4
        for (i in 0..data.size - 3)
            if (data[i] == 0.toByte() && data[i+1] == 0.toByte() &&
                data[i+2] == 1.toByte()) return i + 3
        return -1
    }

    /**
     * FIX #2  — H.265 NAL type table corrected:
     *   VPS = 32 → treated as SPS (critical, must cache)
     *   SPS = 33 → SPS
     *   PPS = 34 → PPS
     */
    fun detectFrameType(data: ByteArray?): H264FrameType {
        if (data == null || data.size < 5) return H264FrameType.INVALID
        val off = findNalStart(data)
        if (off == -1 || off >= data.size) return H264FrameType.INVALID

        return if (selectedCodec?.isHevc == true) {
            if (off + 1 >= data.size) return H264FrameType.INVALID
            val naluType = (data[off].toInt() shr 1) and 0x3F
            when (naluType) {
                32       -> H264FrameType.SPS   // VPS_NUT — treat as critical (like SPS)
                33       -> H264FrameType.SPS   // SPS_NUT
                34       -> H264FrameType.PPS   // PPS_NUT
                19, 20   -> H264FrameType.IDR   // IDR_W_RADL, IDR_N_LP
                1, 2, 3, 4, 5, 6, 7, 8, 9 -> H264FrameType.P_FRAME
                else     -> H264FrameType.UNKNOWN
            }
        } else {
            when (data[off].toInt() and 0x1F) {
                7    -> H264FrameType.SPS
                8    -> H264FrameType.PPS
                5    -> H264FrameType.IDR
                1, 2, 3, 4 -> H264FrameType.P_FRAME
                else -> H264FrameType.UNKNOWN
            }
        }
    }

    // ===== CAMERA =====
    /**
     * The resolution comes from the Dart-supplied "quality" {w, h} map, but it is only a
     * REQUEST: the plugin builds the list of sizes that the camera AND an H.264 encoder both
     * support, ranks them by closeness to the request (1280x719 -> 1280x720,
     * 1955x1099 -> 1920x1080) and tries them in that order. No quality -> closest to 1080p.
     * Pass a non-null `forceResolution` to pin a specific size directly.
     *
     * The UI is told what is supported/active through a "supported_resolutions" event
     * (see postSupportedResolutions) once the camera is up.
     */
    fun startCamera(
        cameraFacing: CameraFacing = CameraFacing.BACK,
        forceResolution: CodecSelector.ResolutionChoice? = null,
        data: Map<String, Any>,
        onStarted: (cameraTextureId: Long?, encodedTextureId: Long?,maxZoom: Float?,minZoom: Float?,front: Boolean?) -> Unit
    ) {
        sessionData = data
        videoHost   = data["ip"]        as? String ?: ""
        videoPort   = (data["vPort"]    as? Number)?.toInt() ?: 0
        streamKey   = data["matchId"] as? String ?: ""
        ensureManageNet()
        val requested = parseQuality(data["quality"])
        if (warmState == WarmState.WARM && currentCameraHandle != null &&
            requested != null && requested != warmRequestedRes) {
            ArenaLogger.i("startCamera: warm pipeline was built for a different quality — rebuilding",
                mapOf("requested" to "${requested.width}x${requested.height}",
                    "warm" to (warmRequestedRes?.let { "${it.width}x${it.height}" } ?: "default")))
            discardWarmPipeline()
        }
        if (warmState == WarmState.WARM && currentCameraHandle != null) {
            ArenaLogger.i("startCamera: warm — skipping HAL init")
            warmState = WarmState.COLD; startEncoderPipeline()
            val handle = currentCameraHandle!!
            val chars = handle.cameraManager.getCameraCharacteristics(handle.currentCameraId)
            val maxZoom =
                chars.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM)
                    ?: 1f
            val minZoom = 1.0F
            onStarted(currentCameraHandle!!.textureId, debugTextureId,
                maxZoom as Float?, minZoom,cameraFacing == CameraFacing.FRONT)
            postSupportedResolutions(handle.currentFacing)
            return
        }

        ArenaLogger.i("startCamera: cold — full HAL init")
        warmState = WarmState.COLD
        warmRequestedRes = requested

        Thread({
            // Capability queries (camera ∩ encoder) run here, off the main thread.
            val resolutionLadder = if (forceResolution != null) listOf(forceResolution)
            else buildLadder(requested, cameraFacing)
            val candidates = CodecSelector.buildH264Candidates(
                resolutionLadder, resolutionLadder.maxOf { bitrateFor(it) }, config.videoFps)
            if (candidates.isEmpty()) {
                ArenaLogger.e("startCamera: no H.264 encoder supports any candidate resolution")
                mainHandler.post {
                    postError("No compatible H.264 encoder found", false)
                    postSupportedResolutions(cameraFacing)   // tell the UI what IS (not) available
                    onStarted(null, null,null,null,null)
                }
                return@Thread
            }
            mainHandler.post { startCameraWithCandidates(cameraFacing, candidates, 0, onStarted) }
        }, "StartCameraResolutionProbe").start()
    }

    /**
     * Actually initializes the encoder + camera for candidates[index]. If encoder init fails
     * for that candidate — or the camera session fails (up to MAX_CAMERA_FALLBACKS times) —
     * moves on to candidates[index + 1] (hardware-first, closest size first).
     */
    private fun startCameraWithCandidates(
        cameraFacing: CameraFacing,
        candidates: List<Pair<CodecSelector.CodecChoice, CodecSelector.ResolutionChoice>>,
        index: Int,
        onStarted: (cameraTextureId: Long?, encodedTextureId: Long?,maxZoom: Float?,minZoom: Float?,front: Boolean?) -> Unit
    ) {
        if (index >= candidates.size) {
            ArenaLogger.e("startCamera: exhausted all H.264 candidates")
            postError("Encoder init failed: no working H.264 candidate", false)
            postSupportedResolutions(cameraFacing)
            onStarted(null, null,null,null,null)
            return
        }
        val (codec, res) = candidates[index]
        val camCfg = CameraConfig(cameraFacing = cameraFacing, width = res.width, height = res.height)

        initializeEncoderWithChoice(codec, res, bitrateFor(res), config.videoFps) { surface ->
            if (surface == null) {
                startCameraWithCandidates(cameraFacing, candidates, index + 1, onStarted)
                return@initializeEncoderWithChoice
            }
            try {
                initializeCameraWithEncoderSurface(context, textureRegistry, surface, camCfg) { handle ->
                    if (handle != null) {
                        currentCameraHandle = handle; startEncoderPipeline()
                        ArenaLogger.i("Camera + encoder ready",
                            mapOf("camTexId" to handle.textureId, "encTexId" to debugTextureId,
                                "codec" to (selectedCodec?.label ?: "unknown"),
                                "res" to "${res.width}x${res.height}"))
                        val chars   = handle.cameraManager.getCameraCharacteristics(handle.currentCameraId)
                        val maxZoom = chars.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM) ?: 1f
                        val minZoom =  1f
                        onStarted(handle.textureId, debugTextureId,
                            maxZoom as Float?, minZoom as Float?,cameraFacing== CameraFacing.FRONT)
                        postSupportedResolutions(cameraFacing)
                    } else if (index + 1 < candidates.size && index < MAX_CAMERA_FALLBACKS) {
                        ArenaLogger.w("Camera session failed @ ${res.width}x${res.height} — trying next candidate")
                        cleanupEncodedPreviewTexture()   // preview texture was created with the encoder
                        startCameraWithCandidates(cameraFacing, candidates, index + 1, onStarted)
                    } else {
                        postError("Camera open failed", true)
                        postSupportedResolutions(cameraFacing)
                        onStarted(null, null,null,null,null)
                    }
                }
            } catch (e: Exception) { ArenaLogger.e("Camera init failed", e); onStarted(null, null,null,null,null) }
        }
    }
    /** wake camera*/
    fun wakeCamera(){

    }
    /** Configures + starts a MediaCodec encoder for one specific already-chosen candidate. */
    private fun initializeEncoderWithChoice(
        codec: CodecSelector.CodecChoice, res: CodecSelector.ResolutionChoice,
        bitrate: Int, fps: Int, onReady: (surface: Surface?) -> Unit
    ) {
        cleanupEncoder()
        encoderThread  = HandlerThread("EncoderThread", Thread.MAX_PRIORITY).apply { start() }
        encoderHandler = Handler(encoderThread!!.looper)
        isEncoderRunning.set(false)

        Thread({
            try {
                ArenaLogger.i("Trying H.264 encoder ${codec.label} @ ${res.width}x${res.height}",
                    mapOf("bps" to bitrate, "fps" to fps))
                val (encoder, surface) = createAndStartEncoder(codec, res, bitrate, fps)
                codecConfigData = null; idrSent = false; networkSynced = false  // new encoder -> new SPS/PPS, decoders resync at next IDR
                mediaCodecEncoder = encoder; inputSurface = surface; isEncoderRunning.set(true)
                selectedCodec = codec; activeWidth = res.width; activeHeight = res.height
                videoBitrate = bitrate; nominalBitrate = bitrate; bitrateController.reset()
                ArenaLogger.i("Encoder started — ${codec.label} @ ${res.width}x${res.height}")
                mainHandler.post {
                    if (config.enableDebugPreview) setupEncodedPreviewTexture(res.width, res.height)
                    onReady(surface)
                }
            } catch (e: Exception) {
                ArenaLogger.w("Encoder candidate ${codec.codecName} @ ${res.width}x${res.height} failed", e)
                mainHandler.post { onReady(null) }
            }
        }, "EncoderInitThread").apply { priority = Thread.MAX_PRIORITY; start() }
    }

    // ===== CAMERA SWITCH =====
    /**
     * Serialised close-then-open switch.
     *
     * WHY NOT open-before-close (warm-up session approach):
     * Camera2 strictly forbids an encoderSurface belonging to two active
     * CaptureSessions simultaneously. A warm-up session overlaps with the old
     * live session, creating a forbidden three-session state. The HAL does not
     * release surfaces synchronously when captureSession.close() returns, so
     * the subsequent createCaptureSession fails with onConfigureFailed or an
     * IllegalStateException on most devices.
     *
     * CORRECT APPROACH — serialise all HAL operations on the old background
     * thread so encoderSurface is fully released before the new camera claims it:
     *   1. stopRepeating → close session → close device  (old bg thread)
     *   2. openCamera(new) on new bg thread
     *   3. createCaptureSession([newPreview, encoderSurface])
     *   4. onConfigured → setRepeatingRequest → requestKeyframe → swap handle
     *   5. Release old preview texture on main thread
     *
     * MediaCodec holds the last rendered frame in its surface buffer during
     * the brief gap, so the encoder does not stall. Gap is <100 ms typically.
     *
     * The encoder keeps its current size across a switch, so the new camera must be able to
     * output that size. When it can't (the front camera often lacks high resolutions) a
     * warning is logged; afterwards a "supported_resolutions" event for the new camera is posted.
     */
    fun switchCamera(onDone: (cameraTextureId: Long?, encodedTextureId: Long?,maxZoom: Float?,minZoom: Float?, front: Boolean?) -> Unit) {
        if (!isSwitchingCamera.compareAndSet(false, true)) {
            ArenaLogger.w("switchCamera: already in progress — ignored")
            onDone(null, null,null,null,null); return
        }
        if (ActivityCompat.checkSelfPermission(context, Manifest.permission.CAMERA)
            != PackageManager.PERMISSION_GRANTED) {
            ArenaLogger.e("switchCamera: CAMERA permission not granted")
            isSwitchingCamera.set(false); onDone(null, null,null,null,null); return
        }
        val oldHandle = currentCameraHandle ?: run {
            isSwitchingCamera.set(false); onDone(null, null,null,null,null); return
        }

        val newFacing      = if (oldHandle.currentFacing == CameraFacing.BACK) CameraFacing.FRONT else CameraFacing.BACK
        val targetWidth    = oldHandle.config.width
        val targetHeight   = oldHandle.config.height
        val targetFps      = oldHandle.config.fps ?: config.videoFps
        val encoderSurface = oldHandle.mediaCodecSurface
        val mgr            = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager

        val newCamId = try {
            val lensFacing = if (newFacing == CameraFacing.BACK)
                CameraCharacteristics.LENS_FACING_BACK else CameraCharacteristics.LENS_FACING_FRONT
            mgr.cameraIdList.firstOrNull {
                mgr.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) == lensFacing
            } ?: throw IllegalStateException("No camera for $newFacing")
        } catch (e: Exception) {
            ArenaLogger.e("switchCamera: camera ID lookup failed", e)
            isSwitchingCamera.set(false); onDone(null, null,null,null,null); return
        }

        val newChars  = mgr.getCameraCharacteristics(newCamId)
        val streamMap = newChars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)!!
        val fpsRanges = newChars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)!!
        val newSizes  = streamMap.getOutputSizes(SurfaceTexture::class.java)
        val bestSize  = newSizes
            .minByOrNull { Math.abs(it.width - targetWidth) + Math.abs(it.height - targetHeight) }
            ?: Size(targetWidth, targetHeight)
        if (newSizes.none { it.width == activeWidth && it.height == activeHeight }) {
            ArenaLogger.w("switchCamera: $newFacing camera does not list the active encoder size " +
                    "${activeWidth}x${activeHeight} — session creation may fail")
        }
        val bestFps   = fpsRanges.minByOrNull {
            Math.abs((it.lower + it.upper) / 2 - targetFps)
        } ?: fpsRanges.first()

        // Allocate new preview texture and preview Surface up front
        val newBgThread  = HandlerThread("CameraBg-${newFacing.name}-${System.currentTimeMillis()}").apply { start() }
        val newBgHandler = Handler(newBgThread.looper)
        val newEntry     = textureRegistry.createSurfaceTexture()
        val newST        = newEntry.surfaceTexture() ?: run {
            newBgThread.quitSafely()
            try { newEntry.release() } catch (_: Exception) {}
            isSwitchingCamera.set(false); onDone(null, null,null,null,null); return
        }
        newST.setDefaultBufferSize(bestSize.width, bestSize.height)
        val newPreviewSurface = Surface(newST)   // stored in handle — released explicitly

        // Abort: tears down new resources, leaves old camera running
        fun abort(newDev: CameraDevice? = null, reason: String = "") {
            ArenaLogger.w("switchCamera: abort — $reason")
            newDev?.close()
            try { newPreviewSurface.release() } catch (_: Exception) {}
            newBgThread.quitSafely()
            try { newEntry.release() } catch (_: Exception) {}
            isSwitchingCamera.set(false)
            onDone(null, null,null,null,null)
        }

        ArenaLogger.i("switchCamera: closing old camera, opening $newFacing")

        // ── All HAL operations serialised on the OLD camera's background thread ──
        oldHandle.backgroundHandler.post {

            // Step 1: Shut down old camera completely. encoderSurface is now free.
            try { oldHandle.captureSession.stopRepeating() } catch (_: Exception) {}
            try { oldHandle.captureSession.close() }         catch (_: Exception) {}
            try { oldHandle.cameraDevice.close() }           catch (_: Exception) {}

            // Step 2: Open new camera.
            val cameraCallback = object : CameraDevice.StateCallback() {
                private var retryCount = 0

                override fun onOpened(newCamera: CameraDevice) {
                    try {
                        // Single session: preview + encoderSurface together from the start.
                        newCamera.createCaptureSession(
                            listOf(newPreviewSurface, encoderSurface),
                            object : CameraCaptureSession.StateCallback() {

                                override fun onConfigured(session: CameraCaptureSession) {
                                    try {
                                        val req = newCamera.createCaptureRequest(
                                            CameraDevice.TEMPLATE_RECORD
                                        ).apply {
                                            addTarget(newPreviewSurface)
                                            addTarget(encoderSurface)
                                            set(CaptureRequest.CONTROL_AF_MODE,
                                                CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
                                            set(CaptureRequest.CONTROL_AE_MODE,
                                                CaptureRequest.CONTROL_AE_MODE_ON)
                                            set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, bestFps)
                                            set(CaptureRequest.FLASH_MODE,
                                                CaptureRequest.FLASH_MODE_OFF)
                                        }
                                        session.setRepeatingRequest(req.build(), null, newBgHandler)

                                        // Request IDR so decoder can sync at the cut point
                                        requestKeyframe()

                                        // Atomic handle update — builder lives inside the handle
                                        currentCameraHandle = CameraHandle(
                                            textureId              = newEntry.id(),
                                            cameraDevice           = newCamera,
                                            captureSession         = session,
                                            captureRequestBuilder  = req,
                                            backgroundHandler      = newBgHandler,
                                            backgroundThread       = newBgThread,
                                            surfaceTextureEntry    = newEntry,
                                            previewSurface         = newPreviewSurface,
                                            currentCameraId        = newCamId,
                                            currentFacing          = newFacing,
                                            cameraManager          = mgr,
                                            context                = context,
                                            textureRegistry = textureRegistry,
                                            mediaCodecSurface      = encoderSurface,
                                            config                 = CameraConfig(
                                                cameraFacing = newFacing,
                                                width        = targetWidth,
                                                height       = targetHeight
                                            )
                                        )

                                        ArenaLogger.i("switchCamera: complete → $newFacing",
                                            mapOf("texId" to newEntry.id()))

                                        // Release old preview texture on main thread (UI-safe)
                                        mainHandler.post {
                                            try { oldHandle.previewSurface.release() }       catch (_: Exception) {}
                                            try { oldHandle.getSurfaceTexture()?.release() } catch (_: Exception) {}
                                            try { oldHandle.surfaceTextureEntry.release() }  catch (_: Exception) {}
                                            oldHandle.backgroundThread.quitSafely()
                                            isSwitchingCamera.set(false)
                                            if(currentCameraHandle!=null) {
                                                val handle = currentCameraHandle?: return@post
                                                val currentCameraId = handle.currentCameraId ?: ""
                                                val chars = handle.cameraManager.getCameraCharacteristics(currentCameraId)
                                                val maxZoom =
                                                    chars.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM)
                                                        ?: 1f
                                                val minZoom = 1f
                                                onDone(
                                                    newEntry.id(),
                                                    debugTextureId,
                                                    maxZoom as Float?,
                                                    minZoom as Float?,
                                                    handle.currentFacing == CameraFacing.FRONT
                                                )
                                                // The new camera may support a different set of sizes
                                                postSupportedResolutions(handle.currentFacing)
                                            }
                                        }

                                    } catch (e: Exception) {
                                        ArenaLogger.e("switchCamera: session configure error", e)
                                        session.close()
                                        // New camera failed after old was closed — best we can do
                                        // is report failure; stream is lost at this point
                                        mainHandler.post {
                                            isSwitchingCamera.set(false)
                                            onDone(null, null,null,null,null)
                                        }
                                    }
                                }

                                override fun onConfigureFailed(session: CameraCaptureSession) {
                                    ArenaLogger.e("switchCamera: session configure failed")
                                    session.close()
                                    mainHandler.post { isSwitchingCamera.set(false); onDone(null, null,null,null,null) }
                                }
                            }, newBgHandler
                        )
                    } catch (e: Exception) {
                        ArenaLogger.e("switchCamera: createCaptureSession threw", e)
                        abort(newCamera, e.message ?: "createCaptureSession threw")
                    }
                }

                override fun onDisconnected(c: CameraDevice) {
                    abort(c, "new camera disconnected")
                }

                override fun onError(c: CameraDevice, err: Int) {
                    if (err == CameraDevice.StateCallback.ERROR_CAMERA_IN_USE && retryCount < 3) {
                        retryCount++
                        ArenaLogger.w("switchCamera: camera in use — retry $retryCount/3")
                        c.close()
                        newBgHandler.postDelayed({
                            try { mgr.openCamera(newCamId, this, newBgHandler) }
                            catch (ex: Exception) { abort(reason = "openCamera retry threw: ${ex.message}") }
                        }, 200L)
                    } else {
                        abort(c, "new camera onError=$err")
                    }
                }
            }

            try {
                mgr.openCamera(newCamId, cameraCallback, newBgHandler)
            } catch (e: CameraAccessException) {
                ArenaLogger.e("switchCamera: openCamera threw", e)
                abort(reason = e.message ?: "CameraAccessException")
            }
        }
    }

    // ===== LIFECYCLE =====
    fun stopCamera() {
        ArenaLogger.i("Stopping CameraPlugin")
        warmState = WarmState.COLD; isEncoderRunning.set(false); isNetworkRunning.set(false)
        connectionState.set(ConnectionState.DISCONNECTED)
        encoderHandler?.removeCallbacksAndMessages(null); encoderThread?.quitSafely()
        networkHandler?.removeCallbacksAndMessages(null); networkThread?.quitSafely()
        encoderThread = null; encoderHandler = null; networkThread = null; networkHandler = null

        // Local replay (testing) — stop draining and free its thread
        isLocalReplaying.set(false)
        localReplayHandler?.removeCallbacksAndMessages(null); localReplayThread?.quitSafely()
        localReplayThread = null; localReplayHandler = null

        // Drain network queue on shutdown to prevent memory leaks
        while (true) {
            val pkt = networkPacketQueue.poll() ?: break
            returnBuffer(pkt.data)
        }

        manageNetClient?.stop(); manageNetClient = null
        skipGate.setCap(null); lastIdr = null; bitrateController.reset(clearEstimate = true)
        cleanupEncoder(); cleanupNetwork(); cleanupEncodedPreviewTexture()
        currentCameraHandle?.let { h ->
            try {
                h.captureSession.stopRepeating(); h.captureSession.close(); h.cameraDevice.close()
                h.previewSurface.release()                     // FIX #14
                h.getSurfaceTexture()?.release(); h.surfaceTextureEntry.release()
                h.backgroundThread.quitSafely()
            } catch (_: Exception) {}
        }
        currentCameraHandle = null; selectedCodec = null; codecConfigData = null
        bufferPool.clear(); videoReplayBuffer.clear(); metrics.reset()
        // supportCache is intentionally kept: camera/encoder capabilities don't change between sessions.
        ArenaLogger.i("CameraPlugin stopped")
    }

    private fun cleanupEncoder() {
        try { mediaCodecEncoder?.stop(); mediaCodecEncoder?.release() } catch (_: Exception) {}
        mediaCodecEncoder = null; inputSurface?.release(); inputSurface = null
    }
    private fun cleanupNetwork() {
        try { udpSocket?.close() } catch (_: Exception) {}; try { rtcpSocket?.close() } catch (_: Exception) {}
        udpSocket = null; rtcpSocket = null; remoteAddress = null; srtpContext = null
    }

    fun setLive(live: Boolean) {
        if (live) {
            // Set isLive BEFORE requesting keyframe so the IDR frame produced by the
            // encoder is not immediately dropped by the isLive guard in the encoder loop.
            isReplay = false
            isLive = true
            requestKeyframe()
        } else {
            // Turn off first — no keyframe needed when stopping transmission.
            isLive = false
        }
        bitrateController.setLive(live)
        ArenaLogger.i("Live ${if (live) "ON" else "OFF"}")
    }

    fun setReplay(replay: Boolean) {
        if (!replay) {
            // Ending replay: go back to live.
            // Request a keyframe immediately so the live receiver can re-sync without
            // waiting up to 4 seconds for the next I-frame interval.
            isReplay = false
            requestKeyframe()
            ArenaLogger.i("Replay OFF — live resumed, keyframe requested")
            return
        }

        // ── Starting replay ──────────────────────────────────────────────────
        //
        // FIX 1 — IDR-aligned start:
        //   Scan the buffer for the first entry that is an IDR (or SPS, which
        //   precedes an IDR in the same GOP). Starting anywhere else gives the
        //   remote decoder a stream that begins mid-GOP and it will drop frames
        //   until it sees the next IDR — potentially several seconds later.
        //
        // FIX 2 — Codec config preamble:
        //   Before the first IDR, inject the stored SPS/PPS/VPS bytes (codecConfigData).
        //
        // FIX 3 — Timestamp monotonicity:
        //   Replay frames carry their original capture timestamps. If we send them raw the
        //   RTP timestamps decrease relative to the last live frame, which causes jitter
        //   buffers and decoders to discard the entire replay segment. We compute an offset
        //   so that replay frame 0 appears as a seamless continuation 1 frame after the
        //   last live frame.

        val bufferIter = videoReplayBuffer.iterator()
        var firstIdrFrame: EncodedFrame? = null
        var firstIdrPts:   Long          = 0L

        while (bufferIter.hasNext()) {
            val candidate = bufferIter.next()
            val type = detectFrameType(candidate.data)
            if (type == H264FrameType.IDR || type == H264FrameType.SPS) {
                firstIdrFrame = candidate
                firstIdrPts   = candidate.presentationTimeUs
                break
            }
        }

        if (firstIdrFrame == null) {
            // Buffer contains no IDR — request one from the live encoder, then try again.
            // The caller should retry setReplay(true) once the next keyframe arrives.
            ArenaLogger.w("setReplay: no IDR in buffer — requesting keyframe, replay deferred")
            requestKeyframe()
            return
        }

        // FIX 3: offset so replay timestamp 0 maps to (lastLiveTimestampUs + 1 frame @ 30fps)
        val frameIntervalUs = 1_000_000L / config.videoFps
        replayTimestampOffsetUs = (lastLiveTimestampUs + frameIntervalUs) - firstIdrPts

        // Build a fresh iterator starting from the IDR we found.
        val rewindIter = videoReplayBuffer.iterator()
        var skipped = false
        while (rewindIter.hasNext()) {
            val f = rewindIter.next()
            if (f === firstIdrFrame) { skipped = true; break }
        }
        // If we couldn't find the exact object (race with eviction), fall back
        // to a fresh iterator from the start of what remains.
        videoReplayIterator = if (skipped) rewindIter else videoReplayBuffer.iterator()

        // FIX 2: queue codec config as first packet so decoder context is fresh.
        codecConfigData?.let { configBytes ->
            val adjustedPts = firstIdrPts + replayTimestampOffsetUs
            val rtpTs = ((adjustedPts - rtpTimestampOffset.get()) * 90L / 1000L).toInt()
            val packets = packetizeNalu(configBytes, rtpTs)
            srtpContext?.let { srtp ->
                packets.forEach { pkt ->
                    val protected = srtp.protect(pkt, rtpTs.toLong()) ?: pkt
                    if (!networkPacketQueue.offer(protected)) returnBuffer(protected.data)
                }
            }
            ArenaLogger.d("Replay: codec config injected (${configBytes.size} bytes)")
        }

        isReplay = true
        isLive = true  // user may not be live , user needs to e live to replay
        bitrateController.setLive(true)
        ArenaLogger.i("Replay ON", mapOf(
            "firstIdrPts" to firstIdrPts,
            "tsOffset"    to replayTimestampOffsetUs,
            "bufferSize"  to videoReplayBuffer.size()
        ))
    }

    // ===== LOCAL REPLAY (testing only) =====
    /**
     * TESTING/DEBUG ONLY — drains the in-memory replay buffer into the local
     * debug/preview decoder (the encoded-preview texture) so you can visually
     * confirm the buffer's contents without touching the network path at all.
     *
     * While draining, the preview feed stops taking frames from the live encoder (the live
     * encoder keeps running and keeps streaming over the network as normal).
     *
     * - Playback is IDR-aligned: any buffered frames before the first IDR/SPS are trimmed.
     * - Before handing the feed back to the live encoder, a keyframe is requested so the
     *   first frame the preview decoder sees post-replay is a fresh IDR.
     */

    fun localReplay() {
        if (debugDecoder == null) {
            ArenaLogger.w("localReplay: debug preview decoder not active — nothing to show it on")
            return
        }
        if (!isLocalReplaying.compareAndSet(false, true)) {
            ArenaLogger.w("localReplay: already in progress — ignored")
            return
        }

        // Snapshot now so frames the live encoder keeps adding in the background
        // don't get interleaved into what we're about to drain.
        val fullSnapshot = mutableListOf<EncodedFrame>()
        videoReplayBuffer.iterator().forEachRemaining { fullSnapshot.add(it) }

        if (fullSnapshot.isEmpty()) {
            ArenaLogger.w("localReplay: replay buffer is empty — nothing to replay")
            isLocalReplaying.set(false)
            return
        }

        // Mandatory IDR-first: trim off any leading frames before the first IDR/SPS.
        val idrIndex = fullSnapshot.indexOfFirst { f ->
            val t = detectFrameType(f.data)
            t == H264FrameType.IDR || t == H264FrameType.SPS
        }
        if (idrIndex == -1) {
            ArenaLogger.w("localReplay: no IDR in buffer — requesting keyframe, replay deferred")
            requestKeyframe()
            isLocalReplaying.set(false)
            return
        }
        val snapshot = fullSnapshot.subList(idrIndex, fullSnapshot.size)

        if (localReplayThread == null || localReplayThread?.isAlive == false) {
            localReplayThread  = HandlerThread("LocalReplayThread").apply { start() }
            localReplayHandler = Handler(localReplayThread!!.looper)
        }

        ArenaLogger.i("localReplay: starting — draining ${snapshot.size} buffered frames to preview (IDR-aligned)")

        // Pace at roughly the capture frame rate so it's watchable and so we don't
        // instantly overflow the preview decoder's small input queue.
        val frameIntervalMs = (1000L / config.videoFps).coerceAtLeast(1L)
        var idx = 0
        val totalSeconds = (snapshot.size *frameIntervalMs)/1000L
        localReplayHandler?.post(object : Runnable {
            override fun run() {
                if (!isLocalReplaying.get()) return // cancelled externally

                if (idx >= snapshot.size) {
                    // Request a keyframe BEFORE flipping the feed back to live so the
                    // very next frame the preview decoder sees post-replay is an IDR.
                    requestKeyframe()
                    isLocalReplaying.set(false)
                    ArenaLogger.i("localReplay: buffer drained — keyframe requested, resuming live preview")
                    postEvent(mapOf(
                        "localReplay"   to (isLocalReplaying.get()),
                        "currentS"  to (totalSeconds).toInt()
                    ))
                    return
                }

                val frame = snapshot[idx++]
                queueEncodedPreviewFrame(frame.data, frame.presentationTimeUs)
                localReplayHandler?.postDelayed(this, frameIntervalMs)
                postEvent(mapOf(
                    "localReplay"   to (isLocalReplaying.get()),
                    "currentRS"  to (totalSeconds-((frameIntervalMs*idx)/1000L)).toInt()
                ))
            }
        })
    }

    /** Cancels an in-progress localReplay() early and resumes the live preview feed. */
    fun cancelLocalReplay() {
        if (isLocalReplaying.compareAndSet(true, false)) {
            requestKeyframe()
            ArenaLogger.i("localReplay: cancelled — keyframe requested, resuming live preview")
        }
    }

    @Suppress("NewApi")
    fun setZoom(zoomFactor: Float) {
        // Read handle and builder atomically from the same @Volatile handle object
        val handle  = currentCameraHandle ?: return
        val builder = handle.captureRequestBuilder ?: return
        val chars   = handle.cameraManager.getCameraCharacteristics(handle.currentCameraId)
        val maxZoom = chars.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM) ?: 1f
        val clamped = zoomFactor.coerceIn(1f, maxZoom)
        handle.backgroundHandler.post {
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R)
                    builder.set(CaptureRequest.CONTROL_ZOOM_RATIO, clamped)
                else {
                    val sensorRect = chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)!!
                    val cropW = (sensorRect.width()  / clamped).toInt()
                    val cropH = (sensorRect.height() / clamped).toInt()
                    val cropX = (sensorRect.width()  - cropW) / 2
                    val cropY = (sensorRect.height() - cropH) / 2
                    builder.set(CaptureRequest.SCALER_CROP_REGION, Rect(cropX, cropY, cropX + cropW, cropY + cropH))
                }
                handle.captureSession.setRepeatingRequest(builder.build(), null, handle.backgroundHandler)
                ArenaLogger.d("Zoom applied", mapOf("requested" to zoomFactor, "clamped" to clamped, "max" to maxZoom))
            } catch (e: Exception) { ArenaLogger.w("setZoom failed — session may be closing", e) }
        }
    }

    fun addToReplay(frame: EncodedFrame) { videoReplayBuffer.add(frame) }
    fun getCodecInfo(): Map<String, Any> = selectedCodec?.let {
        mapOf("mime" to it.mimeType, "name" to it.codecName,
            "hardware" to it.isHardwareAccelerated, "hevc" to it.isHevc, "label" to it.label)
    } ?: mapOf("label" to "not initialised")

    /** Returns stored codec config bytes (SPS/PPS) for out-of-band SDP signalling. */
    fun getCodecConfigData(): ByteArray? = codecConfigData

    // ===== CAMERA OPEN =====
    private fun initializeCameraWithEncoderSurface(
        context: Context, registry: TextureRegistry, encoderSurface: Surface,
        camCfg: CameraConfig, onReady: (CameraHandle?) -> Unit
    ) {
        if (ActivityCompat.checkSelfPermission(context, Manifest.permission.CAMERA)
            != PackageManager.PERMISSION_GRANTED) { onReady(null); return }
        try {
            val mgr   = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
            val camId = camCfg.cameraId ?: mgr.cameraIdList.firstOrNull {
                mgr.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) ==
                        if (camCfg.cameraFacing == CameraFacing.BACK)
                            CameraCharacteristics.LENS_FACING_BACK else CameraCharacteristics.LENS_FACING_FRONT
            } ?: throw IllegalStateException("No matching camera found")

            val chars     = mgr.getCameraCharacteristics(camId)
            val streamMap = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)!!
            val fpsRanges = chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)!!
            val bestSize  = streamMap.getOutputSizes(SurfaceTexture::class.java)
                .minByOrNull { Math.abs(it.width - camCfg.width) + Math.abs(it.height - camCfg.height) }
                ?: Size(camCfg.width, camCfg.height)
            val bestFps   = fpsRanges.minByOrNull { Math.abs((it.lower + it.upper) / 2 - (camCfg.fps ?: 30)) }
                ?: fpsRanges.first()

            val bgThread  = HandlerThread("CameraBg-${System.currentTimeMillis()}").apply { start() }
            val bgHandler = Handler(bgThread.looper)
            val entry     = registry.createSurfaceTexture()
            val tex       = entry.surfaceTexture() ?: run { bgThread.quitSafely(); onReady(null); return }
            tex.setDefaultBufferSize(bestSize.width, bestSize.height)
            // FIX #14 — store preview Surface in handle
            val preview = Surface(tex)

            mgr.openCamera(camId, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    try {
                        camera.createCaptureSession(listOf(preview, encoderSurface),
                            object : CameraCaptureSession.StateCallback() {
                                override fun onConfigured(session: CameraCaptureSession) {
                                    try {
                                        val req = camera.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
                                            addTarget(preview); addTarget(encoderSurface)
                                            set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
                                            set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                                            set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, bestFps)
                                        }
                                        // FIX #20 — builder lives in handle
                                        onReady(CameraHandle(
                                            textureId = entry.id(), cameraDevice = camera,
                                            captureSession = session, captureRequestBuilder = req,
                                            backgroundHandler = bgHandler, backgroundThread = bgThread,
                                            surfaceTextureEntry = entry, previewSurface = preview,  // FIX #14
                                            currentCameraId = camId, currentFacing = camCfg.cameraFacing,
                                            cameraManager = mgr, context = context,
                                            textureRegistry = registry,
                                            mediaCodecSurface = encoderSurface, config = camCfg
                                        ).also { session.setRepeatingRequest(req.build(), null, bgHandler) })
                                    } catch (e: Exception) { session.close(); camera.close(); bgThread.quitSafely(); onReady(null) }
                                }
                                override fun onConfigureFailed(s: CameraCaptureSession) { s.close(); camera.close(); bgThread.quitSafely(); onReady(null) }
                            }, bgHandler)
                    } catch (e: Exception) { camera.close(); bgThread.quitSafely(); onReady(null) }
                }
                override fun onDisconnected(c: CameraDevice) { c.close(); bgThread.quitSafely(); onReady(null) }
                override fun onError(c: CameraDevice, err: Int) { c.close(); bgThread.quitSafely(); onReady(null) }
            }, bgHandler)
        } catch (e: Exception) { ArenaLogger.e("Camera open failed", e); onReady(null) }
    }

    fun saveEvent(label: String? = null){
        val fullSnapshot = mutableListOf<EncodedFrame>()
        videoReplayBuffer.iterator().forEachRemaining { fullSnapshot.add(it) }

        if (fullSnapshot.isEmpty()) {
            ArenaLogger.w("saveEvent: replay buffer is empty — nothing to save")
            isLocalReplaying.set(false)
            postEvent(mapOf("eventSaved" to false, "eventSaveOk" to false))
            return
        }

        // Mandatory IDR-first: trim off any leading frames before the first IDR/SPS.
        val idrIndex = fullSnapshot.indexOfFirst { f ->
            val t = detectFrameType(f.data)
            t == H264FrameType.IDR || t == H264FrameType.SPS
        }
        if (idrIndex == -1) {
            ArenaLogger.w("saveEvent: no IDR in buffer — requesting keyframe, save skipped")
            requestKeyframe()
            isLocalReplaying.set(false)
            postEvent(mapOf("eventSaved" to false, "eventSaveOk" to false))
            return
        }
        val snapshot = fullSnapshot.subList(idrIndex, fullSnapshot.size)

        val saved = manageEvent.save(snapshot, label)
        // eventSaved = "a save is still running" (false once finished); eventSaveOk = whether it worked.
        postEvent(mapOf("eventSaved" to false, "eventSaveOk" to saved))
        //saves video bytes to memory, for a specific event. will be triggered ie when a goal etc the admin will handle this then all cameras in the session will save 15 sec of the replay buffer.
        //the bytes can then be latter pushed as highlights or for whatever the admin needs for.
    }
}

// ===== SUPPORTING TYPES =====
data class CameraConfig(
    val cameraId: String? = null,
    val cameraFacing: CameraFacing = CameraFacing.BACK,
    val width: Int = 1280, val height: Int = 720, val fps: Int? = null
)
enum class CameraFacing { FRONT, BACK }
data class CameraInfoDual(
    val cameraTextureId: Long, val encodedTextureId: Long,
    val cameraFacing: CameraFacing, val isActive: Boolean
)

/**
 * FIX #14/#20 — previewSurface and captureRequestBuilder are fields on CameraHandle.
 * previewSurface: the Surface allocated at camera open, released explicitly on teardown.
 * captureRequestBuilder: allows setZoom to always read a consistent handle+builder pair.
 */
data class CameraHandle(
    val textureId: Long,
    val cameraDevice: CameraDevice,
    val captureSession: CameraCaptureSession,
    val captureRequestBuilder: CaptureRequest.Builder?,   // FIX #20
    val backgroundHandler: Handler,
    val backgroundThread: HandlerThread,
    val surfaceTextureEntry: TextureRegistry.SurfaceTextureEntry,
    val previewSurface: Surface,                          // FIX #14
    val currentCameraId: String,
    val currentFacing: CameraFacing,
    val cameraManager: CameraManager,
    val context: Context,
    val textureRegistry: TextureRegistry,
    val mediaCodecSurface: Surface,
    val config: CameraConfig
) {
    fun getSurfaceTexture(): SurfaceTexture? = surfaceTextureEntry.surfaceTexture()
}

data class EncodedFrame(val data: ByteArray, val presentationTimeUs: Long)

/**
 * FIX #26 — Removed redundant timestamp overwrite. buildRtpHeader already sets bytes 4-7.
 *
 * protect() calls the real AES-GCM SrtpSession.protect() (see Shared.kt) and threads
 * through the new total length (payload + 16-byte auth tag) via RtpPacket.
 */
class ProductionSrtpContext(private val srtpSession: SrtpSession, private val ssrc: Int) {
    fun protect(packet: RtpPacket, timestamp: Long): RtpPacket? = try {
        val newLength = srtpSession.protect(packet.data, 0, packet.length)
        if (newLength < 0) null else RtpPacket(packet.data, newLength)
    } catch (_: Exception) { null }
}

/**
 * FIX #21 — totalBytes is AtomicLong; a @Volatile Long had non-atomic read-modify-write.
 */
class ReplayBuffer(
    @Volatile private var maxFrames: Int      = 30 * 45,
    @Volatile private var maxSpanUs: Long     = 20_000_000L,
    @Volatile private var maxTotalBytes: Long = 150_000_000L
) {
    private val replay     = ConcurrentLinkedDeque<EncodedFrame>()
    private val totalBytes = AtomicLong(0)   // FIX #21

    fun add(f: EncodedFrame) {
        val b = f.data.size.toLong()
        while (totalBytes.get() + b > maxTotalBytes && replay.isNotEmpty())
            totalBytes.addAndGet(-(replay.pollFirst()?.data?.size?.toLong() ?: 0))
        while (replay.size >= maxFrames && replay.isNotEmpty())
            totalBytes.addAndGet(-(replay.pollFirst()?.data?.size?.toLong() ?: 0))
        replay.offerLast(f); totalBytes.addAndGet(b)
        val last = replay.peekLast() ?: return
        while (true) {
            val first = replay.peekFirst() ?: break
            if (last.presentationTimeUs - first.presentationTimeUs <= maxSpanUs) break
            totalBytes.addAndGet(-(replay.pollFirst()?.data?.size?.toLong() ?: 0))
        }
    }

    fun iterator(): Iterator<EncodedFrame> = replay.iterator()
    fun clear() { replay.clear(); totalBytes.set(0) }
    fun size(): Int = replay.size
    /** Most recently added frame, or null if nothing has been encoded yet. Used by
     *  manageNet() to sample a realistic payload for the network speed probe. */
    fun latest(): EncodedFrame? = replay.peekLast()
}