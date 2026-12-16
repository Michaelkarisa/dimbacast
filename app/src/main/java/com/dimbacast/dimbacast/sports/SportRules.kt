package com.dimbacast.dimbacast.sports

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import com.dimbacast.dimbacast.models.Player
import com.dimbacast.dimbacast.models.Team

/** Who an event belongs to: a club (corner), a player (foul, card, goal) or a swap (substitution). */
enum class EventOwner { CLUB, PLAYER, SWAP }

/** One loggable thing in a match. Sports declare their own list, so the console never hard-codes football. */
class EventType(
    /** Stable key, also what the server receives as `event`. */
    val id: String,
    val label: String,
    shortLabel: String? = null,
    val owner: EventOwner,
    wire: String? = null,
    val icon: ImageVector,
    val iconColor: Color? = null,
    /** Keypad column width weight. */
    val cellFlex: Int = 50,
    /** Big keypad cell. */
    val frequent: Boolean = false,
    /** Moves the score (needs the dedicated undo). */
    val scores: Boolean = false,
    /** Header of the player picker ("Who was booked?"). */
    val pickPrompt: String = "",
) {
    val shortLabel: String = shortLabel ?: label
    /** Command the server understands. */
    val wire: String = wire ?: id
    val needsPlayer: Boolean get() = owner != EventOwner.CLUB

    override fun equals(other: Any?) = other is EventType && other.id == id
    override fun hashCode() = id.hashCode()
}

enum class Severity { OK, NOTE, WARN, BLOCK }

/** Result of checking a move against the rules of the sport. */
data class RuleVerdict(val severity: Severity, val message: String = "") {
    val blocks: Boolean get() = severity == Severity.BLOCK
    val needsConfirm: Boolean get() = severity == Severity.WARN

    companion object { val OK = RuleVerdict(Severity.OK) }
}

data class SubstitutionPolicy(
    val maxSubstitutions: Int,
    /** football: 3 (half-time is free) */
    val maxWindows: Int? = null,
    val returnAllowed: Boolean = false,
    val requireSamePosition: Boolean = false,
)

/** A player placed on the pitch. x/y are 0..100, own goal at x = 0. */
data class PlacedPlayer(val player: Player, val slot: String, val x: Double, val y: Double) {
    fun withPlayer(p: Player) = PlacedPlayer(p, slot, x, y)
}

/** Everything a sport contributes. Adding a sport means another subclass registered in [SportRegistry]. */
abstract class SportRules {
    /** Matches `MatchData.type` coming from the server. */
    abstract val id: String
    abstract val label: String
    abstract val icon: ImageVector

    /** False while the sport has no console yet (the app then shows a plain camera view). */
    open val hasConsole: Boolean get() = true

    abstract val phases: List<String>
    abstract val phaseLabels: Map<String, String>
    abstract val eventTypes: List<EventType>
    fun eventById(id: String): EventType = eventTypes.first { it.id == id }

    abstract val hasPossession: Boolean
    abstract val playersOnField: Int
    abstract val substitutions: SubstitutionPolicy

    abstract fun layout(team: Team): List<PlacedPlayer>
    abstract fun rankBench(off: Player, bench: List<Player>): List<Player>
    abstract fun checkSubstitution(off: Player, on: Player, used: Int, subbedOff: Set<String>): RuleVerdict
}
