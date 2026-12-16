package com.dimbacast.dimbacast.stream

import android.annotation.SuppressLint
import android.app.ActivityManager
import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import android.util.Log
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.net.SocketTimeoutException
import java.security.SecureRandom
import java.security.cert.CertificateParsingException
import java.security.cert.X509Certificate
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLException
import javax.net.ssl.SSLPeerUnverifiedException
import javax.net.ssl.SSLSocket
import kotlin.coroutines.resume

/** What the camera pipeline returns when a camera (re)starts. Texture ids are null when unavailable. */
data class CameraInfo(
    val textureId: Long? = null,
    val encodedTextureId: Long? = null,
    val maxZoom: Double? = null,
    val minZoom: Double? = null,
    val isFront: Boolean? = null,
) {
    val hasTexture: Boolean get() = textureId != null || encodedTextureId != null
}

/**
 * Pure-Kotlin bridge to the camera/encoder pipeline, the TLS control socket, device telemetry and the
 * saved-event store. Replaces the old Flutter MethodChannel/EventChannel layer: the UI calls these
 * functions directly and collects the flows.
 */
class NativeBridge(private val app: Application) {

    companion object {
        private const val TAG = "ArenaBridge"
        private const val SOCKET_TIMEOUT         = 10_000
        private const val SOCKET_BUFFER_SIZE     = 4096
        private const val MAX_RECONNECT_ATTEMPTS = 5
        private const val RECONNECT_BASE_DELAY   = 1_000L
        private const val COMMAND_POLL_INTERVAL  = 15L
        private const val COMMAND_IDLE_DELAY     = 100L
        private const val TLS_PROTOCOL           = "TLSv1.3"
    }

    // ===== PUBLIC STREAMS =====
    private fun <T> flow() = MutableSharedFlow<T>(extraBufferCapacity = 256, onBufferOverflow = kotlinx.coroutines.channels.BufferOverflow.DROP_OLDEST)
    private val _logs = flow<Map<String, Any?>>()
    private val _commands = flow<Map<String, Any?>>()
    private val _data = flow<Map<String, Any?>>()
    private val _batteryTemp = MutableStateFlow<Double?>(null)
    private val _thermal = MutableStateFlow(0)

    /** Log lines: {message, timestamp, level}. */
    val logs: SharedFlow<Map<String, Any?>> = _logs.asSharedFlow()
    /** Server → app messages (users list, goals, phase changes, ...). */
    val commands: SharedFlow<Map<String, Any?>> = _commands.asSharedFlow()
    /** Encoder / network / replay stats. */
    val data: SharedFlow<Map<String, Any?>> = _data.asSharedFlow()
    /** Battery temperature in °C (null until the first reading). */
    val batteryTemperature: StateFlow<Double?> = _batteryTemp.asStateFlow()
    /** Thermal status 0 (none) … 6 (shutdown). */
    val thermalStatus: StateFlow<Int> = _thermal.asStateFlow()

    /** Saved replay snapshots and their encoded .mp4 files. */
    val events = EventManager(app)

    // ===== COROUTINE SCOPES =====
    // var so they can be replaced after stopCameraAndReset without cancelling the bridge.
    @Volatile private var bridgeScope = newBridgeScope()

    private fun newBridgeScope() = CoroutineScope(
        SupervisorJob() + Dispatchers.IO + CoroutineExceptionHandler { _, t ->
            Log.e(TAG, "Unhandled coroutine error", t)
            sendLogs("BRIDGE_ERROR: ${t.message}")
        }
    )

    // ===== STATE =====
    private val commandQueue           = ConcurrentLinkedQueue<Map<String, Any>>()
    private val isSocketRunning        = AtomicBoolean(false)
    private val isCleanedUp            = AtomicBoolean(false)
    private val connectionMutex        = Mutex()

    private var audioEncoder: AudioEncoder? = null
    private var cameraPlugin: CameraPlugin = CameraPlugin(app, TextureRegistry())
    private var socket: SSLSocket? = null
    private var socketOutput: DataOutputStream? = null
    private var batteryReceiver: BroadcastReceiver? = null
    private lateinit var sslContext: SSLContext

    private enum class SocketState { DISCONNECTED, CONNECTING, CONNECTED, RECONNECTING, FAILED }
    @Volatile private var socketState = SocketState.DISCONNECTED
    private var serverHost = ""
    private var serverPort = 0
    private val receiveBuffer     = ByteArrayOutputStream(SOCKET_BUFFER_SIZE * 4)
    private val receiveBufferLock = Object()

    private fun getSystemService(name: String): Any? = app.getSystemService(name)
    private fun <T> getSystemService(cls: Class<T>): T? = app.getSystemService(cls)

    // ===== TLS =====
    // Trusts whatever CA the device OS already trusts (the standard Android system
    // root store) instead of pinning a certificate bundled into the app. This means:
    //   - The server must present a certificate issued by a public CA for the
    //     domain name it's connected on (e.g. Let's Encrypt for stream.switch6.com).
    //   - The server can rotate/renew that certificate at any time without an app
    //     update, since nothing about it is baked into the APK.
    //   - `host` passed to connectWithTlsRetry() MUST be a domain name, not a bare
    //     IP — a publicly trusted CA cert is issued for a hostname, and hostname
    //     verification below checks the cert against that hostname.
    private fun initializeTlsContext() {
        try {
            sslContext = SSLContext.getInstance(TLS_PROTOCOL).apply { init(null, null, SecureRandom()) }
            Log.i(TAG, "TLS context ready — trusting device OS root store")
        } catch (e: Exception) {
            Log.e(TAG, "TLS($TLS_PROTOCOL) init failed — falling back to platform default TLS", e)
            sslContext = SSLContext.getInstance("TLS").apply { init(null, null, SecureRandom()) }
        }
    }

    // ===== CAMERA API =====

    /** Warms the encoder + camera pipeline ahead of [startCamera]. [quality] is a {"w","h"} map. */
    fun prewarm(quality: Any?, debug: Boolean) {
        val requested = CameraPlugin.parseQuality(quality)
        Log.i(TAG, "Pre-warm started")
        bridgeScope.launch {
            try { audioEncoder?.prewarmInitialize(debug) }
            catch (e: Exception) { Log.w(TAG, "Audio pre-warm failed — will retry on startCamera", e) }
        }
        cameraPlugin.prewarmEncoder(requested, debug)
    }

    private fun idOrNull(v: Long?): Long? = v?.takeIf { it >= 0 }

    /**
     * Starts the camera, encoder and audio. [data] carries ip / vPort / matchId / quality / debug and the
     * rest of the session parameters. The socket and audio start fire-and-forget once the camera is up.
     */
    suspend fun startCamera(data: Map<String, Any>): CameraInfo = suspendCancellableCoroutine { cont ->
        cameraPlugin.startCamera(CameraFacing.BACK, data = data) { camId, encId, max, min, front ->
            if (cont.isActive) cont.resume(CameraInfo(idOrNull(camId), idOrNull(encId), max?.toDouble(), min?.toDouble(), front))

            val host    = data["ip"] as? String ?: ""
            val port    = (data["vPort"] as? Number)?.toInt() ?: 0
            val matchId = data["matchId"] as? String ?: ""
            bridgeScope.launch {
                try { cameraPlugin.initializeSocket(host, port, matchId) }
                catch (e: Exception) { Log.e(TAG, "Video socket init failed", e); sendLogs("VIDEO_SOCKET_ERROR: ${e.message}") }
            }
            bridgeScope.launch {
                try {
                    audioEncoder?.initialize()
                    audioEncoder?.startStreaming(data)
                } catch (e: Exception) { Log.e(TAG, "Audio start failed", e); sendLogs("AUDIO_ERROR: ${e.message}") }
            }
        }
    }

    suspend fun switchCamera(): CameraInfo = suspendCancellableCoroutine { cont ->
        cameraPlugin.switchCamera { camId, encId, max, min, front ->
            if (cont.isActive) cont.resume(CameraInfo(idOrNull(camId), idOrNull(encId), max?.toDouble(), min?.toDouble(), front))
        }
    }

    fun setZoom(zoom: Float) = cameraPlugin.setZoom(zoom)

    fun setLive(live: Boolean) { cameraPlugin.setLive(live); audioEncoder?.setLive(live) }
    fun setReplay() { cameraPlugin.setReplay(true); audioEncoder?.setReplay(true) }

    /** Tells the audio encoder whether this phone is the commentary mic, silent, or follows its camera. */
    fun setAudioRole(role: AudioRole) { audioEncoder?.setAudioRole(role) }
    fun stopStreaming() = setLive(false)

    /** TESTING/DEBUG ONLY — drains the local replay buffer into the encoded preview texture. */
    fun localReplay() = cameraPlugin.localReplay()
    fun cancelLocalReplay() = cameraPlugin.cancelLocalReplay()
    fun debugTextureId(): Long? = idOrNull(cameraPlugin.getDebugTextureId())

    /**
     * Tears down the current session's native resources, recreates the camera plugin + audio encoder,
     * resets scopes and guards so the next session starts clean.
     */
    suspend fun stopCameraAndReset() {
        try { cameraPlugin.stopCamera() } catch (e: Exception) { Log.e(TAG, "Camera stop error", e) }
        try { audioEncoder?.stop() }      catch (e: Exception) { Log.e(TAG, "Audio stop error", e) }

        socketState = SocketState.DISCONNECTED
        isSocketRunning.set(false)
        try { socketOutput?.close() } catch (_: Exception) {}
        try { socket?.close() }       catch (_: Exception) {}
        socketOutput = null; socket = null
        synchronized(receiveBufferLock) { receiveBuffer.reset() }
        commandQueue.clear()

        // CameraPlugin must be recreated: stopCamera() releases the encoder, input surface, preview
        // decoder, preview texture, camera device and capture session with no public reset API.
        cameraPlugin = CameraPlugin(app, TextureRegistry())
        audioEncoder = AudioEncoder(app)
        setupCallbacks()

        bridgeScope = newBridgeScope()
        isCleanedUp.set(false)
        Log.i(TAG, "stopCameraAndReset complete")
    }

    // ===== OPTIMISTIC LOCAL EVENT SAVE =====

    /** Builds the readable file name for a saved clip (teams, minute, camera, date). Set by the streaming session. */
    @Volatile var eventLabelProvider: (() -> String?)? = null

    private fun currentEventLabel(): String? = try { eventLabelProvider?.invoke() } catch (_: Exception) { null }
    @Volatile private var lastLocalSaveMs = 0L
    private val LOCAL_SAVE_DEDUPE_MS = 10_000L

    /**
     * Saves the replay buffer on THIS phone right now, without waiting for (or needing) the server. Called
     * the moment the user taps Save, in parallel with the command to the server, so the clip exists even
     * when the network is slow or down. Runs off the main thread (it writes to disk).
     */
    fun saveEventNow(label: String? = null) {
        lastLocalSaveMs = System.currentTimeMillis()
        bridgeScope.launch {
            try { cameraPlugin.saveEvent(label ?: currentEventLabel()) }
            catch (e: Exception) {
                Log.e(TAG, "Local event save failed", e)
                sendData(mapOf("eventSaved" to false, "eventSaveOk" to false))
            }
        }
    }

    // ===== BATTERY / THERMAL =====

    /** One-shot battery level 0–100. */
    fun batteryLevel(): Int = try {
        val bm = getSystemService(BatteryManager::class.java)
        val level = bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: -1
        if (level >= 0) level else 0
    } catch (_: Exception) { 0 }

    private fun startBatteryMonitoring() {
        batteryReceiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context, intent: Intent) {
                if (isCleanedUp.get()) return
                val temp = intent.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, -1) / 10.0
                if (temp > 0) { _batteryTemp.value = temp; cameraPlugin.setTemp(temp) }
            }
        }
        // The sticky broadcast delivers the current reading immediately.
        app.registerReceiver(batteryReceiver, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
    }

    private fun stopBatteryMonitoring() {
        batteryReceiver?.let { try { app.unregisterReceiver(it) } catch (_: Exception) {} }
        batteryReceiver = null
    }

    // PowerManager.OnThermalStatusChangedListener is API 29+; typed as Any to avoid API-level compile errors.
    private var thermalListener: Any? = null

    @SuppressLint("NewApi")
    private fun startThermalMonitoring() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) { _thermal.value = 0; return }
        val pm = getSystemService(PowerManager::class.java) ?: return
        val listener = PowerManager.OnThermalStatusChangedListener { status ->
            if (!isCleanedUp.get()) _thermal.value = status
        }
        thermalListener = listener
        _thermal.value = pm.currentThermalStatus
        pm.addThermalStatusListener(listener)
    }

    @SuppressLint("NewApi")
    private fun stopThermalMonitoring() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        val listener = thermalListener as? PowerManager.OnThermalStatusChangedListener ?: return
        val pm = getSystemService(PowerManager::class.java) ?: return
        try { pm.removeThermalStatusListener(listener) } catch (_: Exception) {}
        thermalListener = null
    }

    // ===== COMMAND SOCKET API =====

    /** Queues one command for the server. Returns false when the queue refuses it. */
    fun sendCommand(command: Map<String, Any>): Boolean = commandQueue.offer(command)

    /** Opens the TLS control socket. [host] MUST be a domain name (hostname verification). */
    suspend fun initialiseCommand(host: String, port: Int) {
        connectionMutex.withLock {
            if (socketState != SocketState.DISCONNECTED) {
                Log.w(TAG, "Command socket already ${socketState.name}"); return
            }
            socketState = SocketState.CONNECTING
        }
        bridgeScope.launch {
            try {
                serverHost = host
                serverPort = port
                if (serverHost.isEmpty() || serverPort <= 0) throw IllegalArgumentException("Invalid host/port: $serverHost:$serverPort")
                connectWithTlsRetry(serverHost, serverPort)
            } catch (e: Exception) {
                Log.e(TAG, "Command socket init failed", e)
                connectionMutex.withLock { socketState = SocketState.FAILED }
                sendLogs("SOCKET_ERROR: ${e.message}")
            }
        }
    }


    // ===== TLS DIAGNOSTICS =====
    /**
     * Builds a human-readable explanation of *why* hostname verification failed:
     * what we connected to, and what name(s) the presented cert is actually valid
     * for (its DNS Subject Alternative Names, falling back to the Subject CN if a
     * cert has no SANs at all — the pre-SAN convention some older/self-signed
     * certs still use, though modern verifiers no longer honour it for matching).
     * Never throws — cert parsing failures degrade to a shorter message instead
     * of masking the real SSLPeerUnverifiedException with a new exception.
     */
    private fun describeCertMismatch(expectedHost: String, peerCertificates: Array<java.security.cert.Certificate>): String {
        val cert = peerCertificates.firstOrNull() as? X509Certificate
            ?: return "expected host '$expectedHost'; no X.509 certificate presented"
        val sans = try {
            // subjectAlternativeNames entries are [type: Int, value: Any]; type 2 = DNS name (RFC 5280 §4.2.1.6).
            cert.subjectAlternativeNames?.filter { it.getOrNull(0) == 2 }?.mapNotNull { it.getOrNull(1) as? String }
        } catch (e: CertificateParsingException) {
            null
        }
        val presented = if (sans.isNullOrEmpty())
            "CN='${cert.subjectDN?.name ?: "unknown"}' (no DNS SANs present)"
        else
            "SANs=$sans"
        return "expected host '$expectedHost'; certificate is valid for $presented"
    }

    // ===== TLS SOCKET =====
    private suspend fun connectWithTlsRetry(host: String, port: Int) {
        var attempts = 0
        while (attempts < MAX_RECONNECT_ATTEMPTS && !isCleanedUp.get()) {
            try {
                val s = sslContext.socketFactory.createSocket(host, port) as SSLSocket
                s.apply {
                    enabledProtocols    = arrayOf(TLS_PROTOCOL, "TLSv1.2")
                    enabledCipherSuites = supportedCipherSuites
                        .filter { it.contains("GCM") || it.contains("CHACHA20") }
                        .toTypedArray()
                    soTimeout  = SOCKET_TIMEOUT
                    tcpNoDelay = true
                    keepAlive  = true
                }
                s.startHandshake()

                // Raw SSLSocket validates the CA chain during the handshake above, but
                // (unlike HttpsURLConnection) it does NOT check that the cert's hostname
                // actually matches the address we connected to. Do that check explicitly,
                // using the same verifier Android's own HTTPS stack uses.
                val hostnameVerifier = HttpsURLConnection.getDefaultHostnameVerifier()
                if (!hostnameVerifier.verify(host, s.session)) {
                    val detail = describeCertMismatch(host, s.session.peerCertificates)
                    s.close()
                    throw SSLPeerUnverifiedException("Hostname verification failed for $host — $detail")
                }

                socket       = s
                socketOutput = DataOutputStream(s.getOutputStream())
                connectionMutex.withLock { socketState = SocketState.CONNECTED; isSocketRunning.set(true) }
                sendLogs("Secure command channel established (TLS $host:$port)")
                launchTlsReceiver()
                launchTlsSender()
                return

            } catch (e: SSLPeerUnverifiedException) {
                Log.e(TAG, "Certificate pinning failed", e)
                sendLogs("TLS_ERROR: ${e.message}")
                connectionMutex.withLock { socketState = SocketState.FAILED }
                return

            } catch (e: SSLException) {
                Log.e(TAG, "TLS handshake failed", e)
                sendLogs("TLS_HANDSHAKE_ERROR: ${e.message}")

            } catch (e: Exception) {
                val delayMs = RECONNECT_BASE_DELAY * (1L shl attempts)
                Log.w(TAG, "TLS connect attempt ${attempts + 1} failed — retrying in ${delayMs}ms", e)
                sendLogs("Socket reconnect attempt ${attempts + 1}/$MAX_RECONNECT_ATTEMPTS")
                delay(delayMs)
            }
            attempts++
        }
        connectionMutex.withLock { socketState = SocketState.FAILED }
        sendLogs("SOCKET_ERROR: Failed to connect after $MAX_RECONNECT_ATTEMPTS attempts")
    }

    // ===== TLS RECEIVER =====
    private fun launchTlsReceiver() {
        // Capture the current scope at launch time.
        //
        // WHY: stopCameraAndReset() replaces `bridgeScope` with a fresh scope for the
        // next session. If we read `bridgeScope` lazily inside the finally block (as
        // the un-captured `this.bridgeScope` would be), and the finally block runs
        // *after* the new session has already connected, we would launch a spurious
        // connectWithTlsRetry() on the *new* session's scope, corrupting its state.
        // Capturing the scope here binds the receiver—and any reconnect it spawns—
        // to the session that started it.
        val sessionScope = bridgeScope
        sessionScope.launch {
            try {
                val input = socket?.inputStream ?: return@launch
                val buf   = ByteArray(SOCKET_BUFFER_SIZE)
                while (isSocketRunning.get() && !isCleanedUp.get()) {
                    val n = try { input.read(buf) }
                    catch (e: SocketTimeoutException) { continue }
                    catch (e: SSLException) { Log.w(TAG, "TLS read error", e); break }
                    catch (e: Exception)    { Log.w(TAG, "Socket read error", e); break }

                    if (n == -1) break
                    synchronized(receiveBufferLock) {
                        receiveBuffer.write(buf, 0, n)
                        processSocketData()
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "TLS receiver crashed", e)
            } finally {
                // Only reconnect when the socket dropped naturally.
                //
                // stopCameraAndReset() sets isSocketRunning = false BEFORE closing the
                // socket, so by the time this finally block runs for an intentional
                // shutdown, isSocketRunning is already false → we skip the reconnect.
                //
                // For a natural drop (server gone, network error, etc.) isSocketRunning
                // is still true when the read fails, so the reconnect fires as intended.
                //
                // Without this guard the old-session receiver's finally block can race
                // with a new session that has already re-connected: it would see
                // socketState == CONNECTED (the new session's state), set it to
                // RECONNECTING, and launch a spurious connectWithTlsRetry on the new
                // session's scope — killing the new session's sender loop and preventing
                // 'alive'/'started'/'stopped' from ever reaching Dart. That in turn keeps
                // canStart = false so the UI spinner/dialog never resolves. The bug is
                // intermittent because it only triggers when the old coroutine's finally
                // runs after the new session has finished connecting.
                if (isSocketRunning.get() && socketState == SocketState.CONNECTED && !isCleanedUp.get()) {
                    connectionMutex.withLock { socketState = SocketState.RECONNECTING }
                    sessionScope.launch { connectWithTlsRetry(serverHost, serverPort) }
                }
            }
        }
    }

    private fun processSocketData() {
        val raw   = receiveBuffer.toString(Charsets.UTF_8.name())
        val lines = raw.split('\n')
        val completeLines = if (raw.endsWith('\n')) lines else lines.dropLast(1)
        val remainder     = if (!raw.endsWith('\n')) lines.last() else ""

        for (line in completeLines) {
            val t = line.trim()
            if (t.isNotEmpty() && t != "1") parseAndDispatch(t)
        }
        receiveBuffer.reset()
        if (remainder.isNotEmpty()) receiveBuffer.write(remainder.toByteArray(Charsets.UTF_8))
    }

    private fun parseAndDispatch(line: String) {
        if (!line.startsWith("{") || !line.endsWith("}")) return
        try {
            val map = JSONObject(line).toMap()
            sendCommandEvent(map)
            processCommand(map)
        } catch (e: Exception) {
            Log.w(TAG, "Invalid JSON from socket: $line", e)
        }
    }

    // ===== TLS SENDER =====
    private fun launchTlsSender() {
        // Capture scope at launch time for the same reason as launchTlsReceiver:
        // stopCameraAndReset() replaces bridgeScope mid-session and the sender must
        // stay bound to the session that started it.
        val sessionScope = bridgeScope
        sessionScope.launch {
            while (isSocketRunning.get() && !isCleanedUp.get() && socketState == SocketState.CONNECTED) {
                try {
                    val command = commandQueue.poll()
                    val msg = if (command != null) "${JSONObject(command)}\n" else "1\n"
                    socketOutput?.write(msg.toByteArray(Charsets.UTF_8))
                    socketOutput?.flush()
                    val delayMs = if (command != null) COMMAND_POLL_INTERVAL else COMMAND_IDLE_DELAY
                    delay(delayMs)
                } catch (e: Exception) {
                    Log.w(TAG, "TLS send error", e); break
                }
            }
        }
    }

    // ===== COMMAND PROCESSING =====
    private fun processCommand(map: Map<String, Any>) {
        val message = (map["message"] as? String)?.lowercase() ?: return
        when (message) {
            "live"         -> { cameraPlugin.setLive(true);  audioEncoder?.setLive(true)  }
            // `message` is lower-cased above, so these two were previously written in
            // camelCase ("manageNet", "notLive") and could never match.
            "managenet"    -> { cameraPlugin.manageNet() }
            "notlive"      -> { cameraPlugin.setLive(false); audioEncoder?.setLive(false)  }
            "replay"       -> { cameraPlugin.setReplay(true); audioEncoder?.setReplay(true) }
            "pause"        -> { cameraPlugin.setLive(false); audioEncoder?.setLive(false) }
            "resume"       -> { cameraPlugin.setLive(true);  audioEncoder?.setLive(true)  }
            "stop"         -> { cameraPlugin.setLive(false); audioEncoder?.setLive(false); sendLogs("Match stopped") }
            // The server tells every camera to save. A camera that already saved locally when its own
            // user tapped Save skips the echo, so one tap never produces two clips.
            "save"         -> {
                if (System.currentTimeMillis() - lastLocalSaveMs < LOCAL_SAVE_DEDUPE_MS) sendLogs("Save echo skipped (already saved locally)")
                else cameraPlugin.saveEvent(currentEventLabel())
            }
        }
    }


    // ===== EVENT FLOWS =====
    private fun sendCommandEvent(data: Map<String, Any>) {
        if (isCleanedUp.get()) return
        _commands.tryEmit(data)
    }

    private fun sendData(data: Map<String, Any>) {
        if (isCleanedUp.get()) return
        _data.tryEmit(data)
    }

    fun sendLogs(log: String) {
        if (isCleanedUp.get()) { Log.d(TAG, "Log (post-cleanup): $log"); return }
        _logs.tryEmit(mapOf("message" to log, "timestamp" to System.currentTimeMillis(), "level" to "INFO"))
    }

    // ===== CALLBACKS =====
    private fun setupCallbacks() {
        cameraPlugin.setEncodingCallback(object : CameraPlugin.EncodingCallback {
            override fun onLogs(log: String)                          = sendLogs(log)
            override fun onEvents(data: Map<String, Any>)             = sendData(data)
            override fun onError(error: String, recoverable: Boolean) = sendLogs("VIDEO_ERROR[$recoverable]: $error")
            override fun onConnectionStateChanged(state: ConnectionState) = sendLogs("VIDEO_STATE: $state")
            override fun onMetrics(stats: Map<String, Any>)           = sendData(stats + mapOf("source" to "video"))
        })
        audioEncoder?.setAudioCallback(object : AudioEncoder.AudioCallback {
            override fun onLogs(log: String)                          = sendLogs(log)
            override fun onEvents(data: Map<String, Any>)             = sendData(data)
            override fun onError(error: String, recoverable: Boolean) = sendLogs("AUDIO_ERROR[$recoverable]: $error")
            override fun onConnectionStateChanged(state: ConnectionState) = sendLogs("AUDIO_STATE: $state")
            override fun onMetrics(stats: Map<String, Any>)           = sendData(stats + mapOf("source" to "audio"))
        })
    }

    // ===== CLEANUP =====
    /** Releases everything. Call when the app is really going away. */
    fun shutdown() {
        if (!isCleanedUp.compareAndSet(false, true)) return
        Log.i(TAG, "Cleanup started")
        try { cameraPlugin.stopCamera() } catch (e: Exception) { Log.e(TAG, "Camera stop error", e) }
        try { audioEncoder?.stop() }      catch (e: Exception) { Log.e(TAG, "Audio stop error", e) }
        stopBatteryMonitoring()
        stopThermalMonitoring()

        socketState = SocketState.DISCONNECTED
        isSocketRunning.set(false)
        try { socketOutput?.close() } catch (_: Exception) {}
        try { socket?.close() }       catch (_: Exception) {}
        socketOutput = null; socket = null
        synchronized(receiveBufferLock) { receiveBuffer.reset() }
        commandQueue.clear()
        audioEncoder = null
        bridgeScope.cancel()
        Log.i(TAG, "Cleanup complete")
    }

    // ===== UTILS =====
    private fun JSONObject.toMap(): Map<String, Any> {
        val result = mutableMapOf<String, Any>()
        for (key in keys()) {
            result[key] = when (val v = this[key]) {
                is JSONObject         -> v.toMap()
                is org.json.JSONArray -> (0 until v.length()).map { v.opt(it) }
                else                  -> v
            }
        }
        return result
    }

    // ===== DEVICE CAPABILITIES =====
    /** Snapshot of RAM / CPU / thermal facts; the optional benchmark takes a few seconds, so it runs off the main thread. */
    suspend fun capabilities(benchmark: Boolean = false): Map<String, Any?> =
        kotlinx.coroutines.withContext(Dispatchers.Default) {
            try { collectCapabilities(benchmark) }
            catch (e: Exception) { Log.w(TAG, "getCapabilities failed", e); mapOf("ram" to 0.0) }
        }

    // Prevents the JIT from discarding the benchmark loop as dead code.
    @Volatile private var benchmarkSink: Double = 0.0

    @SuppressLint("NewApi")
    private fun collectCapabilities(runBenchmark: Boolean): Map<String, Any?> {
        val am = getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val mi = ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }
        val gb = 1024.0 * 1024.0 * 1024.0

        // Per-core frequencies in MHz. May be unreadable on some devices (SELinux).
        val cores = Runtime.getRuntime().availableProcessors()
        val maxFreqs = (0 until cores).map { readCpuFreqMhz(it, "cpuinfo_max_freq") }
        val minFreqs = (0 until cores).map { readCpuFreqMhz(it, "cpuinfo_min_freq") }
        val curFreqs = (0 until cores).map { readCpuFreqMhz(it, "scaling_cur_freq") }
        val knownMax = maxFreqs.filterNotNull()

        // Distinct max frequencies approximate the cluster count (little/big/prime).
        val clusterCount = knownMax.distinct().size

        // ISA features from /proc/cpuinfo (ARM: neon/asimd/fphp...; x86: avx2/sse4_2...).
        val features = readCpuFeatures()

        val caps = mutableMapOf<String, Any?>(
            // Memory
            "ram" to Math.round(mi.totalMem / gb).toDouble(),
            "ramTotalBytes" to mi.totalMem,
            "ramAvailableBytes" to mi.availMem,
            "isLowRamDevice" to am.isLowRamDevice,
            "memoryClassMb" to am.memoryClass,

            // CPU basics
            "cpuCores" to cores,
            "cpuAbis" to Build.SUPPORTED_ABIS.toList(),
            "cpuHardware" to Build.HARDWARE,
            "socManufacturer" to if (Build.VERSION.SDK_INT >= 31) Build.SOC_MANUFACTURER else null,
            "socModel" to if (Build.VERSION.SDK_INT >= 31) Build.SOC_MODEL else null,

            // CPU frequencies (MHz)
            "cpuMaxFreqMhz" to knownMax.maxOrNull(),
            "cpuMinFreqMhz" to minFreqs.filterNotNull().minOrNull(),
            "cpuPerCoreMaxFreqMhz" to maxFreqs,
            "cpuPerCoreCurFreqMhz" to curFreqs,
            "cpuClusterCount" to clusterCount,

            // ISA features (List, not Set: the codec can't serialize a Set)
            "cpuFeatures" to features.toList(),
            "cpuHasNeon" to (features.contains("neon") || features.contains("asimd")),
            "cpuHasFp16" to (features.contains("fphp") || features.contains("asimdhp")),
            "cpuHasDotProd" to features.contains("asimddp"),

            // Thermal status (0 = none ... 6 = shutdown), API 29+
            "thermalStatus" to if (Build.VERSION.SDK_INT >= 29) {
                (getSystemService(Context.POWER_SERVICE) as PowerManager).currentThermalStatus
            } else null,
        )

        if (runBenchmark) {
            caps["cpuBenchmarkMs"] = runCpuBenchmark()
        }
        return caps
    }

    private fun readCpuFreqMhz(core: Int, file: String): Int? = try {
        val text = java.io.File("/sys/devices/system/cpu/cpu$core/cpufreq/$file").readText().trim()
        (text.toLong() / 1000).toInt()
    } catch (e: Exception) {
        null
    }

    private fun readCpuFeatures(): Set<String> = try {
        val features = mutableSetOf<String>()
        java.io.File("/proc/cpuinfo").forEachLine { line ->
            val lower = line.lowercase()
            if (lower.startsWith("features") || lower.startsWith("flags")) {
                features += lower.substringAfter(":").trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
            }
        }
        features
    } catch (e: Exception) {
        emptySet()
    }

    /**
     * Small single-thread and multi-thread micro-benchmark. Lower ms = faster.
     * Returns the best of 3 runs to reduce noise from scheduling and DVFS ramp-up.
     */
    // Prevents the JIT from discarding the benchmark loop as dead code.

    // ... [KEEP YOUR setupDeviceChannels EXACTLY AS IT IS] ...

    /**
     * Benchmarks CPU and Memory performance relevant to video encoding.
     * Lower milliseconds = faster. Returns a map of metrics to help Dart
     * determine the max safe resolution for MediaCodec.
     */
    private fun runCpuBenchmark(): Map<String, Any> {
        val frameSize = 1920 * 1080 * 3 / 2          // one 1080p NV21 frame ≈ 3.1 MB
        val frames = 30
        // ONE read-only buffer shared by every thread — no allocation inside the loop.
        val shared = ByteArray(frameSize) { (it % 256).toByte() }

        // Each thread does the SAME work as the single-thread case → ideal speedup = N.
        fun readScan(): Int {
            var sum = 0
            for (f in 0 until frames) {
                for (i in shared.indices step 4) sum += shared[i] + shared[i + 1] + shared[i + 2] + shared[i + 3]
            }
            return sum
        }

        // Warm-up: ramp DVFS + JIT both the single and the threaded code paths.
        repeat(4) { readScan(); mathWorkload(500_000) }
        repeat(2) { runThreads(Runtime.getRuntime().availableProcessors(), shared) }

        fun timeMs(block: () -> Unit): Long {
            var best = Long.MAX_VALUE
            repeat(5) {
                val t0 = System.nanoTime(); block()
                val e = (System.nanoTime() - t0) / 1_000_000
                if (e < best) best = e
            }
            return best
        }

        val single = timeMs { benchmarkSink = readScan().toDouble() }
        val threads = Runtime.getRuntime().availableProcessors()
        val multi  = timeMs { benchmarkSink = runThreads(threads, shared).toDouble() }
        val math   = timeMs { benchmarkSink = mathWorkload(2_000_000) }

        // Clamp: a sub-1.0 reading is noise, not hardware. Treat as "no scaling benefit."
        val rawSpeedup = if (multi > 0) single.toDouble() / multi.toDouble() else 1.0
        val speedup = if (rawSpeedup < 1.0) 1.0 else rawSpeedup

        return mapOf(
            "memory1080p_SingleMs" to single,
            "memory1080p_MultiMs" to multi,
            "memory1080p_PerFrameMs" to single / frames.toDouble(), // <-- the honest metric
            "memorySpeedup" to speedup,
            "mathCompute_SingleMs" to math,
            "availableProcessors" to threads,
        )
    }

    private fun runThreads(n: Int, shared: ByteArray): Int {
        val slots = IntArray(n)
        val ts = (0 until n).map { idx ->
            Thread {
                var sum = 0
                for (f in 0 until 30)
                    for (i in shared.indices step 4) sum += shared[i] + shared[i + 1] + shared[i + 2] + shared[i + 3]
                slots[idx] = sum
            }.apply { start() }
        }
        ts.forEach { it.join() }
        return slots.sum()
    }

    /**
     * Simulates CPU-bound video frame manipulation.
     * This heavily stresses RAM bandwidth and cache locality, which is the primary CPU
     * bottleneck when feeding frames to MediaCodec.
     */
    private fun simulateFrameProcessing(frameSize: Int, iterations: Int): Int {
        val buffer = ByteArray(frameSize) { (it % 256).toByte() }
        val output = ByteArray(frameSize)
        var checksum = 0

        for (i in 0 until iterations) {
            // Simulate strided memory access (common in YUV processing)
            for (j in buffer.indices step 4) {
                output[j] = buffer[j]
                output[j + 1] = buffer[j + 1]
                output[j + 2] = buffer[j + 2]
                output[j + 3] = buffer[j + 3]
                checksum += output[j].toInt()
            }
        }
        return checksum
    }

    /**
     * Original math workload, kept to measure raw ALU/FPU performance.
     */
    private fun mathWorkload(iterations: Int): Double {
        var acc = 0.0
        var x = 1L
        for (i in 1..iterations) {
            x = x * 6364136223846793005L + 1442695040888963407L // integer LCG
            acc += Math.sqrt((x ushr 11).toDouble()) / i        // float math
        }
        return acc
    }

    // Kept last so every property above is initialised before startup work runs.
    init {
        initializeTlsContext()
        audioEncoder = AudioEncoder(app)
        setupCallbacks()
        startBatteryMonitoring()
        startThermalMonitoring()
    }
}
