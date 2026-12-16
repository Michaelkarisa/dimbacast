package com.dimbacast.dimbacast.models

import com.dimbacast.dimbacast.sports.EventType

/** One logged event. Kept for the history list so it can be shown, and undone. */
data class MatchEvent(
    val id: String,
    val type: EventType,
    /** 'Home' or 'Away' (the club the event is credited to). */
    val side: String,
    val teamId: String,
    val teamName: String,
    val minute: Int,
    val player: Player? = null,
    /** substitution: the player coming on */
    val secondPlayer: Player? = null,
    val detail: String? = null,
    /** Whatever undo needs (e.g. the card a player had before). */
    val meta: Map<String, Any?> = emptyMap(),
) {
    /** "Goal · Open play · #17 Omurwa (Kakamega) · 53 min" */
    val summary: String get() = "${type.label}${if (detail == null) "" else " · $detail"} · $who · $minute min"

    /** Short line used in the history rows: who or which club. */
    val who: String
        get() {
            val p = player ?: return teamName
            val s = secondPlayer
            if (s != null) return "#${p.number} ${p.name} → #${s.number} ${s.name}"
            return "#${p.number} ${p.name} ($teamName)"
        }
}

/** How a goal was scored (Opta definitions). Strings are what the server receives. */
object GoalType {
    const val REGULAR = "Regular"
    const val CORNER_KICK = "ConnerKick"
    const val FREE_KICK = "FreeKick"
    const val PENALTY = "Penalty"
    const val OWN_GOAL = "OwnGoal"
    val all = listOf(REGULAR, CORNER_KICK, FREE_KICK, PENALTY, OWN_GOAL)

    /** The four the design shows as chips; direct-corner goals are reached under "More". */
    val common = listOf(REGULAR, PENALTY, FREE_KICK, OWN_GOAL)

    fun allowsAssist(t: String) = t == REGULAR
    fun creditsOpponent(t: String) = t == OWN_GOAL

    fun label(t: String) = when (t) {
        REGULAR -> "Open play"
        CORNER_KICK -> "Corner"
        FREE_KICK -> "Free kick"
        OWN_GOAL -> "Own goal"
        else -> t
    }
}
