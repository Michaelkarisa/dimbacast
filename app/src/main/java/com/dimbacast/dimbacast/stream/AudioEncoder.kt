package com.dimbacast.dimbacast.stream

import android.content.Context
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaRecorder
import android.os.Handler
import android.os.Looper
import timber.log.Timber
import android.os.Process
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.net.SocketException
import java.security.SecureRandom
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

// SrtpProfile, ConnectionState, SrtpSession defined in Shared.kt

// ===== AUDIO CONFIG =====
data class AudioConfig(
    val sampleRate: Int         = 44100,
    val channelConfig: Int      = AudioFormat.CHANNEL_IN_MONO,
    val audioFormat: Int        = AudioFormat.ENCODING_PCM_16BIT,
    val frameDurationMs: Int    = 20,
    val enableFec: Boolean      = false,   // duplicate-packet redundancy; off by default (AAC is already small)
    val fecRedundancy: Float    = 0.1f,
    val mtu: Int                = 1200,
    val srtpProfile: SrtpProfile = SrtpProfile.AES_GCM_128,
    val rtcpEnabled: Boolean    = true,
    var enableDebugPlayback: Boolean = false,
    /** AAC-LC target bitrate. The video bitrate controller reserves this much of the uplink. */
    val bitrateBps: Int         = DEFAULT_BITRATE_BPS
) {
    companion object { const val DEFAULT_BITRATE_BPS = 150_000 }
}

// ===== STRUCTURED LOGGING =====
object AudioLogger {
    private const val TAG = "ArenaAudio"
    enum class Level { DEBUG, INFO, WARN, ERROR }

    fun log(level: Level, msg: String, t: Throwable? = null, meta: Map<String, Any> = emptyMap()) {
        val line = "[${level.name}] [${System.currentTimeMillis()}] $msg ${if (meta.isNotEmpty()) "| $meta" else ""}"
        when (level) {
            Level.DEBUG -> Timber.d(t, line)
            Level.INFO  -> Timber.i(t, line)
            Level.WARN  -> Timber.w(t, line)
            Level.ERROR -> Timber.e(t, line)
        }
    }
    fun i(msg: String, meta: Map<String, Any> = emptyMap()) = log(Level.INFO,  msg, meta = meta)
    fun w(msg: String, t: Throwable? = null, meta: Map<String, Any> = emptyMap()) = log(Level.WARN,  msg, t, meta)
    fun e(msg: String, t: Throwable? = null, meta: Map<String, Any> = emptyMap()) = log(Level.ERROR, msg, t, meta)
    fun d(msg: String, meta: Map<String, Any> = emptyMap()) = log(Level.DEBUG, msg, meta = meta)
}

// ===== AUDIO METRICS =====
class AudioMetrics(private val enabled: Boolean) {
    private val framesSent    = AtomicLong(0)
    private val bytesSent     = AtomicLong(0)
    private val packetsLost   = AtomicLong(0)
    private val rttMs         = AtomicLong(0)
    private val lastFrameTime = AtomicLong(0)

    fun onFrameSent(size: Int) {
        if (!enabled) return
        framesSent.incrementAndGet(); bytesSent.addAndGet(size.toLong()); lastFrameTime.set(System.currentTimeMillis())
    }
    fun onPacketLost(count: Int) { if (enabled) packetsLost.addAndGet(count.toLong()) }
    fun updateRtt(rtt: Long)     { if (enabled) rttMs.set(rtt) }
    fun getStats(): Map<String, Any> = if (!enabled) emptyMap() else mapOf(
        "frames_sent"       to framesSent.get(),
        "bytes_sent"        to bytesSent.get(),
        "packets_lost"      to packetsLost.get(),
        "rtt_ms"            to rttMs.get(),
        "last_frame_age_ms" to (System.currentTimeMillis() - lastFrameTime.get())
    )
    fun reset() { framesSent.set(0); bytesSent.set(0); packetsLost.set(0); rttMs.set(0); lastFrameTime.set(0) }
}

// ===== SRTP CONTEXT =====
// COMPLETED: was a pass-through stub that also redundantly re-wrote the RTP timestamp
// bytes that buildAudioRtpPacket had already set (same dead-code pattern VideoEncoder's
// FIX #26 removed). protect() now calls the real AES-GCM SrtpSession.protect() (Shared.kt)
// and returns an RtpPacket carrying the new total length (payload + 16-byte auth tag).
class AudioSrtpContext(private val srtpSession: SrtpSession) {
    fun protect(rtpPacket: RtpPacket, timestamp: Long): RtpPacket? {
        return try {
            val newLength = srtpSession.protect(rtpPacket.data, 0, rtpPacket.length)
            if (newLength < 0) null else RtpPacket(rtpPacket.data, newLength)
        } catch (e: Exception) {
            AudioLogger.e("SRTP protect failed", e)
            null
        }
    }
}

// ===== RTCP HANDLER =====
class AudioRtcpHandler(
    private val onRttUpdate: (rtt: Long) -> Unit,
    private val onPacketLoss: (lossPercent: Double) -> Unit
) {
    companion object {
        private const val RTCP_PT_SR = 200
        private const val RTCP_PT_RR = 201
    }
    fun processPacket(data: ByteArray) {
        if (data.size < 8) return
        when (data[1].toInt() and 0x7F) {
            RTCP_PT_SR, RTCP_PT_RR -> handleReport(data)
        }
    }
    private fun handleReport(data: ByteArray) {
        if (data.size >= 8) {
            val fractionLost = (data[4].toInt() and 0xFF) / 256.0
            if (fractionLost > 0.02) onPacketLoss(fractionLost)
        }
        if (data.size >= 24) {
            val ntpMsb = ((data[4].toLong() and 0xFF) shl 56) or ((data[5].toLong() and 0xFF) shl 48)
            val rtt    = System.currentTimeMillis() - (ntpMsb shr 32) * 1000
            onRttUpdate(rtt.coerceAtLeast(0))
        }
    }
}

// ===== DEBUG PLAYBACK (lets you hear the mic locally to verify capture) =====
class AudioDebugPlayback(private val config: AudioConfig, private val enabled: Boolean) {
    // Explicit android.media.AudioTrack to avoid ambiguity with org.webrtc.AudioTrack
    private var player: android.media.AudioTrack? = null
    private val queue  = ArrayBlockingQueue<ByteArray>(100)
    private var thread: Thread? = null
    @Volatile private var running = false

    fun start() {
        if (!enabled) return
        try {
            val minBuf = android.media.AudioTrack.getMinBufferSize(config.sampleRate, config.channelConfig, config.audioFormat)
            player = android.media.AudioTrack(
                AudioManager.STREAM_MUSIC, config.sampleRate, config.channelConfig,
                config.audioFormat, minBuf.coerceAtLeast(config.sampleRate * 2 / 50),
                android.media.AudioTrack.MODE_STREAM
            ).apply { play() }
            running = true
            thread  = Thread({
                while (running) {
                    val frame = queue.poll(50, TimeUnit.MILLISECONDS) ?: continue
                    player?.write(frame, 0, frame.size)
                }
            }, "AudioDebugPlayback").apply { priority = Thread.MAX_PRIORITY; start() }
        } catch (e: Exception) { AudioLogger.e("Debug playback init failed", e) }
    }

    fun queueFrame(data: ByteArray) {
        if (!enabled || !running) return
        if (queue.remainingCapacity() == 0) queue.poll()
        queue.offer(data.copyOf())
    }

    fun stop() {
        running = false
        thread?.join(500); thread = null
        player?.apply { try { stop(); release() } catch (_: Exception) {} }
        player = null; queue.clear()
    }
}

// ===== MAIN AUDIO ENCODER =====
/** What this phone's microphone does on the network. */
enum class AudioRole {
    /** Send only while this camera is on air (default, no commentator). */
    FOLLOW_LIVE,
    /** Commentary microphone: send continuously, whichever camera is on air. */
    SEND_ALWAYS,
    /** Send nothing: another phone is the commentator, or this commentator has muted. Saves upload bandwidth. */
    DO_NOT_SEND,
}

class AudioEncoder(
    private val context: Context,
    private val config: AudioConfig = AudioConfig()
) {
    companion object {
        // Dynamic PT 97 (video is 96). Deliberately NOT the old PCM value 111, so a server that
        // has not been updated cannot play AAC bytes as raw PCM.
        private const val RTP_PAYLOAD_TYPE  = 97
        private const val AAC_MIME          = MediaFormat.MIMETYPE_AUDIO_AAC
        private const val AAC_SAMPLES_PER_FRAME = 1024L
        private const val AU_HEADER_SECTION = 4      // 2-byte AU-headers-length + one 2-byte AU-header
        private const val RTP_HEADER_SIZE   = 12
        private const val RTCP_HEADER_SIZE  = 8
        private const val MAX_FRAME_SIZE    = 4096
        private const val BITRATE_REPORT_MS = 1000L   // report kbps once per second
    }

    // ===== CAPTURE STATE =====
    private var recorder: AudioRecord? = null
    private val isRecording   = AtomicBoolean(false)

    // ===== LIVE/REPLAY CONTROL =====
    private val isLive   = AtomicBoolean(false)

    /** Who this phone's microphone is for. Decided by the session from the delegation state. */
    @Volatile private var audioRole = AudioRole.FOLLOW_LIVE
    private val isReplay = AtomicBoolean(false)
    private val replayBuffer = LinkedBlockingQueue<ByteArray>(
        15_000 / config.frameDurationMs      // 15 s of PCM frames
    )
    private var replayFrames: Array<ByteArray> = emptyArray()

    // ===== NETWORK STATE (decoupled from capture) =====
    private var udpSocket: DatagramSocket? = null
    private var rtcpSocket: DatagramSocket? = null
    private var remoteAddress: InetSocketAddress? = null
    private var srtpContext: AudioSrtpContext? = null
    private var rtcpHandler: AudioRtcpHandler? = null
    private val connectionState  = AtomicReference(ConnectionState.DISCONNECTED)
    private val isNetworkRunning = AtomicBoolean(false)
    private var serverIp: String = ""
    private var audioPort: Int   = 0
    private var streamKey: String = ""
    private var reconnectAttempts = 0

    // ===== RTP STATE =====
    private val rtpSequence        = AtomicInteger(0)
    private val ssrc               = SecureRandom().nextInt() and 0x7FFFFFFF
    // RTP clock rate MUST match the actual audio sample rate (RFC 3550 §5.1 — for
    // audio, the RTP timestamp clock is the sampling frequency). This used to be
    // hardcoded to 48000 while capture ran at config.sampleRate (44100 by default),
    // which silently corrupted every audio RTP timestamp by ~8.8%. Now derived
    // directly from config so it can never drift out of step with the capture rate.
    private val audioClockRate     = config.sampleRate

    // ===== AAC ENCODER STATE (capture thread only, except aacConfig) =====
    private var aacCodec: MediaCodec? = null
    private val aacInfo = MediaCodec.BufferInfo()
    @Volatile private var aacConfig: ByteArray? = null
    private var samplesFed = 0L
    private var aacErrors = 0
    // RTP timestamp of the next AAC frame, in sample-rate units; +1024 per frame (RFC 3550 random start).
    private var aacRtpTs: Long = SecureRandom().nextInt().toLong() and 0xFFFFFFFFL
    private val encodedBytesThisSec = AtomicLong(0)

    // ===== BITRATE TRACKING =====
    // capture_kbps  → PCM bytes captured from mic per second (raw audio workload)
    // network_kbps  → RTP bytes actually sent over UDP per second
    private val captureBytesThisSec = AtomicLong(0)
    private val networkBytesThisSec = AtomicLong(0)
    private val lastBitrateReportMs = AtomicLong(0)
    private val latestCaptureKbps   = AtomicLong(0)
    private val latestNetworkKbps   = AtomicLong(0)

    // ===== CAPTURE SCHEDULER =====
    private val scheduler = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
            runnable.run()
        }, "AudioCapture").apply { priority = Thread.MAX_PRIORITY }
    }
    private val frameSizeBytes: Int
    private val bytesPerSampleFrame: Int

    // ===== FEC =====
    private val dupEvery = if (config.enableFec && config.fecRedundancy > 0f)
        (1f / config.fecRedundancy).toInt().coerceAtLeast(1) else 0
    private var sentCount = 0

    // ===== DEBUG PLAYBACK =====
    private val debugPlayback = AudioDebugPlayback(config, config.enableDebugPlayback)

    // ===== METRICS =====
    private val metrics = AudioMetrics(true)

    // ===== CALLBACKS =====
    private var audioCallback: AudioCallback? = null
    private val mainHandler = Handler(Looper.getMainLooper())

    init {
        val channels      = if (config.channelConfig == AudioFormat.CHANNEL_IN_MONO) 1 else 2
        val bytesPerSample = if (config.audioFormat  == AudioFormat.ENCODING_PCM_16BIT) 2 else 1
        frameSizeBytes    = config.sampleRate * config.frameDurationMs / 1000 * channels * bytesPerSample
        bytesPerSampleFrame = channels * bytesPerSample
    }

    // ===== CALLBACK INTERFACE =====
    interface AudioCallback {
        fun onLogs(log: String)
        fun onEvents(data: Map<String, Any>)
        fun onError(error: String, recoverable: Boolean = true)
        fun onConnectionStateChanged(state: ConnectionState)
        fun onMetrics(stats: Map<String, Any>)
    }

    fun setAudioCallback(cb: AudioCallback?) { audioCallback = cb }
    private fun postLogs(log: String)                        { mainHandler.post { audioCallback?.onLogs(log) } }
    private fun postError(msg: String, recoverable: Boolean) { mainHandler.post { audioCallback?.onError(msg, recoverable) } }
    private fun postConnectionState(s: ConnectionState)      { mainHandler.post { audioCallback?.onConnectionStateChanged(s) } }
    private fun postEvent(data: Map<String, Any>)            { mainHandler.post { audioCallback?.onEvents(data) } }

    // ===== INITIALIZATION (capture + SRTP setup — no network) =====
    // ===== PRE-WARM =====
    // Tracks whether initialize() has already run so startStreaming() → initialize()
    // is a no-op when prewarmInitialize() ran first.
    // stop() sets this back to false so the next session can re-initialize cleanly.
    @Volatile private var isInitialized = false

    // Called by MainActivity.prewarm() on a background thread.
    // Identical to initialize() — exists as a named entry point so the call site
    // in MainActivity is self-documenting ("this is the pre-warm path").
    fun prewarmInitialize(debug: Boolean) {
        config.enableDebugPlayback = debug
        initialize()
    }

    fun initialize() {
        // PRE-WARM: if already initialized (e.g. prewarmInitialize() ran before
        // startCamera's fire-and-forget initialize() call), skip rebuilding the
        // SrtpSession and RtcpHandler — they are still valid from the prewarm.
        if (isInitialized) {
            AudioLogger.d("AudioEncoder.initialize(): already initialised — skipped")
            return
        }
        try {
            val minBuf = AudioRecord.getMinBufferSize(config.sampleRate, config.channelConfig, config.audioFormat)
            if (minBuf <= 0) throw IllegalStateException("Invalid audio buffer size: $minBuf")

            val srtpSession = SrtpSession.Builder()
                .setSrtpProtectionProfile(when (config.srtpProfile) {
                    SrtpProfile.AES_GCM_128             -> SrtpSession.SRTP_PROFILE_AES_GCM_128
                    SrtpProfile.AES_CM_128_HMAC_SHA1_80 -> SrtpSession.SRTP_PROFILE_AES128_CM_SHA1_80
                }).build()
            srtpContext = AudioSrtpContext(srtpSession)

            if (config.rtcpEnabled) {
                rtcpHandler = AudioRtcpHandler(
                    onRttUpdate  = { metrics.updateRtt(it) },
                    onPacketLoss = { loss ->
                        metrics.onPacketLost((loss * 100).toInt())
                        if (loss > 0.05) postLogs("High audio packet loss: ${"%.1f".format(loss * 100)}%")
                    }
                )
            }
            startAacEncoder()
            if (config.enableDebugPlayback) debugPlayback.start()

            isInitialized = true
            AudioLogger.i("AudioEncoder initialised", mapOf(
                "sampleRate" to config.sampleRate, "frameMs" to config.frameDurationMs, "fec" to config.enableFec
            ))
        } catch (e: Exception) {
            AudioLogger.e("AudioEncoder init failed", e)
            postError("Audio initialisation failed: ${e.message}", false)
        }
    }

    // ===== START STREAMING (opens AudioRecord + UDP socket) =====
    // Audio capture and network are started together here because AudioRecord
    // always runs — it just doesn't send packets when network is down.
    fun startStreaming(data: Map<String, Any>) {
        serverIp  = data["ip"]       as? String ?: ""
        audioPort = (data["aPort"]   as? Number)?.toInt() ?: 0
        streamKey = data["matchId"] as? String ?: ""

        if (serverIp.isEmpty() || audioPort <= 0) {
            postError("Invalid audio server address: $serverIp:$audioPort", false); return
        }

        Thread({
            if (!isInitialized) initialize()
            if (aacCodec == null) { postError("Audio encoder unavailable — audio disabled", false); return@Thread }
            // ---- Step 1: Open AudioRecord (capture independent of network) ----
            try {
                val minBuf = AudioRecord.getMinBufferSize(config.sampleRate, config.channelConfig, config.audioFormat)
                recorder = AudioRecord(
                    MediaRecorder.AudioSource.MIC, config.sampleRate,
                    config.channelConfig, config.audioFormat,
                    minBuf.coerceAtLeast(frameSizeBytes * 4)
                ).apply {
                    if (state != AudioRecord.STATE_INITIALIZED) throw IllegalStateException("AudioRecord init failed")
                    startRecording()
                }
                isRecording.set(true)
                AudioLogger.i("AudioRecord started")
            } catch (e: Exception) {
                AudioLogger.e("AudioRecord failed — capture disabled", e)
                postError("Microphone capture failed: ${e.message}", false)
                return@Thread   // Fatal — cannot stream without a microphone
            }

            // ---- Step 2: Open UDP socket (failure here must NOT stop capture) ----
            connectNetwork()

            // ---- Step 3: Start frame capture loop ----
            lastBitrateReportMs.set(System.currentTimeMillis())
            val periodMs = config.frameDurationMs.toLong()
            scheduler.scheduleAtFixedRate(::captureAndSendFrame, 0, periodMs, TimeUnit.MILLISECONDS)
        }, "AudioStartThread").start()
    }

    // ===== NETWORK CONNECTION (safe to call multiple times for reconnect) =====
    private fun connectNetwork() {
        try {
            remoteAddress = InetSocketAddress(serverIp, audioPort)
            connectionState.set(ConnectionState.CONNECTING)
            postConnectionState(ConnectionState.CONNECTING)

            udpSocket = DatagramSocket().apply {
                connect(remoteAddress)
                sendBufferSize    = 256 * 1024
                receiveBufferSize = 256 * 1024
                trafficClass      = 0x10
            }

            if (config.rtcpEnabled) {
                rtcpSocket = DatagramSocket().apply {
                    connect(InetSocketAddress(serverIp, audioPort + 1))
                    receiveBufferSize = 128 * 1024
                }
                startRtcpReceiver()
            }

            isNetworkRunning.set(true)
            reconnectAttempts = 0
            connectionState.set(ConnectionState.CONNECTED)
            postConnectionState(ConnectionState.CONNECTED)
            AudioLogger.i("Audio network connected", mapOf("server" to "$serverIp:$audioPort"))

        } catch (e: Exception) {
            // Network failure — capture continues, packets are silently dropped
            AudioLogger.w("Audio network connect failed — capture continues without sending", e)
            connectionState.set(ConnectionState.FAILED)
            postConnectionState(ConnectionState.FAILED)
            postError("Audio network unavailable: ${e.message}", true)
        }
    }

    // ===== CAPTURE & SEND LOOP =====
    private fun captureAndSendFrame() {
        // Guard: must be recording
        if (!isRecording.get() || recorder?.recordingState != AudioRecord.RECORDSTATE_RECORDING) return

        val buffer    = ByteArray(frameSizeBytes)
        val bytesRead = try {
            recorder?.read(buffer, 0, buffer.size) ?: 0
        } catch (e: Exception) {
            AudioLogger.w("AudioRecord read failed", e); 0
        }
        if (bytesRead <= 0) return

        // Track capture bytes for kbps
        captureBytesThisSec.addAndGet(bytesRead.toLong())

        // Keep rolling replay buffer filled regardless of network or live state
        if (replayBuffer.remainingCapacity() == 0) replayBuffer.poll()
        replayBuffer.offer(buffer.copyOfRange(0, bytesRead))

        // Decide which frame to send (live vs replay)
        // A commentary microphone always sends the live voice, never a replayed buffer.
        val frameData: ByteArray = if (isReplay.get() && audioRole != AudioRole.SEND_ALWAYS) {
            val frames = replayFrames
            if (frames.isEmpty()) { isReplay.set(false); buffer.copyOfRange(0, bytesRead) }
            else {
                replayFrames = frames.drop(1).toTypedArray()
                frames.first()
            }
        } else {
            buffer.copyOfRange(0, bytesRead)
        }

        // Local debug playback (always, regardless of network)
        debugPlayback.queueFrame(frameData)

        // Bitrate reporting
        reportBitrates()

        // Always feed the AAC encoder (even when not live) so its timeline stays continuous;
        // its output is only packetised and sent while connected and live.
        val allowed = when (audioRole) {
            AudioRole.FOLLOW_LIVE -> isLive.get()      // the on-air camera's microphone (default)
            AudioRole.SEND_ALWAYS -> true              // the commentary microphone
            AudioRole.DO_NOT_SEND -> false             // someone else commentates, or the commentator is muted
        }
        val sending = connectionState.get() == ConnectionState.CONNECTED && allowed
        try {
            feedEncoder(frameData)
            drainEncoder(sending)
            aacErrors = 0
        } catch (e: Exception) {
            AudioLogger.w("AAC encode failed", e)
            if (++aacErrors >= 10) recoverAacEncoder()
        }
    }

    // ===== AAC ENCODER (MediaCodec) =====
    // PCM -> AAC-LC at config.bitrateBps (150 kbps default). Raw AAC access units (no ADTS)
    // are sent one per RTP packet using the RFC 3640 "AAC-hbr" payload layout.
    private fun startAacEncoder() {
        val channels = if (config.channelConfig == AudioFormat.CHANNEL_IN_MONO) 1 else 2
        val fmt = MediaFormat.createAudioFormat(AAC_MIME, config.sampleRate, channels).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE, config.bitrateBps)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, frameSizeBytes * 4)
        }
        val codec = MediaCodec.createEncoderByType(AAC_MIME)
        try {
            codec.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            codec.start()
        } catch (e: Exception) {
            try { codec.release() } catch (_: Exception) {}
            throw e
        }
        aacCodec = codec
        samplesFed = 0L
        AudioLogger.i("AAC encoder started", mapOf(
            "bitrate" to config.bitrateBps, "rate" to config.sampleRate, "ch" to channels, "codec" to codec.name))
    }

    private fun releaseAacEncoder() {
        aacCodec?.let {
            try { it.stop() } catch (_: Exception) {}
            try { it.release() } catch (_: Exception) {}
        }
        aacCodec = null
    }

    private fun recoverAacEncoder() {
        aacErrors = 0
        AudioLogger.w("Restarting AAC encoder after repeated failures")
        releaseAacEncoder()
        try { startAacEncoder() } catch (e: Exception) {
            AudioLogger.e("AAC encoder restart failed", e)
            postError("Audio encoder failed: ${e.message}", false)
        }
    }

    /** Queues one PCM chunk. PTS comes from the sample count, so it is exact and gap-free. */
    private fun feedEncoder(pcm: ByteArray) {
        val codec = aacCodec ?: return
        var off = 0
        while (off < pcm.size) {
            val idx = codec.dequeueInputBuffer(10_000L)
            if (idx < 0) { AudioLogger.w("AAC input busy — dropped ${pcm.size - off} PCM bytes"); return }
            val buf = codec.getInputBuffer(idx)
            if (buf == null) { codec.queueInputBuffer(idx, 0, 0, 0L, 0); return }
            buf.clear()
            val n = minOf(buf.remaining(), pcm.size - off)
            buf.put(pcm, off, n)
            val ptsUs = samplesFed * 1_000_000L / config.sampleRate
            codec.queueInputBuffer(idx, 0, n, ptsUs, 0)
            samplesFed += n / bytesPerSampleFrame
            off += n
        }
    }

    /** Pulls every finished AAC frame; packetises and sends them when [sending], else discards. */
    private fun drainEncoder(sending: Boolean) {
        val codec = aacCodec ?: return
        while (true) {
            val idx = codec.dequeueOutputBuffer(aacInfo, 0L)
            if (idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) continue
            if (idx < 0) return                                    // INFO_TRY_AGAIN_LATER
            try {
                val out = codec.getOutputBuffer(idx)
                val size = aacInfo.size
                if (out != null && size > 0) {
                    out.position(aacInfo.offset); out.limit(aacInfo.offset + size)
                    if ((aacInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                        val asc = ByteArray(size); out.get(asc)
                        aacConfig = asc
                        postEvent(mapOf(
                            "event" to "audio_config", "codec" to "aac-lc",
                            "asc_hex" to asc.joinToString("") { "%02x".format(it) },
                            "sample_rate" to config.sampleRate,
                            "channels" to (if (config.channelConfig == AudioFormat.CHANNEL_IN_MONO) 1 else 2),
                            "bitrate_bps" to config.bitrateBps, "payload_type" to RTP_PAYLOAD_TYPE
                        ))
                    } else {
                        encodedBytesThisSec.addAndGet(size.toLong())
                        val ts = aacRtpTs
                        aacRtpTs = (aacRtpTs + AAC_SAMPLES_PER_FRAME) and 0xFFFFFFFFL
                        if (sending) {
                            val au = ByteArray(size); out.get(au)
                            sendAacAu(au, ts)
                        }
                    }
                }
            } finally {
                codec.releaseOutputBuffer(idx, false)
            }
        }
    }

    private fun sendAacAu(au: ByteArray, timestamp: Long) {
        val pkt = buildAacRtpPacket(au, timestamp) ?: return
        srtpContext?.let { srtp ->
            srtp.protect(pkt, timestamp)?.let { protectedPkt ->
                sendUdpPacket(protectedPkt)
                // Optional redundancy: a byte-identical copy of the PROTECTED packet. Same
                // seq + same ciphertext, so no GCM nonce is reused; the receiver de-duplicates.
                if (dupEvery > 0 && ++sentCount % dupEvery == 0) sendUdpPacket(protectedPkt)
            }
        }
        metrics.onFrameSent(au.size)
    }

    /**
     * RFC 3640 AAC-hbr RTP packet (sizeLength=13, indexLength=3, indexDeltaLength=3), one AU:
     *   [RTP header 12][AU-headers-length=16 bits][AU-header: 13-bit size | 3-bit index=0][AU]
     * followed by SrtpSession.AUTH_TAG_LENGTH bytes of headroom for the GCM tag.
     * Returns null if the AU cannot fit in one packet (cannot happen at <= 288 kbps/channel).
     */
    private fun buildAacRtpPacket(au: ByteArray, timestamp: Long): RtpPacket? {
        if (au.size > config.mtu - RTP_HEADER_SIZE - AU_HEADER_SECTION - SrtpSession.AUTH_TAG_LENGTH) {
            AudioLogger.w("AAC frame of ${au.size} bytes does not fit one packet — dropped"); return null
        }
        val validLength = RTP_HEADER_SIZE + AU_HEADER_SECTION + au.size
        val pkt = ByteArray(validLength + SrtpSession.AUTH_TAG_LENGTH)
        pkt[0] = 0x80.toByte()                                   // V=2, P=0, X=0, CC=0
        pkt[1] = (0x80 or (RTP_PAYLOAD_TYPE and 0x7F)).toByte()  // M=1 (whole AU), PT
        val seq = rtpSequence.getAndIncrement()
        pkt[2] = (seq shr 8).toByte(); pkt[3] = seq.toByte()
        pkt[4] = (timestamp shr 24).toByte(); pkt[5] = (timestamp shr 16).toByte()
        pkt[6] = (timestamp shr 8).toByte();  pkt[7] = timestamp.toByte()
        pkt[8] = (ssrc shr 24).toByte(); pkt[9] = (ssrc shr 16).toByte()
        pkt[10] = (ssrc shr 8).toByte(); pkt[11] = ssrc.toByte()
        pkt[12] = 0x00; pkt[13] = 0x10                           // AU-headers-length = 16 bits
        pkt[14] = (au.size shr 5).toByte()                       // AU-size, high 8 of 13 bits
        pkt[15] = ((au.size and 0x1F) shl 3).toByte()            // low 5 bits | AU-Index = 0
        System.arraycopy(au, 0, pkt, RTP_HEADER_SIZE + AU_HEADER_SECTION, au.size)
        return RtpPacket(pkt, validLength)
    }

    /** AudioSpecificConfig the receiver needs to decode (2 bytes: 12 08 for AAC-LC 44.1 kHz mono). */
    fun getAudioSpecificConfig(): ByteArray? = aacConfig

    // ===== UDP SEND — graceful; never stops capture =====
    private fun sendUdpPacket(packet: RtpPacket) {
        try {
            udpSocket?.send(DatagramPacket(packet.data, packet.length, remoteAddress))
            networkBytesThisSec.addAndGet(packet.length.toLong())
        } catch (e: SocketException) {
            AudioLogger.w("Audio UDP send failed — will reconnect", e)
            handleNetworkError(e)
        } catch (e: Exception) {
            AudioLogger.w("Audio UDP send error (dropped packet)", e)
        }
    }

    // ===== BITRATE REPORTING =====
    private fun reportBitrates() {
        val now  = System.currentTimeMillis()
        val last = lastBitrateReportMs.get()
        if (now - last < BITRATE_REPORT_MS) return
        if (!lastBitrateReportMs.compareAndSet(last, now)) return

        val capBytes  = captureBytesThisSec.getAndSet(0)
        val netBytes  = networkBytesThisSec.getAndSet(0)
        val encBytes  = encodedBytesThisSec.getAndSet(0)
        val capKbps   = capBytes * 8L / 1000L
        val netKbps   = netBytes * 8L / 1000L
        latestCaptureKbps.set(capKbps)
        latestNetworkKbps.set(netKbps)

        postEvent(mapOf(
            "audio_capture_kbps" to capKbps,   // PCM throughput from mic
            "audio_network_kbps" to netKbps,   // RTP bytes sent over UDP
            "audio_encoded_kbps" to (encBytes * 8L / 1000L),   // AAC output of the encoder
            "audio_alive"        to (connectionState.get() == ConnectionState.CONNECTED)
        ))
    }

    // ===== RTCP RECEIVER =====
    private fun startRtcpReceiver() {
        Thread({
            while (isNetworkRunning.get()) {
                try {
                    val buf = ByteArray(config.mtu)
                    val pkt = DatagramPacket(buf, buf.size)
                    rtcpSocket?.receive(pkt)
                    if (pkt.length >= RTCP_HEADER_SIZE) rtcpHandler?.processPacket(buf.copyOf(pkt.length))
                } catch (e: SocketException) {
                    if (!isNetworkRunning.get()) break
                    Thread.sleep(10)
                } catch (e: Exception) {
                    Thread.sleep(50)
                }
            }
        }, "AudioRtcpReceiver").apply { isDaemon = true; start() }
    }

    // ===== NETWORK ERROR HANDLING (capture never stopped) =====
    private fun handleNetworkError(e: Exception) {
        if (connectionState.get() == ConnectionState.CONNECTED) {
            connectionState.set(ConnectionState.RECONNECTING)
            postConnectionState(ConnectionState.RECONNECTING)
            attemptReconnect()
        }
    }

    private fun attemptReconnect() {
        Thread({
            var attempts = 0
            while (attempts < 5 && isRecording.get()) {
                try {
                    Thread.sleep(2000L * (1L shl attempts))
                    AudioLogger.i("Audio reconnect attempt ${attempts + 1}")
                    udpSocket?.close()
                    udpSocket = DatagramSocket().apply {
                        connect(remoteAddress)
                        sendBufferSize    = 256 * 1024
                        receiveBufferSize = 256 * 1024
                    }
                    connectionState.set(ConnectionState.CONNECTED)
                    postConnectionState(ConnectionState.CONNECTED)
                    AudioLogger.i("Audio reconnected")
                    return@Thread
                } catch (e: Exception) {
                    AudioLogger.w("Audio reconnect attempt ${attempts + 1} failed", e)
                    attempts++
                }
            }
            // Exhausted — mark failed, capture still running
            connectionState.set(ConnectionState.FAILED)
            postConnectionState(ConnectionState.FAILED)
            postError("Audio reconnect failed after $attempts attempts — capture continues", true)
        }, "AudioReconnectThread").apply { isDaemon = true; start() }
    }

    // ===== CONTROL =====
    /** Capture and the AAC timeline keep running in every role; only the network send changes. */
    fun setAudioRole(role: AudioRole) {
        if (audioRole == role) return
        audioRole = role
        AudioLogger.i("Audio role $role")
    }

    fun setLive(live: Boolean) {
        isLive.set(live)
        AudioLogger.i("Audio live ${if (live) "ON" else "OFF"}")
    }

    fun setReplay(replay: Boolean) {
        isReplay.set(replay)
        isLive.set(replay)
        if (replay) {
            replayFrames = replayBuffer.toTypedArray()
            postLogs("Audio replay: ${replayFrames.size} frames queued")
        } else {
            replayFrames = emptyArray()
            postLogs("Audio replay disabled")
        }
    }

    // ===== STOP =====
    // Capture and network are torn down together; both fail gracefully.
    fun stop() {
        AudioLogger.i("Stopping AudioEncoder")
        isRecording.set(false)
        isNetworkRunning.set(false)
        connectionState.set(ConnectionState.DISCONNECTED)

        // Shutdown capture scheduler first so no more frames are attempted
        try { scheduler.shutdownNow(); scheduler.awaitTermination(500, TimeUnit.MILLISECONDS) }
        catch (_: Exception) {}

        // Release the AAC encoder (capture thread has stopped, so nothing is inside it)
        releaseAacEncoder(); aacConfig = null

        // Release AudioRecord
        recorder?.apply {
            try { if (recordingState == AudioRecord.RECORDSTATE_RECORDING) stop(); release() }
            catch (e: Exception) { AudioLogger.w("AudioRecord release error", e) }
        }
        recorder = null

        // Release network (safe even if never connected)
        try { udpSocket?.close()  } catch (_: Exception) {}
        try { rtcpSocket?.close() } catch (_: Exception) {}
        udpSocket  = null; rtcpSocket = null; remoteAddress = null; srtpContext = null

        // Debug playback
        try { debugPlayback.stop() } catch (_: Exception) {}

        replayBuffer.clear()
        metrics.reset()
        // PRE-WARM: reset so the next session's initialize() runs in full.
        isInitialized = false
        AudioLogger.i("AudioEncoder stopped")
    }
}