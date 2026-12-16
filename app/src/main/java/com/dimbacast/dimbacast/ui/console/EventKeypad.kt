package com.dimbacast.dimbacast.ui.console

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.dimbacast.dimbacast.core.AppColors
import com.dimbacast.dimbacast.core.AppText
import com.dimbacast.dimbacast.core.AppToast
import com.dimbacast.dimbacast.core.rs
import com.dimbacast.dimbacast.models.MatchEvent
import com.dimbacast.dimbacast.services.StreamingService
import com.dimbacast.dimbacast.sports.EventType
import com.dimbacast.dimbacast.ui.common.BottomSheetDialog
import com.dimbacast.dimbacast.ui.common.ClubCrest
import com.dimbacast.dimbacast.ui.common.ConsoleButton
import com.dimbacast.dimbacast.ui.common.ConsoleTone
import com.dimbacast.dimbacast.ui.common.LocalOverlay
import com.dimbacast.dimbacast.ui.common.OverlayController
import com.dimbacast.dimbacast.ui.common.value
import com.dimbacast.dimbacast.ui.lineup.LineupFlows

/**
 * The match events keypad: one row per club, one column per event type, in the order the sport lists them
 * (most frequent on the left). Columns come from the sport, so a different game gets its own keypad with no
 * change here. Column headers are printed once; cells show icons only.
 */
@Composable
fun EventKeypad(s: StreamingService, modifier: Modifier = Modifier) {
    val r = rs()
    s.lineup.revision.value()
    // Seven cells must each stay a usable tap target, so on a narrow screen the club label shrinks to just
    // the crest (the name is on the top bar and the crest is still the tap target for lineups).
    BoxWithConstraints(modifier.fillMaxSize()) {
        val compactLabel = maxWidth < 500.dp
        val types = s.rules.eventTypes
        val gap = r.dp(6)
        val labelW = r.dp(if (compactLabel) 52 else 108)
        Column(Modifier.fillMaxSize()) {
            Row(Modifier.fillMaxWidth().padding(start = r.dp(10) + labelW + gap, end = r.dp(10), bottom = r.dp(4))) {
                types.forEachIndexed { i, t ->
                    Text(
                        t.shortLabel, textAlign = TextAlign.Center, maxLines = 1, softWrap = false, overflow = TextOverflow.Clip,
                        modifier = Modifier.weight(t.cellFlex.toFloat()),
                        style = AppText.body(r.fs(13), AppColors.textSecondary, FontWeight.Bold),
                    )
                    if (i != types.lastIndex) Spacer(Modifier.width(gap))
                }
            }
            Column(Modifier.weight(1f)) { ClubRow(s, "Home", types, labelW, compactLabel, gap) }
            Spacer(Modifier.height(r.dp(8)))
            Column(Modifier.weight(1f)) { ClubRow(s, "Away", types, labelW, compactLabel, gap) }
        }
    }
}

@Composable
private fun ClubRow(s: StreamingService, side: String, types: List<EventType>, labelW: androidx.compose.ui.unit.Dp, compactLabel: Boolean, gap: androidx.compose.ui.unit.Dp) {
    val r = rs()
    val overlay = LocalOverlay.current
    val home = side == "Home"
    val team = s.lineup.team(side)
    val other = s.lineup.team(s.lineup.otherSide(side))
    val dark = if (home) AppColors.homeDark else AppColors.awayDark
    val caps = s.roster.capabilities.value()
    val shape = RoundedCornerShape(r.dp(18))
    Row(
        Modifier.fillMaxSize().clip(shape).background(if (home) AppColors.homeTint else AppColors.awayTint)
            .border(r.dp(2), if (home) AppColors.home else AppColors.away, shape).padding(r.dp(8)),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(
            Modifier.width(labelW).fillMaxSize().clip(RoundedCornerShape(r.dp(12))).clickable { LineupFlows.view(overlay, s, side) },
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (compactLabel) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = androidx.compose.foundation.layout.Arrangement.Center) {
                    ClubCrest(team, side, size = 34f, other = other, maxWidth = 50f)
                }
            } else {
                ClubCrest(team, side, size = 34f, other = other, nameShownBeside = true)
                Spacer(Modifier.width(r.dp(8)))
                Column(Modifier.weight(1f), verticalArrangement = androidx.compose.foundation.layout.Arrangement.Center) {
                    Text(team.shortLabel.uppercase(), maxLines = 1, overflow = TextOverflow.Ellipsis, style = AppText.display(r.fs(17), dark))
                    LineupLink(s, side = side, inline = true, interactive = false)
                }
            }
        }
        Spacer(Modifier.width(gap))
        types.forEachIndexed { i, t ->
            Cell(t, team.shortLabel, enabled = !t.scores || caps.canLogGoals, modifier = Modifier.weight(t.cellFlex.toFloat())) {
                LineupFlows.startEvent(overlay, s, t, side)
            }
            if (i != types.lastIndex) Spacer(Modifier.width(gap))
        }
    }
}

@Composable
private fun Cell(type: EventType, clubName: String, enabled: Boolean, modifier: Modifier, onTap: () -> Unit) {
    val r = rs()
    Column(modifier.fillMaxSize()) {
        ConsoleButton(
            expand = true, radius = 14f, border = if (type.scores) AppColors.textPrimary else null,
            description = "${type.label} · $clubName", onTap = if (enabled) onTap else null,
        ) {
            Icon(
                type.icon, null, modifier = Modifier.size(r.dp(if (type.frequent) 34 else 28)),
                tint = if (enabled) (type.iconColor ?: AppColors.textPrimary) else androidx.compose.material3.LocalContentColor.current,
            )
        }
    }
}

/** Opens the scrollable list of everything logged this session. */
fun showEventHistory(overlay: OverlayController, s: StreamingService) {
    overlay.show { dismiss -> BottomSheetDialog(dismiss) { EventHistoryPanel(s, dismiss) } }
}

/**
 * Every logged event, newest first, each with the match minute it happened and its own Undo. An undone
 * event disappears from the list. The service keeps the last 50; the list scrolls so older ones can be reached.
 */
@Composable
private fun EventHistoryPanel(s: StreamingService, onClose: () -> Unit) {
    val r = rs()
    val list = s.history.events.value().asReversed()
    Column(Modifier.padding(horizontal = r.dp(14), vertical = r.dp(10))) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("EVENT HISTORY", style = AppText.display(r.fs(22)), modifier = Modifier.weight(1f))
            Text("${list.size} logged", style = AppText.body(r.fs(14), AppColors.textSecondary))
            Spacer(Modifier.width(r.dp(8)))
            ConsoleButton(width = 44f, height = 44f, description = "Close", onTap = onClose) { Icon(Icons.Filled.Close, null, modifier = Modifier.size(r.dp(22))) }
        }
        Spacer(Modifier.height(r.dp(6)))
        if (list.isEmpty()) {
            Text("Nothing logged yet.", style = AppText.body(r.fs(16), AppColors.textSecondary), modifier = Modifier.padding(r.dp(24)))
        } else {
            LazyColumn(verticalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(r.dp(6))) {
                items(list, key = { it.id }) { HistoryRow(s, it) }
            }
        }
    }
}

@Composable
private fun HistoryRow(s: StreamingService, e: MatchEvent) {
    val r = rs()
    val home = e.side == "Home"
    val shape = RoundedCornerShape(r.dp(14))
    Row(
        Modifier.fillMaxWidth().clip(shape).background(if (home) AppColors.homeTint else AppColors.awayTint)
            .border(r.dp(1.5f), if (home) AppColors.home else AppColors.away, shape).padding(r.dp(8)),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        androidx.compose.foundation.layout.Box(
            Modifier.width(r.dp(54)).clip(RoundedCornerShape(r.dp(10))).background(AppColors.ink).padding(vertical = r.dp(6)),
            contentAlignment = Alignment.Center,
        ) { Text("${e.minute}'", style = AppText.display(r.fs(20), AppColors.onMediaText)) }
        Spacer(Modifier.width(r.dp(10)))
        Icon(e.type.icon, null, tint = e.type.iconColor ?: AppColors.textPrimary, modifier = Modifier.size(r.dp(24)))
        Spacer(Modifier.width(r.dp(10)))
        Column(Modifier.weight(1f)) {
            Text("${e.type.label}${if (e.detail == null) "" else " · ${e.detail}"}", style = AppText.body(r.fs(16), weight = FontWeight.ExtraBold))
            Text(e.who, maxLines = 1, overflow = TextOverflow.Ellipsis, style = AppText.body(r.fs(14), AppColors.textSecondary))
        }
        ConsoleButton(tone = ConsoleTone.DARK, width = 84f, height = 44f, onTap = {
            val problem = s.events.undo(e.id)
            if (problem != null) AppToast.show(problem)
        }) { Text("UNDO", style = AppText.display(r.fs(17))) }
    }
}
