package com.dimbacast.dimbacast.sports

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Sports
import androidx.compose.ui.graphics.vector.ImageVector
import com.dimbacast.dimbacast.models.Player
import com.dimbacast.dimbacast.models.Team

/** A sport the app knows the name of but has no console for yet. Keeps the camera working instead of crashing. */
class UnsupportedSport(override val id: String) : SportRules() {
    override val label get() = id
    override val icon: ImageVector get() = Icons.Filled.Sports
    override val hasConsole = false
    override val phases = emptyList<String>()
    override val phaseLabels = emptyMap<String, String>()
    override val eventTypes = emptyList<EventType>()
    override val hasPossession = false
    override val playersOnField = 0
    override val substitutions = SubstitutionPolicy(maxSubstitutions = 0)
    override fun layout(team: Team) = emptyList<PlacedPlayer>()
    override fun rankBench(off: Player, bench: List<Player>) = bench
    override fun checkSubstitution(off: Player, on: Player, used: Int, subbedOff: Set<String>) = RuleVerdict.OK
}

/** Register a new sport here and nowhere else. */
object SportRegistry {
    private val all: Map<String, SportRules> by lazy { mapOf("Football" to FootballRules()) }
    fun of(type: String): SportRules = all[type] ?: UnsupportedSport(type)
    val supported: Collection<SportRules> get() = all.values
}
