package com.dimbacast.dimbacast.services

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import com.dimbacast.dimbacast.core.App
import com.dimbacast.dimbacast.core.DeviceOrientation
import com.dimbacast.dimbacast.core.SystemUi
import com.dimbacast.dimbacast.models.MatchData
import com.dimbacast.dimbacast.models.Role
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Holder for one streaming session. It publishes the service exactly once (when it is ready) so the
 * screen swaps its spinner for the console; everything after that is a StateFlow read by the one widget
 * that shows it, so a battery tick never recomposes the camera or keypad.
 */
class StreamingSession {
    private val _service = MutableStateFlow<StreamingService?>(null)
    val service: StateFlow<StreamingService?> = _service.asStateFlow()

    private var sensorManager: SensorManager? = null
    private val accelListener = object : SensorEventListener {
        override fun onSensorChanged(e: SensorEvent) {
            val x = e.values[0]
            if (x > 7) SystemUi.setOrientation(DeviceOrientation.LANDSCAPE_LEFT)
            else if (x < -7) SystemUi.setOrientation(DeviceOrientation.LANDSCAPE_RIGHT)
        }
        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
    }

    suspend fun start(
        match: MatchData,
        otherMatch: MatchData?,
        shared: Boolean,
        role: Role,
        urls: Map<String, Any?>,
        username: String,
        quality: Int,
        network: NetworkProvider,
    ) {
        val s = StreamingService(match, otherMatch, urls, username, quality, role, shared)
        SystemUi.immersive(true)
        SystemUi.setOrientation(DeviceOrientation.LANDSCAPE_LEFT)
        sensorManager = (App.app.getSystemService(Context.SENSOR_SERVICE) as SensorManager).also { sm ->
            sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)?.let {
                sm.registerListener(accelListener, it, SensorManager.SENSOR_DELAY_NORMAL)
            }
        }
        SystemUi.keepScreenOn(true)
        // Publish as soon as the camera is up so the screen swaps spinner -> console, then once more when
        // start-up finishes (covers the case where the camera never reports ready).
        s.initialize(network) { _service.value = s }
        _service.value = s
    }

    val ready: Boolean get() = _service.value?.camera?.isCamera?.value == true

    fun dispose() {
        sensorManager?.unregisterListener(accelListener)
        sensorManager = null
        _service.value?.disposeLocal()
        SystemUi.keepScreenOn(false)
        SystemUi.immersive(false)
        SystemUi.setOrientation(DeviceOrientation.PORTRAIT_UP)
    }
}
