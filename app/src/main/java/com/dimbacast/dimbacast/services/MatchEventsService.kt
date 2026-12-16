package com.dimbacast.dimbacast.services

import com.dimbacast.dimbacast.models.CardType
import com.dimbacast.dimbacast.models.GoalType
import com.dimbacast.dimbacast.models.MatchEvent
import com.dimbacast.dimbacast.models.Player
import com.dimbacast.dimbacast.sports.EventType
import com.dimbacast.dimbacast.sports.RuleVerdict
import com.dimbacast.dimbacast.sports.SportRules

/**
 * Logging and undoing match events. The only place that knows how each kind of event is sent to the
 * server and how it is reversed locally.
 */
class MatchEventsService(
    private val bus: CommandBus,
    private val match: MatchService,
    private val lineup: LineupController,
    private val history: EventHistory,
    private val rules: SportRules,
    private val userId: () -> String,
) {
    private fun newId() = "${userId()}-${System.currentTimeMillis() * 1000 + (System.nanoTime() / 1000) % 1000}"

    private fun record(
        type: EventType,
        side: String,
        player: Player? = null,
        second: Player? = null,
        detail: String? = null,
        meta: Map<String, Any?> = emptyMap(),
        id: String? = null,
    ): MatchEvent {
        val team = lineup.team(side)
        val e = MatchEvent(
            id = id ?: newId(), type = type, side = side, teamId = team.id, teamName = team.shortLabel,
            player = player, secondPlayer = second, minute = match.minute, detail = detail, meta = meta,
        )
        history.add(e)
        return e
    }

    private fun matchPayload(e: MatchEvent): Map<String, Any?> = mapOf(
        "action" to "match",
        "data" to mapOf(
            "command" to e.type.wire, "event" to e.type.id, "eventId" to e.id, "teamId" to e.teamId,
            "side" to e.side, "playerId" to e.player?.id, "minute" to e.minute,
        ),
    )

    // ── Club events (corner, throw-in) ──
    fun logClubEvent(type: EventType, side: String): MatchEvent {
        val e = record(type, side)
        bus.call(matchPayload(e))
        return e
    }

    // ── Player events (foul, offside) ──
    fun logPlayerEvent(type: EventType, side: String, player: Player): MatchEvent {
        val e = record(type, side, player = player)
        bus.call(matchPayload(e))
        return e
    }

    /** Optional second step of a foul: who was fouled. */
    fun addFouled(foul: MatchEvent, fouled: Player) = bus.call(
        mapOf(
            "action" to "match",
            "data" to mapOf(
                "command" to "foul", "amend" to true, "eventId" to foul.id, "teamId" to foul.teamId,
                "fouledPlayerId" to fouled.id,
            ),
        )
    )

    // ── Cards ──

    /** [secondYellow] sends a red and remembers that it came from two yellows. */
    fun logCard(side: String, player: Player, card: CardType, secondYellow: Boolean = false): MatchEvent {
        val previous = player.card
        val label = if (secondYellow) "2nd yellow" else if (card == CardType.Red) "Red" else "Yellow"
        val e = record(rules.eventById("card"), side, player = player, detail = label, meta = mapOf("previousCard" to previous))
        lineup.setCard(side, player.id, card)
        bus.call(
            mapOf(
                "action" to "card",
                "data" to mapOf(
                    "player" to player.toMap(), "card" to card.name, "secondYellow" to secondYellow,
                    "teamId" to e.teamId, "minute" to e.minute, "eventId" to e.id,
                ),
            )
        )
        return e
    }

    // ── Substitutions ──
    fun checkSub(side: String, off: Player, on: Player): RuleVerdict =
        rules.checkSubstitution(off, on, lineup.subsUsed(side), lineup.subbedOffIds(side))

    fun logSub(side: String, off: Player, on: Player): MatchEvent {
        lineup.substitute(side, off, on)
        val e = record(rules.eventById("substitution"), side, player = off, second = on)
        bus.call(
            mapOf(
                "action" to "substitute",
                "subs" to mapOf(
                    "playerIn" to on.toMap(), "playerOut" to off.toMap(), "teamId" to e.teamId,
                    "minute" to e.minute, "eventId" to e.id,
                ),
            )
        )
        return e
    }

    // ── Goals ──

    /** [creditedSide] is the club whose score goes up. For an own goal the scorer belongs to the other club. */
    fun logGoal(creditedSide: String, scorer: Player, goalType: String): MatchEvent {
        val e = record(
            rules.eventById("goal"), creditedSide, player = scorer,
            detail = GoalType.label(goalType), meta = mapOf("goalType" to goalType),
        )
        match.confirmGoal(scorer.toMap(), e.teamId, goalType, e.id)
        return e
    }

    /** Optional second step of a goal: who set it up. */
    fun addAssist(goal: MatchEvent, assister: Player) = bus.call(
        mapOf(
            "action" to "goal",
            "data" to mapOf("amend" to true, "eventId" to goal.id, "teamId" to goal.teamId, "assistPlayerId" to assister.id),
        )
    )

    // ── Undo ──

    /** Undo any event in the history, not only the latest. Returns null on success or a short reason it could not be undone. */
    fun undo(id: String): String? {
        val e = history.byId(id) ?: return null
        when (e.type.id) {
            "goal" -> match.undoGoal(e.side, eventId = e.id)
            "card" -> {
                e.player?.let { p -> lineup.setCard(e.side, p.id, (e.meta["previousCard"] as? CardType) ?: CardType.None) }
                sendUndo(e)
            }
            "substitution" -> {
                val off = e.player
                val on = e.secondPlayer
                if (off == null || on == null || !lineup.revertSub(e.side, off, on)) {
                    return "#${on?.number ?: ""} has since left the pitch. Undo the later change first."
                }
                sendUndo(e)
            }
            else -> sendUndo(e)
        }
        history.remove(id)
        return null
    }

    private fun sendUndo(e: MatchEvent) =
        bus.call(mapOf("action" to "undo_event", "data" to mapOf("eventId" to e.id, "event" to e.type.id)))
}
