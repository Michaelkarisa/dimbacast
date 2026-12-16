package com.dimbacast.dimbacast.sports

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowRightAlt
import androidx.compose.material.icons.automirrored.filled.Redo
import androidx.compose.material.icons.filled.SportsSoccer
import androidx.compose.material.icons.filled.SwapHoriz
import androidx.compose.material.icons.outlined.Flag
import androidx.compose.material.icons.outlined.Style
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.ui.graphics.vector.ImageVector
import com.dimbacast.dimbacast.core.AppColors
import com.dimbacast.dimbacast.models.CardType
import com.dimbacast.dimbacast.models.POSITION_GROUPS
import com.dimbacast.dimbacast.models.Player
import com.dimbacast.dimbacast.models.Team
import com.dimbacast.dimbacast.models.getFormationPositions
import kotlin.math.abs

/**
 * Football (11-a-side). Substitution numbers follow the IFAB Laws: five substitutes in at most three
 * windows (half-time is free), no returns, no rule tying the incoming player's position to the outgoing one's.
 */
class FootballRules(private val maxSubs: Int = 5) : SportRules() {
    override val id = "Football"
    override val label = "Football"
    override val icon: ImageVector get() = Icons.Filled.SportsSoccer
    override val hasPossession = true
    override val playersOnField = 11

    override val phases = listOf("1ST", "HT", "2ND", "FT", "ET", "PEN")
    override val phaseLabels = mapOf(
        "1ST" to "1st half", "HT" to "Half time", "2ND" to "2nd half",
        "FT" to "Full time", "ET" to "Extra time", "PEN" to "Penalties",
    )

    override val substitutions = SubstitutionPolicy(maxSubstitutions = maxSubs, maxWindows = 3)

    companion object {
        val throwIn = EventType(
            id = "throwIn", label = "Throw-in", wire = "outside", owner = EventOwner.CLUB,
            icon = Icons.AutoMirrored.Filled.Redo, cellFlex = 58, frequent = true,
        )
        val foul = EventType(
            id = "foul", label = "Foul", owner = EventOwner.PLAYER, icon = Icons.Rounded.WarningAmber,
            iconColor = AppColors.error, cellFlex = 58, frequent = true, pickPrompt = "Who committed it?",
        )
        val corner = EventType(
            id = "corner", label = "Corner", owner = EventOwner.CLUB, icon = Icons.Outlined.Flag,
            cellFlex = 58, frequent = true,
        )
        val offside = EventType(
            id = "offside", label = "Offside", owner = EventOwner.PLAYER,
            icon = Icons.AutoMirrored.Filled.ArrowRightAlt, pickPrompt = "Who was offside?",
        )
        val card = EventType(
            id = "card", label = "Card", owner = EventOwner.PLAYER, icon = Icons.Outlined.Style,
            iconColor = AppColors.gold, pickPrompt = "Who was booked?",
        )
        val sub = EventType(
            id = "substitution", label = "Substitution", shortLabel = "Sub", wire = "substitute",
            owner = EventOwner.SWAP, icon = Icons.Filled.SwapHoriz, pickPrompt = "Who goes off?",
        )
        val goal = EventType(
            id = "goal", label = "Goal", owner = EventOwner.PLAYER, icon = Icons.Filled.SportsSoccer,
            cellFlex = 54, scores = true, pickPrompt = "Who scored?",
        )

        private val alias = mapOf(
            "CDM" to "DM", "RCB" to "CB", "LCB" to "CB", "RCM" to "CM", "LCM" to "CM", "LWB" to "LB", "RWB" to "RB",
            "LW" to "LM", "RW" to "RM", "SS" to "CF", "ST" to "CF", "F9" to "CF", "CAM" to "AM",
            "DF" to "CB", "MF" to "CM", "FW" to "CF",
        )

        private fun canon(p: String) = alias[p.uppercase()] ?: p.uppercase()
        private fun group(p: String) = POSITION_GROUPS[p.uppercase()] ?: POSITION_GROUPS[canon(p)] ?: "MID"

        /** Lower is a better fit between a player's listed position and a slot. */
        private fun cost(playerPos: String, slot: String, number: Int): Int {
            if (playerPos.uppercase() == slot.uppercase()) return 0
            if (canon(playerPos) == canon(slot)) return 1
            val pg = group(playerPos)
            val sg = group(slot)
            if (pg == sg) return 2
            val byNumber = (number <= 2 && sg == "GK") || (number <= 5 && sg == "DEF") ||
                (number <= 8 && sg == "MID") || (number >= 9 && sg == "FWD")
            return if (byNumber) 3 else 4
        }

        /**
         * Formation tables place a back four at y = 15/35/65/85, so the outer pairs sit close and shirts
         * overlap. Players in one line (same x) are re-spaced evenly across the pitch, keeping their order.
         */
        private fun spreadLines(input: List<PlacedPlayer>): List<PlacedPlayer> {
            val minY = 14.0; val maxY = 86.0; val lineTolerance = 7.0
            val byLine = mutableListOf<MutableList<PlacedPlayer>>()
            for (p in input.sortedBy { it.x }) {
                val line = byLine.lastOrNull()
                if (line != null && abs(p.x - line.first().x) <= lineTolerance) line.add(p) else byLine.add(mutableListOf(p))
            }
            val out = mutableListOf<PlacedPlayer>()
            for (line in byLine) {
                line.sortBy { it.y }
                if (line.size < 3) { out.addAll(line); continue }
                val step = (maxY - minY) / (line.size - 1)
                line.forEachIndexed { i, p -> out.add(PlacedPlayer(p.player, p.slot, p.x, minY + step * i)) }
            }
            return out
        }
    }

    override val eventTypes = listOf(throwIn, foul, corner, offside, card, sub, goal)

    override fun layout(team: Team): List<PlacedPlayer> {
        val slots = getFormationPositions(team.formation.ifEmpty { "4-4-2" }).toMutableList()
        // The goalkeeper first so a keeper never ends up in an outfield slot.
        val players = team.startingPlayers.sortedBy { it.number }
            .sortedBy { if (it.position.uppercase() == "GK") 0 else 1 }
        val out = mutableListOf<PlacedPlayer>()
        for (p in players) {
            if (slots.isEmpty()) { out.add(PlacedPlayer(p, "", 50.0, 50.0)); continue }
            slots.sortBy { cost(p.position, it.position, p.number) }
            val s = slots.removeAt(0)
            out.add(PlacedPlayer(p, s.position, s.x, s.y))
        }
        return spreadLines(out)
    }

    override fun rankBench(off: Player, bench: List<Player>): List<Player> {
        fun score(p: Player): Int {
            val gk = off.position.uppercase() == "GK"
            val pgk = p.position.uppercase() == "GK"
            if (gk != pgk) return 5
            return cost(p.position, off.position, p.number)
        }
        return bench.sortedWith(compareBy<Player> { score(it) }.thenBy { it.number })
    }

    override fun checkSubstitution(off: Player, on: Player, used: Int, subbedOff: Set<String>): RuleVerdict {
        if (off.card == CardType.Red)
            return RuleVerdict(Severity.BLOCK, "A sent-off player cannot be replaced. The club plays a player short.")
        if (on.card == CardType.Red) return RuleVerdict(Severity.BLOCK, "This player has been sent off.")
        if (subbedOff.contains(on.id) && !substitutions.returnAllowed)
            return RuleVerdict(Severity.BLOCK, "A player who has been substituted cannot return.")
        if (used >= substitutions.maxSubstitutions)
            return RuleVerdict(Severity.WARN, "This club has already made ${substitutions.maxSubstitutions} substitutions. Log it anyway?")
        val offGk = off.position.uppercase() == "GK"
        val onGk = on.position.uppercase() == "GK"
        if (offGk != onGk)
            return RuleVerdict(Severity.NOTE, if (offGk) "Goalkeeper off, outfield player on." else "Goalkeeper coming on.")
        return RuleVerdict.OK
    }
}
