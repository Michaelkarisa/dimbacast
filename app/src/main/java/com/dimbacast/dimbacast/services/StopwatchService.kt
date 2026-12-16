package com.dimbacast.dimbacast.services

import com.dimbacast.dimbacast.core.App
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import java.time.Duration
import java.time.Instant

class StopwatchService {
    private var startedAtNanos = 0L
    private var accumulatedNanos = 0L
    var isRunning = false
        private set
    val timeNotifier = MutableStateFlow("00:00")
    private var job: Job? = null
    private var startFromDate: Instant? = null

    private fun elapsed(): Duration {
        val from = startFromDate
        if (from != null) return Duration.between(from, Instant.now())
        val running = if (isRunning) System.nanoTime() - startedAtNanos else 0L
        return Duration.ofNanos(accumulatedNanos + running)
    }

    fun start(update: ((String) -> Unit)? = null, date: Instant? = null) {
        reset()
        startFromDate = date
        startedAtNanos = System.nanoTime(); isRunning = true
        startTimerLoop(update)
    }

    fun pause() {
        if (isRunning) { accumulatedNanos += System.nanoTime() - startedAtNanos; isRunning = false }
        job?.cancel()
    }

    fun resume(update: ((String) -> Unit)? = null, date: Instant? = null) {
        if (isRunning) return
        startFromDate = date
        startedAtNanos = System.nanoTime(); isRunning = true
        startTimerLoop(update)
    }

    fun reset() {
        isRunning = false
        accumulatedNanos = 0
        job?.cancel()
        startFromDate = null
        timeNotifier.value = "00:00"
    }

    private fun startTimerLoop(update: ((String) -> Unit)?) {
        job?.cancel()
        job = App.scope.launch {
            while (true) {
                delay(1000)
                val f = currentTime
                timeNotifier.value = f
                update?.invoke(f)
            }
        }
    }

    val currentTime: String
        get() {
            val d = elapsed()
            return "%02d:%02d".format(d.toMinutes(), d.seconds % 60)
        }

    fun dispose() { job?.cancel() }
}
