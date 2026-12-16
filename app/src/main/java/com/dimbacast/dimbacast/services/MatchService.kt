package com.dimbacast.dimbacast.services

import com.dimbacast.dimbacast.core.AppConfig
import com.dimbacast.dimbacast.models.GoalType
import com.dimbacast.dimbacast.models.MatchData
import com.dimbacast.dimbacast.models.StreamMessage
import com.dimbacast.dimbacast.models.parseInstant
import com.dimbacast.dimbacast.models.sessionDuration
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import java.time.Instant
import kotlin.math.roundToInt

/**
 * The match itself: clocks, phase, score, possession, extra time. Host-only controls check [caps];
 * read-only UI just collects the flows.
 */
class MatchService(private val bus: CommandBus, private val caps: () -> Capabilities) {
    var data: MatchData? = null

    val period = MutableStateFlow("")
    val matchTime = MutableStateFlow("00:00")
    val sessionTime = MutableStateFlow("00:00")
    val sessionPlayState = MutableStateFlow("pause")
    val homeGoal = MutableStateFlow(0)
    val awayGoal = MutableStateFlow(0)
    val possession = MutableStateFlow(0.5)
    val goalType = MutableStateFlow(GoalType.REGULAR)
    val canStart = MutableStateFlow(false)

    val matchTimer = StopwatchService()
    val sessionTimer = StopwatchService()

    val sessionRunning: Boolean get() = !(sessionTime.value == "00:00" || !sessionTimer.isRunning)

    fun init(m: MatchData) {
        data = m
        possession.value = m.homeTeam.possession / 100.0
        homeGoal.value = m.homeTeam.goals
        awayGoal.value = m.awayTeam.goals
    }

    /** Match minute from the clock ("52:14" -> 52, rounded to nearest). */
    val minute: Int
        get() {
            val parts = matchTimer.timeNotifier.value.split(':')
            if (parts.size != 2) return 0
            val m = parts[0].toIntOrNull() ?: 0
            val s = parts[1].toIntOrNull() ?: 0
            return m + if (s >= 30) 1 else 0
        }

    // ── Clock and phase (host only) ──

    fun togglePause() {
        if (!caps().canRunClock) return
        val state = if (sessionPlayState.value == "pause") "resume" else "pause"
        bus.call(mapOf("action" to state))
        if (AppConfig.debug) {
            if (state == "resume") {
                sessionPlayState.value = "resume"
                matchTimer.start(update = { matchTime.value = it })
                sessionTimer.start(update = { sessionTime.value = it })
            } else {
                sessionPlayState.value = "pause"
                matchTimer.pause()
                sessionTimer.pause()
            }
        }
    }

    fun periodCommand(p: String): String = when (p) {
        "1ST" -> "first_half"
        "HT" -> "half_time"
        "2ND" -> "second_half"
        "FT" -> "full_time"
        "ET" -> "extra_time"
        "PEN" -> "penalty"
        else -> ""
    }

    /** Change phase. Extra time first needs its length, so the UI calls [beginExtraTime] for 'ET' instead. */
    fun setPhase(phase: String) {
        if (!caps().canRunClock || phase == "ET") return
        period.value = phase
        bus.call(mapOf("action" to "match", "data" to mapOf("command" to periodCommand(phase), "period" to phase)))
    }

    // ── Extra time ──
    val setEt = MutableStateFlow(false)
    val etError = MutableStateFlow("")
    private var onExtraTimeConfirmed: (() -> Unit)? = null
    private var returnPeriod: String? = null

    fun beginExtraTime() {
        if (!caps().canRunClock) return
        returnPeriod = period.value
        period.value = "ET"
    }

    fun validateEt(sessions: Int, duration: Int): String? {
        if (!ET_SESSION_OPTIONS.contains(sessions)) return "Choose 1 or 2 sessions"
        if (!ET_MINUTE_OPTIONS.contains(duration)) return "Choose a session length"
        return null
    }

    /** True once the server confirmed extra time. */
    suspend fun confirmExtraTime(sessions: Int, duration: Int): Boolean {
        val error = validateEt(sessions, duration)
        if (error != null) { etError.value = error; return false }
        etError.value = ""
        setEt.value = true
        bus.call(mapOf("action" to "extra_time", "data" to mapOf("sessions" to sessions, "duration" to duration)))
        val ok = waitForEt()
        setEt.value = false
        if (!ok) { etError.value = "Connection error"; return false }
        returnPeriod = null
        return true
    }

    private suspend fun waitForEt(): Boolean {
        var done = false
        onExtraTimeConfirmed = { done = true }
        val end = System.currentTimeMillis() + 6_000
        while (!done && System.currentTimeMillis() < end) delay(100)
        onExtraTimeConfirmed = null
        return done
    }

    fun cancelExtraTime() {
        etError.value = ""
        returnPeriod?.let { period.value = it; returnPeriod = null }
    }

    // ── Possession (match events) ──
    fun postPossession() {
        if (!caps().canLogEvents) return
        val h = (possession.value * 100).roundToInt()
        bus.call(mapOf("action" to "possession", "data" to mapOf("home" to h, "away" to 100 - h)))
    }

    // ── Goals ──
    private fun goalFor(side: String) = if (side == "Home") homeGoal else awayGoal

    /** Local, optimistic +1 while the scorer is being chosen. Nothing is sent until [confirmGoal]. */
    fun proposeGoal(side: String) { goalFor(side).value++ }

    fun cancelGoalProposal(side: String) {
        val n = goalFor(side)
        if (n.value > 0) n.value--
    }

    fun confirmGoal(player: Map<String, Any?>, teamId: String, goalType: String, eventId: String) {
        bus.call(
            mapOf(
                "action" to "goal",
                "goal" to mapOf(
                    "player" to player, "teamId" to teamId, "minute" to minute, "goalType" to goalType,
                    "eventId" to eventId, "homeGoal" to homeGoal.value, "awayGoal" to awayGoal.value,
                ),
            )
        )
    }

    /** Remove a goal for [side]. [eventId] lets the server drop that exact goal when it is not the latest one. */
    fun undoGoal(side: String, eventId: String? = null): Boolean {
        val n = goalFor(side)
        if (n.value <= 0) return false
        n.value--
        bus.call(
            mapOf(
                "action" to "undoGoal",
                "goal" to mapOf(
                    "teamName" to side, "goalType" to "regular", "eventId" to eventId,
                    "homeGoal" to homeGoal.value, "awayGoal" to awayGoal.value,
                ),
            )
        )
        return true
    }

    // ── Server messages ──

    /** Apply a server message to the match state. Commands this service does not own are ignored. */
    fun apply(message: StreamMessage) {
        when (message.command) {
            "start" -> {
                sessionTimer.start(update = { sessionTime.value = it }, date = parseInstant(message.data.startTime))
                canStart.value = true
            }
            "stop" -> {
                sessionTimer.pause(); matchTimer.pause(); canStart.value = true
            }
            "first_half" -> matchTimer.start(update = { matchTime.value = it }, date = parseInstant(message.data.matchTime))
            "half_time", "full_time" -> matchTimer.pause()
            "second_half" -> {
                // The update callback must write the match clock, not the session clock.
                val mins = sessionDuration[data?.type ?: "Football"] ?: 45
                matchTimer.resume(update = { matchTime.value = it }, date = Instant.now().minusSeconds(mins * 60L))
            }
            "extra_time" -> {
                val et = message.extraTimeData
                period.value = "ET"
                matchTimer.start(update = { matchTime.value = it }, date = et.startTime)
                onExtraTimeConfirmed?.invoke()
            }
            "pause" -> sessionTimer.pause()
            "resume" -> sessionTimer.resume(update = { sessionTime.value = it }, date = parseInstant(message.data.startTime))
            "goal" -> {
                message.data.homeGoal?.let { homeGoal.value = it }
                message.data.awayGoal?.let { awayGoal.value = it }
            }
            "possession" -> message.data.homePossession?.let { possession.value = it / 100.0 }
        }
    }

    fun dispose() {
        matchTimer.dispose()
        sessionTimer.dispose()
    }

    companion object {
        /** Extra time is played in one or two sessions, in a handful of common lengths. */
        val ET_SESSION_OPTIONS = listOf(1, 2)
        val ET_MINUTE_OPTIONS = listOf(1, 2, 3, 5, 10, 15)
    }
}
