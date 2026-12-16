package com.dimbacast.dimbacast.ui.lineup

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.dimbacast.dimbacast.core.AppColors
import com.dimbacast.dimbacast.core.AppText
import com.dimbacast.dimbacast.core.rs
import com.dimbacast.dimbacast.models.CardType
import com.dimbacast.dimbacast.models.Player
import com.dimbacast.dimbacast.services.StreamingService
import com.dimbacast.dimbacast.sports.PlacedPlayer
import com.dimbacast.dimbacast.ui.common.ClubCrest
import com.dimbacast.dimbacast.ui.common.ConsoleButton
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.ColumnScope
import com.dimbacast.dimbacast.ui.common.value

/**
 * Shared frame of every "pick a player" screen: the pitch on the left (about two thirds, because choosing
 * the player is the task) and a column of controls on the right. Goal, card, substitution, foul and the
 * read-only lineup all use this, so they look and behave alike.
 */
@Composable
fun PickerScaffold(
    s: StreamingService,
    side: String,           // whose eleven are on the pitch
    title: String,          // "WHO SCORED?"
    onClose: () -> Unit,
    selected: Player? = null,
    selectedSubtitle: String? = null,
    onPick: ((PlacedPlayer) -> Unit)? = null,
    isEnabled: ((PlacedPlayer) -> Boolean)? = null,
    headerExtra: (@Composable () -> Unit)? = null,   // e.g. team toggle for the read-only lineup
    actions: (@Composable ColumnScope.() -> Unit)? = null,
    body: @Composable ColumnScope.() -> Unit,
) {
    val r = rs()
    s.lineup.revision.value()
    Row(Modifier.fillMaxSize().padding(r.dp(8))) {
        PitchView(s.lineup.onPitch(side), side, Modifier.weight(2f).fillMaxHeight(), selected?.id, isEnabled, onPick)
        Spacer(Modifier.width(r.dp(10)))
        Column(Modifier.width(r.dp(230)).fillMaxHeight()) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                ConsoleButton(width = 52f, height = 52f, description = "Close", onTap = onClose) { Icon(Icons.Filled.Close, null, modifier = Modifier.size(r.dp(26))) }
                Spacer(Modifier.width(r.dp(10)))
                Text(title.uppercase(), style = AppText.display(r.fs(22)), maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
            Spacer(Modifier.height(r.dp(8)))
            if (headerExtra != null) { headerExtra(); Spacer(Modifier.height(r.dp(8))) }
            if (selected != null) {
                SelectedPlayerCard(selected, side, selectedSubtitle ?: "")
                Spacer(Modifier.height(r.dp(8)))
            }
            Column(Modifier.weight(1f).fillMaxWidth()) { body() }
            if (actions != null) { Spacer(Modifier.height(r.dp(8))); Column(Modifier.fillMaxWidth()) { actions() } }
        }
    }
}

/** "17 OMURWA / Kakamega" on the ink card. */
@Composable
fun SelectedPlayerCard(player: Player, side: String, subtitle: String) {
    val r = rs()
    val shape = RoundedCornerShape(r.dp(14))
    Row(
        Modifier.fillMaxWidth().clip(shape).background(AppColors.ink).border(r.dp(2), AppColors.textPrimary, shape).padding(r.dp(10)),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        JerseyIcon(KitColors.of(side, player.position.uppercase() == "GK"), size = r.dp(34))
        Spacer(Modifier.width(r.dp(10)))
        Column(Modifier.weight(1f)) {
            Text("${player.number} ${player.name}".uppercase(), maxLines = 1, overflow = TextOverflow.Ellipsis, style = AppText.display(r.fs(21), AppColors.onMediaText))
            Text(subtitle, maxLines = 1, overflow = TextOverflow.Ellipsis, style = AppText.body(r.fs(14), AppColors.onInkMuted, FontWeight.Medium))
        }
    }
}

/** One row of the bench list: number, name, position. Used by substitution and the read-only lineup. */
@Composable
fun BenchRow(player: Player, modifier: Modifier = Modifier, selected: Boolean = false, enabled: Boolean = true, tag: String? = null, onTap: (() -> Unit)? = null) {
    val r = rs()
    val fg = if (selected) AppColors.onMediaText else AppColors.textPrimary
    Box(modifier.padding(bottom = r.dp(6))) {
        ConsoleButton(
            Modifier.fillMaxWidth(), height = 48f, radius = 12f,
            fill = if (selected) AppColors.accentPrimary else null, border = if (selected) AppColors.homeDark else null,
            onTap = if (enabled) (onTap ?: {}) else null, padding = PaddingValues(horizontal = r.dp(12)),
        ) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("${player.number}", style = AppText.display(r.fs(22), fg), modifier = Modifier.width(r.dp(30)))
                Text(player.name, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f), style = AppText.body(r.fs(16), fg, FontWeight.Bold))
                if (player.card != CardType.None) {
                    Box(Modifier.padding(end = r.dp(6)).size(r.dp(10), r.dp(14)).clip(RoundedCornerShape(2.dp)).background(if (player.card == CardType.Red) AppColors.redCard else AppColors.yellowCard))
                }
                Text(tag ?: player.position, style = AppText.body(r.fs(14), if (selected) AppColors.onMediaText else AppColors.textSecondary, FontWeight.Bold))
            }
        }
    }
}

/** Club switch used on the read-only lineup (and anywhere two clubs share a screen): crest + name. */
@Composable
fun RowScope.ClubToggle(s: StreamingService, side: String, selected: Boolean, onTap: () -> Unit) {
    val r = rs()
    val team = s.lineup.team(side)
    val home = side == "Home"
    ConsoleButton(
        Modifier.weight(1f), height = 48f,
        fill = if (selected) (if (home) AppColors.homeTint else AppColors.awayTint) else null,
        border = if (selected) (if (home) AppColors.home else AppColors.away) else null,
        onTap = onTap, padding = PaddingValues(horizontal = r.dp(6)),
    ) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            ClubCrest(team, side, size = 28f, other = s.lineup.team(s.lineup.otherSide(side)), nameShownBeside = true)
            Spacer(Modifier.width(r.dp(6)))
            Text(team.shortLabel.uppercase(), maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f), style = AppText.display(r.fs(14), if (home) AppColors.homeDark else AppColors.awayDark).copy(lineHeight = r.fs(14)))
        }
    }
}
