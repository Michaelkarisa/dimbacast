package com.dimbacast.dimbacast.services

import com.dimbacast.dimbacast.core.App
import com.dimbacast.dimbacast.core.AppConfig
import com.dimbacast.dimbacast.core.AppToast
import kotlinx.coroutines.launch

/**
 * Stamps every outgoing command with who/where/when and hands it to the control socket.
 * Failures are swallowed: a dropped command must never crash the console mid-match.
 */
class CommandBus(
    private val userId: () -> String,
    private val matchId: () -> String,
) {
    fun send(command: Map<String, Any?>) {
        try {
            val c: MutableMap<String, Any> = HashMap()
            command.forEach { (k, v) -> if (v != null) c[k] = v }
            c["userId"] = userId()
            c["matchId"] = matchId()
            c["timestamp"] = System.currentTimeMillis()
            // Debug aid only, and it shows just the action: register carries stream keys, which must never reach the screen.
            if (AppConfig.debug) AppToast.show("-> ${c["action"]}")
            App.bridge.sendCommand(c)
        } catch (_: Exception) {}
    }

    /** Fire and forget. */
    fun call(command: Map<String, Any?>) = send(command)
}
