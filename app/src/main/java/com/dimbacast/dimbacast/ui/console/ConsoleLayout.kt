package com.dimbacast.dimbacast.ui.console

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.FormatListBulleted
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.MicOff
import androidx.compose.material.icons.outlined.BookmarkAdd
import androidx.compose.material.icons.outlined.Groups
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
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.dimbacast.dimbacast.core.AppColors
import com.dimbacast.dimbacast.core.AppText
import com.dimbacast.dimbacast.core.AppToast
import com.dimbacast.dimbacast.core.Tap
import com.dimbacast.dimbacast.core.rs
import com.dimbacast.dimbacast.services.Capabilities
import com.dimbacast.dimbacast.services.Module
import com.dimbacast.dimbacast.services.StreamingService
import com.dimbacast.dimbacast.ui.camera.CameraSidePanel
import com.dimbacast.dimbacast.ui.camera.CameraStage
import com.dimbacast.dimbacast.ui.camera.DeviceStatRows
import com.dimbacast.dimbacast.ui.common.ClubCrest
import com.dimbacast.dimbacast.ui.common.ConsoleButton
import com.dimbacast.dimbacast.ui.common.ConsoleTone
import com.dimbacast.dimbacast.ui.common.LocalOverlay
import com.dimbacast.dimbacast.ui.common.StatePill
import com.dimbacast.dimbacast.ui.common.value
import com.dimbacast.dimbacast.ui.lineup.LineupFlows

/**
 * The console for EVERY user, from one rule set, so host and streamer feel like one app:
 *   top bar (same chips) · left third: this camera (compact) + the secondary job ·
 *   right two thirds: the user's main job.
 * What the "main job" is comes from [Capabilities], not from a role name:
 *   logs match events → the events keypad; switches cameras → the camera grid; has handed events away
 *   (host) → a "delegated / Take back" card; nothing assigned → read-only possession and lineups.
 */
@Composable
fun ConsoleLayout(s: StreamingService, onExpandCamera: () -> Unit, modifier: Modifier = Modifier) {
    val r = rs()
    Column(modifier.fillMaxSize().padding(r.dp(8))) {
        ConsoleTopBar(s)
        Spacer(Modifier.height(r.dp(8)))
        // Only this subtree depends on capabilities, so a privilege change swaps the two areas without
        // touching the top bar.
        val caps = s.roster.capabilities.value()
        Row(Modifier.weight(1f).fillMaxWidth()) {
            Box(Modifier.weight(1f).fillMaxSize()) { LeftThird(s, caps, onExpandCamera) }
            Spacer(Modifier.width(r.dp(8)))
            Box(Modifier.weight(2f).fillMaxSize()) { MainArea(s, caps) }
        }
    }
}

@Composable
private fun LeftThird(s: StreamingService, caps: Capabilities, onExpandCamera: () -> Unit) {
    val r = rs()
    // The Take list lives here when the user can switch AND the right side is busy with something else.
    val takeListHere = caps.canSwitch && (caps.canLogEvents || caps.canManage)
    Column(Modifier.fillMaxSize()) {
        Box(Modifier.fillMaxWidth().height(r.dp(112))) { CameraStage(s, full = false, Modifier.fillMaxSize(), onToggleSize = onExpandCamera) }
        Spacer(Modifier.height(r.dp(8)))
        // Commentary: the mic control for whoever commentates; "Take back" for the host who handed it away.
        when {
            caps.isCommentaryMic -> { CommentaryControl(s); Spacer(Modifier.height(r.dp(8))) }
            caps.canTakeBack(Module.AUDIO) -> { DelegationCard(s, Module.AUDIO, compact = true); Spacer(Modifier.height(r.dp(8))) }
        }
        Box(Modifier.weight(1f).fillMaxWidth()) {
            when {
                takeListHere -> CameraTakeList(s)
                // Switcher: the grid is on the right, so this column carries the read-only match state.
                caps.canSwitch -> ReadOnlyState(s)
                // Nothing assigned (or only commentary): a clear "this is you" card instead of a thin strip.
                !caps.canLogEvents && !caps.canManage -> MyStatus(s)
                // Not switching: see who is on air, and (host) who has the cameras.
                else -> CameraStatus(s, caps)
            }
        }
    }
}

@Composable
private fun ReadOnlyState(s: StreamingService) {
    val r = rs()
    Column(Modifier.fillMaxWidth()) {
        PossessionBar(s, editable = false, compact = true)
        Spacer(Modifier.height(r.dp(8)))
        LineupLink(s)
    }
}

/**
 * The commentary microphone: whose voice is the programme audio, with a big mute button. While it is on,
 * every other phone's microphone is silent, so nothing else mixes in.
 */
@Composable
fun CommentaryControl(s: StreamingService, modifier: Modifier = Modifier) {
    val r = rs()
    val muted = s.micMuted.value()
    val shape = RoundedCornerShape(r.dp(18))
    Row(
        modifier.fillMaxWidth().clip(shape).background(if (muted) AppColors.panelAlt else AppColors.panel)
            .border(r.dp(2), if (muted) AppColors.borderStrong else AppColors.error, shape).padding(r.dp(8)),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text("COMMENTARY MIC", style = AppText.body(r.fs(12), AppColors.textSecondary, FontWeight.Bold))
            Text(if (muted) "MUTED" else "ON AIR", style = AppText.display(r.fs(22), if (muted) AppColors.textSecondary else AppColors.error))
        }
        ConsoleButton(
            tone = if (muted) ConsoleTone.PRIMARY else ConsoleTone.NEUTRAL, width = 64f, height = 56f,
            description = if (muted) "Unmute commentary microphone" else "Mute commentary microphone", onTap = { s.toggleMic() },
        ) { Icon(if (muted) Icons.Filled.MicOff else Icons.Filled.Mic, null, modifier = Modifier.size(r.dp(28))) }
    }
}

/** "YOU ARE CAM 2", on air or standby, and the phone's own signal, battery and heat. */
@Composable
private fun MyStatus(s: StreamingService) {
    val r = rs()
    s.roster.users.value()
    val live = s.isLive.value()
    val n = s.roster.cameraNumber(s.roster.currentUser)
    Box(
        Modifier.fillMaxSize().clip(RoundedCornerShape(r.dp(18))).background(AppColors.panel)
            .border(1.dp, AppColors.border, RoundedCornerShape(r.dp(18))).padding(r.dp(12)),
    ) {
            Row(
                Modifier.verticalScroll(rememberScrollState()),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(Modifier.weight(1f)) {
                    Text(
                        "YOU ARE",
                        style = AppText.body(r.fs(14), AppColors.textSecondary, FontWeight.Bold)
                    )
                    Text(if (n == 0) "CAMERA" else "CAM $n", style = AppText.display(r.fs(36)))
                    Spacer(Modifier.height(r.dp(8)))
                    StatePill(live)
                }
                Spacer(Modifier.width(r.dp(8)))
                Box(Modifier.weight(1f)) { DeviceStatRows(s) }
            }

    }
}

@Composable
private fun CameraStatus(s: StreamingService, caps: Capabilities) {
    val r = rs()
    val delegated = caps.canTakeBack(Module.CAMERAS)
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
        if (delegated) {
            DelegationCard(s, Module.CAMERAS)
            Spacer(Modifier.height(r.dp(8)))
        }
        CameraStatusStrip(s)
    }
}

@Composable
private fun MainArea(s: StreamingService, caps: Capabilities) {
    when {
        caps.canLogEvents -> EventsPanel(s)
        caps.canSwitch && !caps.canManage -> CameraGrid(s)
        caps.canTakeBack(Module.MATCH_EVENTS) -> EventsDelegatedPanel(s)
        else -> ReadOnlyPanel(s)
    }
}

/**
 * The whole-screen camera, identical for host and streamer: the camera (framing grid, stats, flip, save,
 * zoom, advice) and the narrow card with resolution and Collapse. A plain streamer lives here by default.
 */
@Composable
fun FullCameraLayout(s: StreamingService, onCollapse: () -> Unit, modifier: Modifier = Modifier) {
    val r = rs()
    Row(modifier.fillMaxSize().padding(r.dp(8))) {
        CameraStage(s, full = true, Modifier.weight(1f).fillMaxHeight())
        Spacer(Modifier.width(r.dp(8)))
        CameraSidePanel(s, onCollapse, Modifier.fillMaxHeight())
    }
}

// ─────────────────────────────────────────────────────────────────────────────
// PANELS
// ─────────────────────────────────────────────────────────────────────────────

/** Two thirds, for whoever logs match events: possession, the keypad, and history with undo. */
@Composable
fun EventsPanel(s: StreamingService) {
    val r = rs()
    Column(Modifier.fillMaxSize()) {
        PossessionBar(s, editable = true)
        Spacer(Modifier.height(r.dp(8)))
        Box(Modifier.weight(1f).fillMaxWidth()) { EventKeypad(s) }
        Spacer(Modifier.height(r.dp(8)))
        LastEventBar(s)
    }
}

/** Host who has handed match events away: the area says so and offers Take back. */
@Composable
fun EventsDelegatedPanel(s: StreamingService) {
    val r = rs()
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Column(Modifier.verticalScroll(rememberScrollState())) {
            DelegationCard(s, Module.MATCH_EVENTS, large = true)
            Spacer(Modifier.height(r.dp(10)))
            PossessionBar(s, editable = false)
            Spacer(Modifier.height(r.dp(10)))
            LineupLink(s)
        }
    }
}

/**
 * Nothing assigned: what a plain streamer sees when they collapse the camera. It mirrors the events keypad
 * (same tinted club rows, crests, possession bar) but read-only. Tapping a club opens its lineup.
 */
@Composable
fun ReadOnlyPanel(s: StreamingService) {
    val r = rs()
    val saving = s.encoder.eventSaved.value()
    Column(Modifier.fillMaxSize()) {
        PossessionBar(s, editable = false)
        Spacer(Modifier.height(r.dp(8)))
        Box(Modifier.weight(1f).fillMaxWidth()) { ClubCard(s, "Home") }
        Spacer(Modifier.height(r.dp(8)))
        Box(Modifier.weight(1f).fillMaxWidth()) { ClubCard(s, "Away") }
        Spacer(Modifier.height(r.dp(8)))
        ConsoleButton(Modifier.fillMaxWidth(), height = 52f, onTap = if (saving) null else ({ s.saveEvent() })) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Outlined.BookmarkAdd, null, modifier = Modifier.size(r.dp(24)))
                Spacer(Modifier.width(r.dp(8)))
                Text(if (saving) "SAVING…" else "SAVE EVENT", style = AppText.display(r.fs(19)))
            }
        }
    }
}

@Composable
private fun ClubCard(s: StreamingService, side: String) {
    val r = rs()
    val overlay = LocalOverlay.current
    s.lineup.revision.value()
    val home = side == "Home"
    val team = s.lineup.team(side)
    val accent = if (home) AppColors.home else AppColors.away
    val dark = if (home) AppColors.homeDark else AppColors.awayDark
    val shape = RoundedCornerShape(r.dp(18))
    Row(
        Modifier.fillMaxSize().clip(shape).background(if (home) AppColors.homeTint else AppColors.awayTint)
            .border(r.dp(2), accent, shape).clickable { LineupFlows.view(overlay, s, side) }
            .padding(horizontal = r.dp(14)),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        ClubCrest(team, side, size = 48f, other = s.lineup.team(s.lineup.otherSide(side)), nameShownBeside = true)
        Spacer(Modifier.width(r.dp(12)))
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.Center) {
            Text(team.shortLabel.uppercase(), maxLines = 1, overflow = TextOverflow.Ellipsis, style = AppText.display(r.fs(26), dark))
            Text(
                if (team.formation.isEmpty()) "Lineup" else "Lineup · ${team.formation}",
                style = AppText.body(r.fs(14), AppColors.textSecondary, FontWeight.Bold),
            )
        }
        Icon(Icons.Outlined.Groups, null, tint = dark, modifier = Modifier.size(r.dp(26)))
        Icon(Icons.Filled.ChevronRight, null, tint = dark, modifier = Modifier.size(r.dp(26)))
    }
}

/** Bottom strip of the events console: the latest event with a one-tap Undo, and a History button. */
@Composable
fun LastEventBar(s: StreamingService) {
    val r = rs()
    val overlay = LocalOverlay.current
    val events = s.history.events.value()
    val last = events.lastOrNull()
    val shape = RoundedCornerShape(r.dp(18))
    Row(
        Modifier.fillMaxWidth().height(r.tap(60) + r.dp(4)).softShadow(r.dp(18)).clip(shape).background(AppColors.panel)
            .padding(start = r.dp(14), top = r.dp(6), end = r.dp(6), bottom = r.dp(6)),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            if (last == null) Icons.Filled.History else Icons.Filled.CheckCircle, null,
            tint = if (last == null) AppColors.textSecondary else AppColors.success, modifier = Modifier.size(r.dp(28)),
        )
        Spacer(Modifier.width(r.dp(10)))
        Text(
            last?.summary ?: "No events yet", maxLines = 1, overflow = TextOverflow.Ellipsis,
            style = AppText.body(r.fs(16), if (last == null) AppColors.textSecondary else AppColors.textPrimary, FontWeight.SemiBold),
            modifier = Modifier.weight(1f).clickable { showEventHistory(overlay, s) },
        )
        ConsoleButton(width = 92f, height = 46f, onTap = { showEventHistory(overlay, s) }) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.AutoMirrored.Outlined.FormatListBulleted, null, modifier = Modifier.size(r.dp(18)))
                Spacer(Modifier.width(r.dp(4)))
                Text(if (events.isNotEmpty()) "${events.size}" else "LOG", style = AppText.display(r.fs(17)))
            }
        }
        Spacer(Modifier.width(r.dp(8)))
        ConsoleButton(
            tone = ConsoleTone.DARK, width = 96f, height = 46f,
            onTap = if (last == null) null else ({
                val problem = s.events.undo(last.id)
                if (problem != null) AppToast.show(problem)
            }),
        ) { Text("UNDO", style = AppText.display(r.fs(20))) }
    }
}

/** Soft card shadow (the design's 6px blur, 2px drop). */
fun Modifier.softShadow(radius: androidx.compose.ui.unit.Dp): Modifier = this.then(
    Modifier.drawBehind {
        drawRoundRect(Color(0x14000000), Offset(0f, 2.dp.toPx()), size, CornerRadius(radius.toPx()))
    }
)

/** Ball possession split. Draggable for whoever logs match events; the same bar, read-only, for everyone else. */
@Composable
fun PossessionBar(s: StreamingService, editable: Boolean, modifier: Modifier = Modifier, compact: Boolean = false) {
    val r = rs()
    val v = s.match.possession.value()
    Row(
        modifier.fillMaxWidth().height(r.dp(if (compact) 40 else 48)).softShadow(r.dp(18))
            .clip(RoundedCornerShape(r.dp(18))).background(AppColors.panel).padding(horizontal = r.dp(14)),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text("${Math.round(v * 100)}%", style = AppText.display(r.fs(if (compact) 18 else 22), AppColors.homeDark))
        Spacer(Modifier.width(r.dp(12)))
        PossessionTrack(s, v, editable, Modifier.weight(1f))
        Spacer(Modifier.width(r.dp(12)))
        Text("${100 - Math.round(v * 100)}%", style = AppText.display(r.fs(if (compact) 18 else 22), AppColors.awayDark))
    }
}

@Composable
private fun PossessionTrack(s: StreamingService, value: Double, editable: Boolean, modifier: Modifier) {
    val r = rs()
    val thumb = r.dp(if (editable) 30 else 18)
    var widthPx by remember { mutableStateOf(1f) }
    val homeFlex = Math.round(value * 1000).toInt().coerceIn(1, 999)
    fun setFrom(x: Float) { s.match.possession.value = (x / widthPx).toDouble().coerceIn(0.05, 0.95) }
    val gesture = if (!editable) Modifier else Modifier
        .pointerInput(Unit) {
            trackGesture(onDown = { setFrom(it) }, onUp = { s.match.postPossession() })
        }
    Box(
        modifier.height(r.dp(48)).semantics { contentDescription = "Possession ${Math.round(value * 100)} percent home" }
            .onSizeChanged { widthPx = it.width.toFloat() }.then(gesture),
        contentAlignment = Alignment.CenterStart,
    ) {
        Row(Modifier.fillMaxWidth()) {
            Box(Modifier.weight(homeFlex.toFloat()).height(r.dp(14)).clip(RoundedCornerShape(topStart = r.dp(8), bottomStart = r.dp(8))).background(AppColors.home))
            Box(Modifier.weight((1000 - homeFlex).toFloat()).height(r.dp(14)).clip(RoundedCornerShape(topEnd = r.dp(8), bottomEnd = r.dp(8))).background(AppColors.away))
        }
        val density = androidx.compose.ui.platform.LocalDensity.current
        val thumbPx = with(density) { thumb.toPx() }
        val x = (value.toFloat() * widthPx - thumbPx / 2).coerceIn(0f, (widthPx - thumbPx).coerceAtLeast(0f))
        Box(
            Modifier.padding(start = with(density) { x.toDp() }).size(thumb).clip(androidx.compose.foundation.shape.CircleShape)
                .background(Color.White).border(r.dp(3), AppColors.ink, androidx.compose.foundation.shape.CircleShape),
        )
    }
}

/** Press, drag and release in one gesture: reports x on down and on every move, and fires [onUp] at the end. */
private suspend fun androidx.compose.ui.input.pointer.PointerInputScope.trackGesture(onDown: (Float) -> Unit, onUp: () -> Unit) {
    awaitEachGesture {
        val down = awaitFirstDown()
        onDown(down.position.x)
        do {
            val event = awaitPointerEvent()
            val c = event.changes.firstOrNull() ?: break
            if (c.pressed) { onDown(c.position.x); c.consume() }
        } while (event.changes.any { it.pressed })
        onUp()
    }
}

/**
 * The one control that opens lineups. Same icon and chevron wherever it appears: inline under a club name
 * on the event keypad ("Lineup ›") and as a button on the host's delegated view ("Lineups ›").
 */
@Composable
fun LineupLink(
    s: StreamingService,
    modifier: Modifier = Modifier,
    side: String = "Home",
    inline: Boolean = false,
    color: Color? = null,
    /** Inline only: draw the cue without its own tap handler when a larger parent is already the tap target. */
    interactive: Boolean = true,
) {
    val r = rs()
    val overlay = LocalOverlay.current
    val open = { LineupFlows.view(overlay, s, side) }
    if (inline) {
        val c = color ?: AppColors.textSecondary
        val row: @Composable () -> Unit = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Outlined.Groups, null, tint = c, modifier = Modifier.size(r.dp(18)))
                Spacer(Modifier.width(r.dp(3)))
                Text("Lineup", style = AppText.body(r.fs(14), c, FontWeight.Bold))
                Icon(Icons.Filled.ChevronRight, null, tint = c, modifier = Modifier.size(r.dp(18)))
            }
        }
        if (!interactive) { Box(modifier) { row() }; return }
        Box(
            modifier.clip(RoundedCornerShape(r.dp(8))).clickable { open() }.height(Tap.MIN.dp),
            contentAlignment = Alignment.CenterStart,
        ) { row() }
        return
    }
    ConsoleButton(modifier.fillMaxWidth(), height = 48f, onTap = { open() }) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Outlined.Groups, null, modifier = Modifier.size(r.dp(22)))
            Spacer(Modifier.width(r.dp(6)))
            Text("LINEUPS", style = AppText.display(r.fs(17)))
            Icon(Icons.Filled.ChevronRight, null, modifier = Modifier.size(r.dp(22)))
        }
    }
}
