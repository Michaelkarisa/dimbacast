package com.dimbacast.dimbacast.ui.console

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.outlined.Circle
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.dimbacast.dimbacast.core.AppColors
import com.dimbacast.dimbacast.core.AppText
import com.dimbacast.dimbacast.core.rs
import com.dimbacast.dimbacast.models.UserP
import com.dimbacast.dimbacast.services.DelegationPreset
import com.dimbacast.dimbacast.services.Module
import com.dimbacast.dimbacast.services.StreamingService
import com.dimbacast.dimbacast.ui.common.AdaptiveSpinner
import com.dimbacast.dimbacast.ui.common.BottomSheetDialog
import com.dimbacast.dimbacast.ui.common.CardDialog
import com.dimbacast.dimbacast.ui.common.ConsoleButton
import com.dimbacast.dimbacast.ui.common.ConsoleTone
import com.dimbacast.dimbacast.ui.common.IndexBadge
import com.dimbacast.dimbacast.ui.common.OnAirMark
import com.dimbacast.dimbacast.ui.common.OverlayController
import com.dimbacast.dimbacast.ui.common.value
import kotlinx.coroutines.launch

/**
 * Shown to the host in place of a job's controls once it has been handed to a streamer: who has it, and
 * a Take back button. The same card is used for camera switching (small area) and match events (big area).
 */
@Composable
fun DelegationCard(s: StreamingService, module: Module, modifier: Modifier = Modifier, large: Boolean = false, compact: Boolean = false) {
    val r = rs()
    s.roster.users.value()
    val caps = s.roster.capabilities.value()
    val holder = caps.delegation.holderOf(module) ?: return
    val number = s.roster.cameraNumber(holder.userId)
    val name = s.roster.nameFor(holder)
    val shape = RoundedCornerShape(r.dp(18))
    val stripe = r.dp(6)
    if (compact) {
        // One tight row for the narrow left column: "COMMENTARY  [badge] NAME  [TAKE BACK]".
        Row(
            modifier.fillMaxWidth().clip(shape).background(AppColors.panel).border(1.dp, AppColors.border, shape)
                .drawBehind { drawRect(AppColors.accentPrimary, Offset.Zero, Size(stripe.toPx(), size.height)) }
                .padding(start = stripe + r.dp(8), top = r.dp(6), end = r.dp(6), bottom = r.dp(6)),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(module.label.uppercase(), style = AppText.body(r.fs(12), AppColors.textSecondary, FontWeight.Bold))
                    if (module == Module.AUDIO) {
                        // The host needs to know at a glance whether the commentator is actually on the air.
                        val (state, color) = when {
                            !holder.connected -> "OFFLINE" to AppColors.error
                            holder.audioMuted -> "MUTED" to AppColors.accentAlert
                            else -> "ON AIR" to AppColors.success
                        }
                        Spacer(Modifier.width(r.dp(6)))
                        Text("· $state", style = AppText.body(r.fs(12), color, FontWeight.ExtraBold))
                    }
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (number > 0) { IndexBadge(number, size = 20f); Spacer(Modifier.width(r.dp(6))) }
                    Text(name.uppercase(), maxLines = 1, overflow = TextOverflow.Ellipsis, style = AppText.display(r.fs(18)))
                }
            }
            Spacer(Modifier.width(r.dp(6)))
            ConsoleButton(width = 84f, height = 44f, onTap = { s.roster.takeBack(module) }) { Text("TAKE BACK", style = AppText.display(r.fs(13)), maxLines = 1) }
        }
        return
    }
    Column(
        modifier.fillMaxWidth().clip(shape).background(AppColors.panel).border(1.dp, AppColors.border, shape)
            .drawBehind { drawRect(AppColors.accentPrimary, Offset.Zero, Size(stripe.toPx(), size.height)) }
            .padding(start = stripe + r.dp(if (large) 18 else 12), top = r.dp(if (large) 18 else 12), end = r.dp(if (large) 18 else 12), bottom = r.dp(if (large) 18 else 12)),
    ) {
        Text(module.delegatedLabel, style = AppText.body(r.fs(if (large) 17 else 14), AppColors.textSecondary, FontWeight.Bold))
        Spacer(Modifier.height(r.dp(6)))
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (number > 0) IndexBadge(number, size = if (large) 32f else 26f)
            Spacer(Modifier.width(r.dp(8)))
            Text(name.uppercase(), maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f), style = AppText.display(r.fs(if (large) 38 else 28)))
            if (holder.live) OnAirMark()
        }
        Spacer(Modifier.height(r.dp(if (large) 14 else 8)))
        ConsoleButton(Modifier.fillMaxWidth(), height = if (large) 56f else 46f, onTap = { s.roster.takeBack(module) }) {
            Text("TAKE BACK", style = AppText.display(r.fs(if (large) 22 else 19)))
        }
    }
}

/** Where the host hands jobs out. Two separate switches per streamer: Camera switching and Match events. */
fun showDelegationSheet(overlay: OverlayController, s: StreamingService) {
    overlay.show { dismiss -> BottomSheetDialog(dismiss) { DelegationSheet(s, dismiss) } }
}

@Composable
private fun DelegationSheet(s: StreamingService, onClose: () -> Unit) {
    val r = rs()
    s.roster.users.value(); s.roster.capabilities.value()
    val delegates = s.roster.delegates
    Column(Modifier.padding(horizontal = r.dp(14), vertical = r.dp(10))) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("DELEGATE", style = AppText.display(r.fs(22)), modifier = Modifier.weight(1f))
            ConsoleButton(width = 44f, height = 44f, description = "Close", onTap = onClose) { Icon(Icons.Filled.Close, null, modifier = Modifier.size(r.dp(22))) }
        }
        Text(
            "Only camera switching and match events can be handed over. The clock, phase, graphics and going live stay with you. The delegate always sees who is on air, and you can take back at any time. While a streamer commentates, only their microphone goes out; every other phone sends no audio.",
            style = AppText.body(r.fs(14), AppColors.textSecondary),
        )
        Spacer(Modifier.height(r.dp(8)))
        if (delegates.isEmpty()) {
            Text("No other streamers have joined yet.", style = AppText.body(r.fs(15), AppColors.textSecondary), modifier = Modifier.padding(r.dp(20)))
        } else {
            LazyColumn(verticalArrangement = Arrangement.spacedBy(r.dp(8))) { items(delegates, key = { it.userId }) { UserRow(s, it) } }
        }
    }
}

@Composable
private fun UserRow(s: StreamingService, user: UserP) {
    val r = rs()
    val p = DelegationPreset.of(user.privileges)
    val shape = RoundedCornerShape(r.dp(14))
    Column(Modifier.fillMaxWidth().clip(shape).background(AppColors.bg).border(1.dp, AppColors.border, shape).padding(r.dp(10))) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            IndexBadge(s.roster.cameraNumber(user.userId), muted = !user.connected)
            Spacer(Modifier.width(r.dp(8)))
            Column(Modifier.weight(1f)) {
                Text(s.roster.nameFor(user), maxLines = 1, overflow = TextOverflow.Ellipsis, style = AppText.body(r.fs(16), weight = FontWeight.ExtraBold))
                Text(if (!user.connected) "Offline" else if (p.audio && user.audioMuted) "${p.label} (muted)" else p.label, maxLines = 1, overflow = TextOverflow.Ellipsis, style = AppText.body(r.fs(14), AppColors.textSecondary))
            }
        }
        Spacer(Modifier.height(r.dp(8)))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(r.dp(8))) {
            for (m in Module.values()) {
                DelegateSwitch(if (m == Module.CAMERAS) "Cam switching" else m.label, p.wants(m), user.connected, Modifier.weight(1f)) {
                    s.roster.applyPreset(user.userId, p.toggled(m))
                }
            }
        }
    }
}

@Composable
private fun DelegateSwitch(label: String, on: Boolean, enabled: Boolean, modifier: Modifier = Modifier, onTap: () -> Unit) {
    val r = rs()
    ConsoleButton(modifier, height = 46f, tone = if (on) ConsoleTone.PRIMARY else ConsoleTone.NEUTRAL, onTap = if (enabled) onTap else null) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(if (on) Icons.Filled.CheckCircle else Icons.Outlined.Circle, null, modifier = Modifier.size(r.dp(18)))
            Spacer(Modifier.width(r.dp(4)))
            Text(label, textAlign = TextAlign.Center, style = AppText.body(r.fs(14), if (on) AppColors.onMediaText else AppColors.textPrimary, FontWeight.ExtraBold))
        }
    }
}

/**
 * Asks how long extra time runs. Rare, so it is a dialog, not console space. Sessions (1 or 2) and minutes
 * per session are picked with buttons, so there is nothing to type on a pitch-side phone.
 */
fun showExtraTimeDialog(overlay: OverlayController, s: StreamingService) {
    s.match.beginExtraTime()
    var done = false
    overlay.show { dismiss ->
        ExtraTimeDialog(s, onCancel = { dismiss(); s.match.cancelExtraTime() }, onDone = { done = true; dismiss() })
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ExtraTimeDialog(s: StreamingService, onCancel: () -> Unit, onDone: () -> Unit) {
    val r = rs()
    val scope = rememberCoroutineScope()
    var sessions by remember { mutableIntStateOf(2) }   // the usual extra time: two sessions of 15 minutes
    var minutes by remember { mutableIntStateOf(15) }
    val busy = s.match.setEt.value()
    val error = s.match.etError.value()

    @Composable fun label(text: String) = Text(text, style = AppText.body(r.fs(14), AppColors.textSecondary, FontWeight.Bold), modifier = Modifier.padding(bottom = r.dp(6)))
    @Composable fun choice(text: String, selected: Boolean, width: Float? = null, modifier: Modifier = Modifier, pick: () -> Unit) =
        // Stays enabled while busy so the chosen value keeps its highlight; the tap is simply ignored.
        ConsoleButton(modifier, width = width, height = 50f, tone = if (selected) ConsoleTone.PRIMARY else ConsoleTone.NEUTRAL, onTap = { if (!busy) pick() }) {
            Text(text, style = AppText.display(r.fs(22)))
        }

    CardDialog(onDismiss = {}) {
        Column(Modifier.padding(r.dp(16)), horizontalAlignment = Alignment.CenterHorizontally) {
            Text("EXTRA TIME", style = AppText.display(r.fs(24)))
            Spacer(Modifier.height(r.dp(10)))
            Row(Modifier.fillMaxWidth()) {
                Column(Modifier.width(r.dp(110))) {
                    label("Sessions")
                    com.dimbacast.dimbacast.services.MatchService.ET_SESSION_OPTIONS.forEachIndexed { i, n ->
                        if (i > 0) Spacer(Modifier.height(r.dp(8)))
                        choice("$n", sessions == n, modifier = Modifier.fillMaxWidth()) { sessions = n }
                    }
                }
                Spacer(Modifier.width(r.dp(12)))
                Column(Modifier.weight(1f)) {
                    label("Minutes each")
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(r.dp(8)), verticalArrangement = Arrangement.spacedBy(r.dp(8))) {
                        com.dimbacast.dimbacast.services.MatchService.ET_MINUTE_OPTIONS.forEach { n -> choice("$n", minutes == n, width = 64f) { minutes = n } }
                    }
                }
            }
            Spacer(Modifier.height(r.dp(12)))
            Text("$sessions x $minutes min = ${sessions * minutes} minutes of extra time", textAlign = TextAlign.Center, style = AppText.body(r.fs(15), weight = FontWeight.SemiBold))
            if (error.isNotEmpty()) Text(error, style = AppText.body(r.fs(14), AppColors.error, FontWeight.Bold), modifier = Modifier.padding(top = r.dp(8)))
            Spacer(Modifier.height(r.dp(12)))
            Row(Modifier.fillMaxWidth()) {
                ConsoleButton(Modifier.weight(1f), height = 50f, onTap = if (busy) null else onCancel) { Text("CANCEL", style = AppText.display(r.fs(18))) }
                Spacer(Modifier.width(r.dp(10)))
                ConsoleButton(
                    Modifier.weight(1f), tone = ConsoleTone.PRIMARY, height = 50f,
                    onTap = if (busy) null else ({ scope.launch { if (s.match.confirmExtraTime(sessions, minutes)) onDone() } }),
                ) { if (busy) AdaptiveSpinner(size = 22f, color = Color.White) else Text("START", style = AppText.display(r.fs(18))) }
            }
        }
    }
}
