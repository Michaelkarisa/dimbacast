package com.dimbacast.dimbacast.services

import com.dimbacast.dimbacast.core.App
import com.dimbacast.dimbacast.stream.CameraInfo
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withTimeoutOrNull

/** The device camera: texture ids, zoom, flip, live flag, local replay. */
class CameraService {
    private val _zoom = MutableStateFlow(1.0)
    private val _maxZoom = MutableStateFlow(1.0)
    private val _frontCamera = MutableStateFlow(false)
    private val _isCamera = MutableStateFlow(false)
    private val _isLocalReplaying = MutableStateFlow(false)
    private val _textures = MutableStateFlow<Pair<Long?, Long?>>(null to null)
    private val _generation = MutableStateFlow(0)

    /** Bumped every time the camera (re)starts or flips, even when the texture ids are unchanged, so the preview re-attaches. */
    val generation: StateFlow<Int> = _generation.asStateFlow()

    val zoom: StateFlow<Double> = _zoom.asStateFlow()
    val maxZoom: StateFlow<Double> = _maxZoom.asStateFlow()
    val frontCamera: StateFlow<Boolean> = _frontCamera.asStateFlow()
    val isCamera: StateFlow<Boolean> = _isCamera.asStateFlow()
    val isLocalReplaying: StateFlow<Boolean> = _isLocalReplaying.asStateFlow()

    /** (camera preview texture id, encoded preview texture id). */
    val textures: StateFlow<Pair<Long?, Long?>> = _textures.asStateFlow()

    var minZoom = 1.0
        private set
    var delay = 20
        private set
    val textureId: Long? get() = _textures.value.first
    val encodedTextureId: Long? get() = _textures.value.second
    private var isFront = false

    /** Called once the first texture exists, so the UI can show the preview. */
    var onReady: (() -> Unit)? = null

    private fun apply(i: CameraInfo) {
        _textures.value = i.textureId to i.encodedTextureId
        _generation.value = _generation.value + 1
        i.maxZoom?.let { _maxZoom.value = it }
        i.minZoom?.let { minZoom = it }
        i.isFront?.let { isFront = it }
    }

    suspend fun start(args: Map<String, Any>) {
        apply(App.bridge.startCamera(args))
        if (textureId != null || encodedTextureId != null) {
            _isCamera.value = true
            _frontCamera.value = isFront
        }
        onReady?.invoke()
    }

    suspend fun flip() {
        apply(App.bridge.switchCamera())
        _frontCamera.value = isFront
        if (_zoom.value > 1.0) {
            _zoom.value = 1.0
            setZoom(1.0)
        }
    }

    fun setZoom(value: Double) {
        try {
            val clamped = value.coerceIn(minZoom, maxOf(minZoom, _maxZoom.value))
            App.bridge.setZoom(clamped.toFloat())
            _zoom.value = clamped
            delay = (20 * clamped).toInt()
        } catch (_: Exception) {}
    }

    fun setLive(live: Boolean) = App.bridge.setLive(live)

    fun localReplay() {
        if (_isLocalReplaying.value) return
        try {
            _isLocalReplaying.value = true
            App.bridge.localReplay()
        } catch (_: Exception) { _isLocalReplaying.value = false }
    }

    fun cancelLocalReplay() {
        try { App.bridge.cancelLocalReplay() } catch (_: Exception) {} finally { _isLocalReplaying.value = false }
    }

    suspend fun stop() {
        try { withTimeoutOrNull(2_000) { App.bridge.stopCameraAndReset() } } catch (_: Exception) {}
        _textures.value = null to null
        _isCamera.value = false
    }

    fun dispose() { onReady = null }
}
