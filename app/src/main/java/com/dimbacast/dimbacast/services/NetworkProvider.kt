package com.dimbacast.dimbacast.services

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import com.dimbacast.dimbacast.core.App
import com.dimbacast.dimbacast.core.AppToast
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.URL

data class NetworkState(
    /** "wifi", "mobile", "ethernet" or "none" */
    val type: String = "none",
    val isConnected: Boolean = false,
    val isNoNet: Boolean = true,
)

/** Connectivity: the transport in use and whether the internet is actually reachable over it. */
class NetworkProvider {
    private val _state = MutableStateFlow(NetworkState())
    val state: StateFlow<NetworkState> = _state.asStateFlow()

    private var hasStarted = false
    private var isNetworkResumed = false
    private var callback: ConnectivityManager.NetworkCallback? = null

    private val cm get() = App.app.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager

    private fun currentType(): String {
        val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return "none"
        return when {
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "mobile"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "ethernet"
            else -> "none"
        }
    }

    suspend fun initializeConnectivity() {
        checkInternetConnection()
        callback?.let { try { cm.unregisterNetworkCallback(it) } catch (_: Exception) {} }
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) = recheck()
            override fun onLost(network: Network) = recheck()
            override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) = recheck()
        }
        callback = cb
        try { cm.registerDefaultNetworkCallback(cb) } catch (_: Exception) {}
    }

    private fun recheck() { App.scope.launch { checkInternetConnection(fromCallback = true) } }

    /** Probe over HTTPS (cleartext is blocked by default on modern Android). */
    suspend fun isConnectedToInternet(): Boolean = withContext(Dispatchers.IO) {
        try {
            val c = URL("https://connectivitycheck.gstatic.com/generate_204").openConnection() as HttpURLConnection
            c.connectTimeout = 5_000; c.readTimeout = 5_000; c.instanceFollowRedirects = false
            try { c.responseCode == 204 } finally { c.disconnect() }
        } catch (_: Exception) { false }
    }

    suspend fun checkInternetConnection(fromCallback: Boolean = false) {
        val type = currentType()
        val connection = type != "none" && isConnectedToInternet()
        if (connection) {
            if (!hasStarted) { hasStarted = true; isNetworkResumed = false }
            else if (fromCallback && !isNetworkResumed) { isNetworkResumed = true; AppToast.show("Network Resumed") }
            else if (!fromCallback) isNetworkResumed = true
            _state.value = NetworkState(type, isConnected = true, isNoNet = false)
        } else {
            isNetworkResumed = false
            AppToast.show("No Connection")
            _state.value = NetworkState(type, isConnected = false, isNoNet = true)
        }
    }

    fun dispose() {
        callback?.let { try { cm.unregisterNetworkCallback(it) } catch (_: Exception) {} }
        callback = null
    }
}
