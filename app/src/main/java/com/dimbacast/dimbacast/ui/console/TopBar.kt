package com.dimbacast.dimbacast.ui.console

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.BarChart
import androidx.compose.material.icons.filled.CastConnected
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Tv
import androidx.compose.material.icons.outlined.BookmarkAdd
import androidx.compose.material.icons.outlined.SwapHorizontalCircle
import androidx.compose.material.icons.outlined.VideoLibrary
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.dimbacast.dimbacast.core.AppColors
import com.dimbacast.dimbacast.core.AppText
import com.dimbacast.dimbacast.core.rs
import com.dimbacast.dimbacast.models.Team
import com.dimbacast.dimbacast.services.Capabilities
import com.dimbacast.dimbacast.services.StreamingService
import com.dimbacast.dimbacast.ui.common.AdaptiveSpinner
import com.dimbacast.dimbacast.ui.common.BottomSheetDialog
import com.dimbacast.dimbacast.ui.common.ClubCrest
import com.dimbacast.dimbacast.ui.common.ConsoleButton
import com.dimbacast.dimbacast.ui.common.ConsoleTone
import com.dimbacast.dimbacast.ui.common.LocalOverlay
import com.dimbacast.dimbacast.ui.common.value
import com.dimbacast.dimbacast.ui.events.showSavedEvents

/**
 * The dark bar on top of every console. Same chips, same order, for host and delegate; a delegate's chips
 * are read-only and the right end says what they are in charge of instead of offering Graphics.
 */
@Composable
fun ConsoleTopBar(s: StreamingService, modifier: Modifier = Modifier) {
    val r = rs()
    val caps = s.roster.capabilities.value()
    BoxWithConstraints(modifier.fillMaxWidth()) {
        // Below ~840dp the full chips leave the score too little room, so the bar goes compact: club names
        // drop out of the score (the crests stay) and Graphics / role shrink. Nothing is removed.
        val compact = maxWidth < 840.dp
        Row(
            Modifier.fillMaxWidth().height(r.dp(62)).clip(RoundedCornerShape(r.dp(22))).background(AppColors.ink)
                .padding(horizontal = r.dp(8)),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            LiveChip(s, interactive = caps.canRunSession)
            if (s.isSharing) { Spacer(Modifier.width(r.dp(8))); SharingChip(s, compact) }
            Spacer(Modifier.width(r.dp(8)))
            ClockChip(s, interactive = caps.canRunClock)
            Spacer(Modifier.width(r.dp(8)))
            PhaseChip(s, interactive = caps.canRunClock)
            Spacer(Modifier.width(r.dp(8)))
            HealthChip(s, compact)
            Spacer(Modifier.width(r.dp(8)))
            Box(Modifier.weight(1f), contentAlignment = Alignment.Center) { ScoreStrip(s, showNames = !compact) }
            Spacer(Modifier.width(r.dp(8)))
            if (caps.canShowGraphics) { GraphicsChip(s, compact); Spacer(Modifier.width(r.dp(6))) } else RoleChip(caps, compact)
            MoreMenu(s, caps)
        }
    }
}

@Composable
private fun RoleChip(caps: Capabilities, compact: Boolean) {
    val r = rs()
    val jobs = listOfNotNull(
        if (caps.canSwitch) (if (compact) "Cams" else "cameras") else null,
        if (caps.canLogEvents) (if (compact) "events" else "events") else null,
        if (caps.isCommentaryMic) (if (compact) "audio" else "commentary") else null,
    )
    val text = when {
        jobs.isEmpty() -> "View only"
        compact -> jobs.joinToString(" + ").replaceFirstChar { it.uppercase() }
        else -> "You run " + jobs.joinToString(" + ")
    }
    Box(Modifier.padding(end = r.dp(6)).clip(RoundedCornerShape(r.dp(12))).background(Color(0x1FFFFFFF)).padding(horizontal = r.dp(12), vertical = r.dp(10))) {
        Text(text, style = AppText.body(r.fs(14), AppColors.onInkMuted, FontWeight.Bold), maxLines = 1)
    }
}

@Composable
private fun GraphicsChip(s: StreamingService, compact: Boolean) {
    val r = rs()
    val overlay = LocalOverlay.current
    BarChip(onTap = {
        overlay.show { dismiss ->
            BottomSheetDialog(dismiss) {
                Row(Modifier.padding(r.dp(12)), horizontalArrangement = Arrangement.spacedBy(r.dp(10))) {
                    GraphicItem("Show lineup", Icons.Filled.Tv, s, s.lineupActive.value(), Modifier.weight(1f)) { s.showLineupGraphic(); dismiss() }
                    GraphicItem("Performance", Icons.Filled.BarChart, s, s.performActive.value(), Modifier.weight(1f)) { s.showPerformanceGraphic(); dismiss() }
                }
            }
        }
    }) {
        Icon(Icons.Filled.Tv, null, tint = AppColors.onMediaText, modifier = Modifier.size(r.dp(20)))
        if (!compact) {
            Spacer(Modifier.width(r.dp(6)))
            Text("GRAPHICS", style = AppText.display(r.fs(17), AppColors.onMediaText))
            Icon(Icons.Filled.ExpandMore, null, tint = AppColors.onMediaText, modifier = Modifier.size(r.dp(22)))
        }
    }
}

@Composable
private fun GraphicItem(label: String, icon: ImageVector, s: StreamingService, on: Boolean, modifier: Modifier, run: () -> Unit) {
    val r = rs()
    val locked = s.lineupActive.value() || s.performActive.value()
    Column(modifier) {
        ConsoleButton(Modifier.fillMaxWidth(), height = 56f, onTap = if (locked) null else run) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(icon, null)
                Spacer(Modifier.width(r.dp(8)))
                Text(label.uppercase(), style = AppText.display(r.fs(17)))
            }
        }
        Spacer(Modifier.height(r.dp(4)))
        Box(Modifier.fillMaxWidth().height(r.dp(5)).clip(RoundedCornerShape(r.dp(5))).background(if (on) AppColors.error else Color.Transparent))
    }
}

/** Everything that is needed now and then, not during play. One extra tap keeps the console clear. */
@Composable
fun MoreMenu(s: StreamingService, caps: Capabilities) {
    val r = rs()
    val overlay = LocalOverlay.current
    var open by remember { mutableStateOf(false) }
    Box {
        Box(
            Modifier.size(r.dp(46)).clip(RoundedCornerShape(r.dp(12))).background(Color(0x1FFFFFFF))
                .border(r.dp(2), Color(0x55FFFFFF), RoundedCornerShape(r.dp(12)))
                .semantics { contentDescription = "More" }.clickable { open = true },
            contentAlignment = Alignment.Center,
        ) { Icon(Icons.Filled.MoreVert, null, tint = AppColors.onMediaText, modifier = Modifier.size(r.dp(24))) }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }, containerColor = AppColors.panel, shape = RoundedCornerShape(r.dp(14))) {
            @Composable fun item(icon: ImageVector, label: String, onClick: () -> Unit) = DropdownMenuItem(
                text = { Text(label, style = AppText.body(r.fs(16), weight = FontWeight.Bold)) },
                leadingIcon = { Icon(icon, null, modifier = Modifier.size(r.dp(22))) },
                onClick = { open = false; onClick() },
            )
            if (caps.canManage) item(Icons.Outlined.SwapHorizontalCircle, "Delegate") { showDelegationSheet(overlay, s) }
            item(Icons.Outlined.BookmarkAdd, "Save event") { s.saveEvent() }
            item(Icons.Outlined.VideoLibrary, "Saved events") { showSavedEvents(overlay, s) }
        }
    }
}

// ─────────────────────────────────────────────────────────────────────────────
// CHIPS
// ─────────────────────────────────────────────────────────────────────────────

/** Chip on the dark top bar. All chips share this look in every layout. */
@Composable
fun BarChip(onTap: (() -> Unit)? = null, modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    val r = rs()
    ConsoleButton(modifier, tone = ConsoleTone.INK, height = 46f, radius = 12f, onTap = onTap, padding = PaddingValues(horizontal = r.dp(10))) {
        Row(verticalAlignment = Alignment.CenterVertically) { content() }
    }
}

/** Stream health: network capacity over the video workload. */
@Composable
fun HealthChip(s: StreamingService, compact: Boolean) {
    val health = s.encoder.health.value()
    BarChip { com.dimbacast.dimbacast.ui.common.StreamHealthPill(health, compact = compact) }
}

/** Shown on the dark top bar while the session is shared with a second match. */
@Composable
fun SharingChip(s: StreamingService, compact: Boolean = false) {
    val r = rs()
    val overlay = LocalOverlay.current
    Box(Modifier.semantics { contentDescription = "Shared session with ${s.sharedWithLabel}"; role = Role.Button }) {
        BarChip(onTap = {
            overlay.show { dismiss ->
                AlertDialog(
                    onDismissRequest = dismiss,
                    title = { Text("Shared session") },
                    text = { Text(if (s.cameraSlotsUnknown) "This stream is shared with ${s.sharedWithLabel}. Their cameras can join this session too." else "This stream is shared with ${s.sharedWithLabel}. The camera slots of both matches (${s.cameraSlots} in total) are available to this session.") },
                    confirmButton = { TextButton(onClick = dismiss) { Text("OK") } },
                )
            }
        }) {
            Icon(Icons.Filled.CastConnected, null, tint = AppColors.onMediaText, modifier = Modifier.size(r.dp(20)))
            if (!compact) { Spacer(Modifier.width(r.dp(6))); Text("SHARED", style = AppText.display(r.fs(17), AppColors.onMediaText)) }
        }
    }
}

@Composable
fun LiveChip(s: StreamingService, interactive: Boolean) {
    val r = rs()
    val overlay = LocalOverlay.current
    val ready = s.match.canStart.value()
    val time = s.match.sessionTime.value()
    if (!ready) {
        // Anyone but the host has nothing to wait for; the host sees why START is not available yet.
        if (!interactive) return
        BarChip {
            AdaptiveSpinner(size = 18f, color = AppColors.onMediaText)
            Spacer(Modifier.width(r.dp(8)))
            Text("WAIT", style = AppText.display(r.fs(18), AppColors.onMediaText))
        }
        return
    }
    val running = s.match.sessionRunning
    BarChip(onTap = if (!interactive) null else ({
        if (running) overlay.show { dismiss ->
            AlertDialog(
                onDismissRequest = dismiss,
                title = { Text("Stop the stream?") },
                text = { Text("The match clock stops with it.") },
                dismissButton = { TextButton(onClick = dismiss) { Text("Cancel") } },
                confirmButton = { TextButton(onClick = { dismiss(); s.toggleSession() }) { Text("Stop", color = AppColors.error) } },
            )
        } else s.toggleSession()
    })) {
        Box(Modifier.size(r.dp(12)).clip(CircleShape).background(if (running) AppColors.liveOnInk else AppColors.onMediaTextSecondary))
        Spacer(Modifier.width(r.dp(6)))
        Text(if (running) "LIVE" else "START", style = AppText.display(r.fs(18), AppColors.onMediaText))
        if (running) { Spacer(Modifier.width(r.dp(6))); Text(time, style = AppText.body(r.fs(15), AppColors.onMediaText, FontWeight.Bold)) }
    }
}

@Composable
fun ClockChip(s: StreamingService, interactive: Boolean) {
    val r = rs()
    val state = s.match.sessionPlayState.value()
    val t = s.match.matchTime.value()
    BarChip(onTap = if (interactive) ({ s.match.togglePause() }) else null) {
        if (interactive) {
            Icon(if (state == "resume") Icons.Filled.Pause else Icons.Filled.PlayArrow, null, tint = AppColors.onMediaText, modifier = Modifier.size(r.dp(22)))
            Spacer(Modifier.width(r.dp(4)))
        }
        Text(t, style = AppText.display(r.fs(28), AppColors.onMediaText))
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun PhaseChip(s: StreamingService, interactive: Boolean) {
    val r = rs()
    val overlay = LocalOverlay.current
    val p = s.match.period.value()
    BarChip(onTap = if (!interactive) null else ({
        val labels = s.rules.phaseLabels
        overlay.show { dismiss ->
            BottomSheetDialog(dismiss) {
                val current = s.match.period.value()
                FlowRow(Modifier.padding(r.dp(12)), horizontalArrangement = Arrangement.spacedBy(r.dp(8)), verticalArrangement = Arrangement.spacedBy(r.dp(8))) {
                    for (ph in s.rules.phases) {
                        ConsoleButton(
                            width = 120f, tone = if (current == ph) ConsoleTone.PRIMARY else ConsoleTone.NEUTRAL,
                            onTap = { dismiss(); if (ph == "ET") showExtraTimeDialog(overlay, s) else s.match.setPhase(ph) },
                        ) { Text(labels[ph] ?: ph, style = AppText.display(r.fs(17))) }
                    }
                }
            }
        }
    })) {
        Text((if (p.isEmpty()) "PRE-MATCH" else (s.rules.phaseLabels[p] ?: p)).uppercase(), style = AppText.display(r.fs(18), AppColors.onMediaText), maxLines = 1)
        if (interactive) Icon(Icons.Filled.ExpandMore, null, tint = AppColors.onMediaText, modifier = Modifier.size(r.dp(22)))
    }
}

/** Crest · NAME · 2 – 1 · NAME · crest. The crest slots are fixed squares so a late-loading logo never shifts the score. */
@Composable
fun ScoreStrip(s: StreamingService, showNames: Boolean = true) {
    val r = rs()
    s.lineup.revision.value()
    val hg = s.match.homeGoal.value()
    val ag = s.match.awayGoal.value()
    val home = s.lineup.home
    val away = s.lineup.away
    fun n(t: Team) = t.shortLabel.uppercase()
    val name = AppText.display(r.fs(20), AppColors.onMediaText)
    Row(verticalAlignment = Alignment.CenterVertically) {
        ClubCrest(home, "Home", size = 30f, other = away, nameShownBeside = showNames)
        Spacer(Modifier.width(r.dp(8)))
        if (showNames) { Text(n(home), style = name, maxLines = 1); Spacer(Modifier.width(r.dp(12))) }
        Text("$hg – $ag", style = AppText.display(r.fs(40), AppColors.onMediaText), maxLines = 1)
        Spacer(Modifier.width(r.dp(12)))
        if (showNames) { Text(n(away), style = name, maxLines = 1); Spacer(Modifier.width(r.dp(8))) }
        ClubCrest(away, "Away", size = 30f, other = home, nameShownBeside = showNames)
    }
}
