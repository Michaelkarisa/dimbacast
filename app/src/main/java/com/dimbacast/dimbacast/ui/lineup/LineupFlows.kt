package com.dimbacast.dimbacast.ui.lineup

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.background
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.dimbacast.dimbacast.core.AppColors
import com.dimbacast.dimbacast.core.AppText
import com.dimbacast.dimbacast.core.rs
import com.dimbacast.dimbacast.models.MatchEvent
import com.dimbacast.dimbacast.models.Player
import com.dimbacast.dimbacast.services.StreamingService
import com.dimbacast.dimbacast.sports.EventOwner
import com.dimbacast.dimbacast.sports.EventType
import com.dimbacast.dimbacast.ui.common.ConsoleButton
import com.dimbacast.dimbacast.ui.common.ConsoleTone
import com.dimbacast.dimbacast.ui.common.FullScreenDialog
import com.dimbacast.dimbacast.ui.common.OverlayController
import com.dimbacast.dimbacast.ui.common.value

/** Entry points for everything that opens a pitch. The keypad only knows "an event type was tapped for this club". */
object LineupFlows {
    private fun open(overlay: OverlayController, screen: @Composable (close: () -> Unit) -> Unit) {
        overlay.show { dismiss -> FullScreenDialog(dismiss) { screen(dismiss) } }
    }

    /** Read-only lineups; the same entry for host, delegate and streamer. */
    fun view(overlay: OverlayController, s: StreamingService, side: String = "Home") =
        open(overlay) { close -> LineupViewScreen(s, side, close) }

    /** A keypad cell was tapped: log directly or open the right picker. */
    fun startEvent(overlay: OverlayController, s: StreamingService, type: EventType, side: String) {
        when (type.owner) {
            EventOwner.CLUB -> s.events.logClubEvent(type, side)
            EventOwner.SWAP -> open(overlay) { close -> SubFlowScreen(s, side, close) }
            EventOwner.PLAYER -> when {
                type.scores -> open(overlay) { close -> GoalFlowScreen(s, side, close) }
                type.id == "card" -> open(overlay) { close -> CardFlowScreen(s, side, close) }
                else -> open(overlay) { close -> PlayerEventFlowScreen(s, side, type, close) }
            }
        }
    }
}

/**
 * Read-only lineups for both clubs. Everyone can open this (it is the "Lineup ›" button on every layout);
 * nobody can change anything here. Changes happen through the event flows.
 */
@Composable
fun LineupViewScreen(s: StreamingService, initialSide: String, onClose: () -> Unit) {
    val r = rs()
    var side by remember { mutableStateOf(initialSide) }
    var selected by remember { mutableStateOf<Player?>(null) }
    val team = s.lineup.team(side)
    s.lineup.revision.value()
    PickerScaffold(
        s, side, "Lineups", onClose, selected = selected,
        selectedSubtitle = selected?.let { "${it.position}${if (it.isCaptain) " · Captain" else ""}" } ?: "",
        onPick = { selected = it.player },
        headerExtra = {
            Row {
                ClubToggle(s, "Home", side == "Home") { side = "Home"; selected = null }
                Spacer(Modifier.width(r.dp(8)))
                ClubToggle(s, "Away", side == "Away") { side = "Away"; selected = null }
            }
        },
    ) {
        val bench = s.lineup.bench(side)
        val gone = s.lineup.substitutedOff(side)
        Column(Modifier.verticalScroll(rememberScrollState())) {
            Text(
                "${if (team.formation.isEmpty()) "" else "${team.formation} · "}Subs ${s.lineup.subsUsed(side)}/${s.rules.substitutions.maxSubstitutions}",
                style = AppText.body(r.fs(14), AppColors.textSecondary, FontWeight.Bold),
            )
            Spacer(Modifier.height(r.dp(6)))
            bench.forEach { BenchRow(it) }
            if (gone.isNotEmpty()) {
                Spacer(Modifier.height(r.dp(4)))
                Text("SUBSTITUTED OFF", style = AppText.display(r.fs(13), AppColors.textSecondary))
                Spacer(Modifier.height(r.dp(4)))
                gone.forEach { BenchRow(it, enabled = false, tag = "Off") }
            }
            if (bench.isEmpty() && gone.isEmpty()) Text("No substitutes listed.", style = AppText.body(r.fs(14), AppColors.textSecondary))
        }
    }
}

/**
 * Foul and offside: tap the player and it is logged at once (frequent events must be quick; the history
 * undoes a mis-tap). A foul then offers the optional second step, who was fouled, on the other club's pitch.
 */
@Composable
fun PlayerEventFlowScreen(s: StreamingService, side: String, type: EventType, onClose: () -> Unit) {
    val r = rs()
    var logged by remember { mutableStateOf<MatchEvent?>(null) }
    var fouled by remember { mutableStateOf<Player?>(null) }
    val isFoul = type.id == "foul"
    val l = logged
    if (l == null) {
        PickerScaffold(s, side, type.pickPrompt, onClose, onPick = { pp ->
            val e = s.events.logPlayerEvent(type, side, pp.player)
            if (isFoul) logged = e else onClose()
        }) {
            Text("Tap the player. The ${type.label.lowercase()} is saved straight away.", style = AppText.body(r.fs(14), AppColors.textSecondary))
        }
        return
    }
    val other = s.lineup.otherSide(side)
    PickerScaffold(
        s, other, "Fouled player?", onClose, selected = fouled, selectedSubtitle = s.lineup.team(other).shortLabel,
        onPick = { fouled = it.player },
        headerExtra = {
            Row(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(r.dp(14))).background(AppColors.ink).padding(r.dp(10)),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(Icons.Rounded.WarningAmber, null, tint = AppColors.onMediaText, modifier = Modifier.size(r.dp(24)))
                Spacer(Modifier.width(r.dp(8)))
                Text("${l.player?.number ?: ""} ${l.player?.name ?: ""}".uppercase(), maxLines = 1, overflow = TextOverflow.Ellipsis, style = AppText.display(r.fs(18), AppColors.onMediaText))
            }
        },
        actions = {
            ConsoleButton(Modifier.fillMaxWidth(), tone = ConsoleTone.PRIMARY, height = 52f, onTap = fouled?.let { f -> { s.events.addFouled(l, f); onClose() } }) {
                Text("SAVE", style = AppText.display(r.fs(20)))
            }
            Spacer(Modifier.height(r.dp(8)))
            ConsoleButton(Modifier.fillMaxWidth(), height = 48f, onTap = onClose) { Text("SKIP", style = AppText.display(r.fs(18))) }
        },
    ) {
        Text("The foul is already saved. Adding who was fouled is optional.", style = AppText.body(r.fs(14), AppColors.textSecondary))
    }
}
