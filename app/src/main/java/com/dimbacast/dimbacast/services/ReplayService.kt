package com.dimbacast.dimbacast.services

import com.dimbacast.dimbacast.core.App
import com.dimbacast.dimbacast.core.AppConfig
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch

/**
 * Replay cool-down rings. The countdowns live here, not in composable state, so a screen can be recomposed
 * (orientation change) without losing a running countdown.
 */
class ReplayService {
    // Own camera.
    val left = MutableStateFlow(AppConfig.REPLAY_SECONDS)
    val counting = MutableStateFlow(false)
    private var job: Job? = null

    fun start() {
        if (counting.value) return
        counting.value = true
        left.value = AppConfig.REPLAY_SECONDS
        job?.cancel()
        job = App.scope.launch {
            while (true) {
                delay(1000)
                if (left.value > 1) left.value-- else { stop(); break }
            }
        }
    }

    fun stop() {
        job?.cancel()
        counting.value = false
        left.value = AppConfig.REPLAY_SECONDS
    }

    // Per camera (the host / switcher view), keyed by userId because UserP objects are rebuilt on every update.
    private val values = HashMap<String, MutableStateFlow<Int>>()
    private val countings = HashMap<String, MutableStateFlow<Boolean>>()
    private val jobs = HashMap<String, Job>()

    fun leftFor(userId: String): MutableStateFlow<Int> = values.getOrPut(userId) { MutableStateFlow(AppConfig.REPLAY_SECONDS) }
    fun countingFor(userId: String): MutableStateFlow<Boolean> = countings.getOrPut(userId) { MutableStateFlow(false) }

    fun stopFor(userId: String) {
        jobs[userId]?.cancel()
        countingFor(userId).value = false
        leftFor(userId).value = AppConfig.REPLAY_SECONDS
    }

    fun startFor(userId: String) {
        for (id in countings.keys.toList()) stopFor(id)
        val counting = countingFor(userId)
        val value = leftFor(userId)
        counting.value = true
        value.value = AppConfig.REPLAY_SECONDS
        jobs[userId]?.cancel()
        jobs[userId] = App.scope.launch {
            while (true) {
                delay(1000)
                if (value.value > 1) value.value-- else { stopFor(userId); break }
            }
        }
    }

    fun dispose() {
        job?.cancel()
        jobs.values.forEach { it.cancel() }
    }
}
