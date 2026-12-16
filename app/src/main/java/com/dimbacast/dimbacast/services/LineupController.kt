package com.dimbacast.dimbacast.services

import com.dimbacast.dimbacast.models.CardType
import com.dimbacast.dimbacast.models.Player
import com.dimbacast.dimbacast.models.Team
import com.dimbacast.dimbacast.sports.PlacedPlayer
import com.dimbacast.dimbacast.sports.SportRules
import kotlinx.coroutines.flow.MutableStateFlow

/** A substitution that has been made. */
data class SubRecord(val side: String, val off: Player, val on: Player)

/**
 * The live lineups: who is on the pitch, who is on the bench, who has been carded or substituted. One
 * source of truth for the pitch picker, the keypad rules and undo. [revision] increments on every change
 * so the UI can recompose from it.
 */
class LineupController(val rules: SportRules, home: Team, away: Team) {
    private var _home = home
    private var _away = away
    private val placed = HashMap<String, List<PlacedPlayer>>()
    private val gone = hashMapOf<String, List<Player>>("Home" to emptyList(), "Away" to emptyList())
    private val used = hashMapOf("Home" to 0, "Away" to 0)

    /** Bumped whenever anything changes. Collect it to recompose. */
    val revision = MutableStateFlow(0)

    init {
        placed["Home"] = rules.layout(home)
        placed["Away"] = rules.layout(away)
    }

    val home: Team get() = _home
    val away: Team get() = _away
    fun team(side: String): Team = if (side == "Home") _home else _away
    fun otherSide(side: String) = if (side == "Home") "Away" else "Home"

    /** The players on the pitch, with their positions. */
    fun onPitch(side: String): List<PlacedPlayer> = placed[side] ?: emptyList()

    fun bench(side: String): List<Player> = team(side).substitutes
    fun substitutedOff(side: String): List<Player> = gone[side] ?: emptyList()
    fun subsUsed(side: String): Int = used[side] ?: 0
    fun subbedOffIds(side: String): Set<String> = substitutedOff(side).map { it.id }.toSet()

    fun playerOnPitch(side: String, id: String): Player? = onPitch(side).firstOrNull { it.player.id == id }?.player

    private fun setTeam(side: String, t: Team) { if (side == "Home") _home = t else _away = t }
    private fun changed() { revision.value = revision.value + 1 }

    // ── Cards ──
    fun setCard(side: String, playerId: String, card: CardType) {
        val list = onPitch(side).toMutableList()
        val i = list.indexOfFirst { it.player.id == playerId }
        if (i == -1) return
        val updated = list[i].player.copy(card = card)
        list[i] = list[i].withPlayer(updated)
        placed[side] = list
        val t = team(side)
        setTeam(side, t.copy(startingPlayers = t.startingPlayers.map { if (it.id == playerId) updated else it }))
        changed()
    }

    // ── Substitutions ──

    /**
     * The incoming player takes the outgoing player's place. The outgoing player does NOT go back to the
     * bench: a substituted player cannot return in competitive football.
     */
    fun substitute(side: String, off: Player, on: Player): SubRecord {
        val list = onPitch(side).toMutableList()
        val i = list.indexOfFirst { it.player.id == off.id }
        if (i != -1) list[i] = list[i].withPlayer(on)
        placed[side] = list
        val t = team(side)
        setTeam(
            side,
            t.copy(
                startingPlayers = t.startingPlayers.map { if (it.id == off.id) on else it },
                substitutes = t.substitutes.filter { it.id != on.id },
            ),
        )
        gone[side] = substitutedOff(side) + off
        used[side] = subsUsed(side) + 1
        changed()
        return SubRecord(side, off, on)
    }

    /** Undo a substitution. Refused (false) when the incoming player has since left the pitch. */
    fun revertSub(side: String, off: Player, on: Player): Boolean {
        val list = onPitch(side).toMutableList()
        val i = list.indexOfFirst { it.player.id == on.id }
        if (i == -1) return false
        list[i] = list[i].withPlayer(off)
        placed[side] = list
        val t = team(side)
        setTeam(
            side,
            t.copy(
                startingPlayers = t.startingPlayers.map { if (it.id == on.id) off else it },
                substitutes = (t.substitutes + on).sortedBy { it.number },
            ),
        )
        gone[side] = substitutedOff(side).filter { it.id != off.id }
        used[side] = (subsUsed(side) - 1).coerceIn(0, 99)
        changed()
        return true
    }
}
