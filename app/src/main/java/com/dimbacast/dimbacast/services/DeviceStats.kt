package com.dimbacast.dimbacast.services

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Battery0Bar
import androidx.compose.material.icons.filled.Battery1Bar
import androidx.compose.material.icons.filled.Battery2Bar
import androidx.compose.material.icons.filled.Battery3Bar
import androidx.compose.material.icons.filled.Battery4Bar
import androidx.compose.material.icons.filled.Battery5Bar
import androidx.compose.material.icons.filled.Battery6Bar
import androidx.compose.material.icons.filled.BatteryFull
import androidx.compose.material.icons.filled.NetworkCell
import androidx.compose.material.icons.filled.Wifi
import androidx.compose.material.icons.rounded.SignalWifiConnectedNoInternet4
import androidx.compose.ui.graphics.vector.ImageVector
import com.dimbacast.dimbacast.core.App
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch

/** Battery, heat and connection of this phone. */
class DeviceStats {
    val batteryLevel = MutableStateFlow(0)
    val temperature = MutableStateFlow(0.0)
    val networkType = MutableStateFlow("none")

    private var batteryJob: Job? = null
    private var tempJob: Job? = null

    /** Above this the UI advises moving into shade. */
    val isHot: Boolean get() = temperature.value >= HOT_CELSIUS

    fun start() {
        batteryLevel.value = App.bridge.batteryLevel()
        batteryJob?.cancel()
        batteryJob = App.scope.launch {
            while (true) { delay(30_000); batteryLevel.value = App.bridge.batteryLevel() }
        }
        tempJob?.cancel()
        tempJob = App.scope.launch { App.bridge.batteryTemperature.collect { t -> if (t != null) temperature.value = t } }
    }

    fun setNetwork(type: String) { networkType.value = type }

    fun stop() {
        batteryJob?.cancel(); tempJob?.cancel()
        batteryJob = null; tempJob = null
    }

    fun batteryIcon(pct: Int): ImageVector = when {
        pct < 5 -> Icons.Filled.Battery0Bar
        pct <= 20 -> Icons.Filled.Battery1Bar
        pct <= 35 -> Icons.Filled.Battery2Bar
        pct <= 50 -> Icons.Filled.Battery3Bar
        pct <= 65 -> Icons.Filled.Battery4Bar
        pct <= 80 -> Icons.Filled.Battery5Bar
        pct <= 95 -> Icons.Filled.Battery6Bar
        else -> Icons.Filled.BatteryFull
    }

    fun networkIcon(d: String): ImageVector = when (d) {
        "mobile" -> Icons.Filled.NetworkCell
        "wifi" -> Icons.Filled.Wifi
        else -> Icons.Rounded.SignalWifiConnectedNoInternet4
    }

    companion object { const val HOT_CELSIUS = 40.0 }
}
