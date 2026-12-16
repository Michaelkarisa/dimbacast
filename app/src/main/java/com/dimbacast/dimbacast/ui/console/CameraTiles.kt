package com.dimbacast.dimbacast.ui.console

import android.view.HapticFeedbackConstants
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.dimbacast.dimbacast.core.AppColors
import com.dimbacast.dimbacast.core.AppText
import com.dimbacast.dimbacast.core.rs
import com.dimbacast.dimbacast.models.UserP
import com.dimbacast.dimbacast.services.StreamingService
import com.dimbacast.dimbacast.ui.common.ConsoleButton
import com.dimbacast.dimbacast.ui.common.ConsoleTone
import com.dimbacast.dimbacast.ui.common.IndexBadge
import com.dimbacast.dimbacast.ui.common.LinkMark
import com.dimbacast.dimbacast.ui.common.OnAirMark
import com.dimbacast.dimbacast.ui.common.ReplayButton

/**
 * One camera in the Take list. Compact in the narrow column beside the preview, large in the grid a camera
 * switcher gets. Same parts (number, name, state mark, TAKE, replay ring) in both, so it is learned once.
 */
@Composable
fun CameraTile(s: StreamingService, user: UserP, number: Int, modifier: Modifier = Modifier, large: Boolean = false) {
    val r = rs()
    val view = LocalView.current
    val me = user.userId == s.roster.currentUser
    val name = "${s.roster.nameFor(user)}${if (me) " (you)" else ""}"
    val live = user.live
    val online = user.connected
    val canTake = online && !live

    val ring: @Composable () -> Unit = {
        Box(
            Modifier.alpha(if (online) 1f else 0.55f)
                .then(if (!online) Modifier.pointerInput(Unit) { awaitPointerEventScope { while (true) awaitPointerEvent().changes.forEach { it.consume() } } } else Modifier)
                .size(r.dp(if (large) 74 else 48)).clip(RoundedCornerShape(r.dp(14))).background(AppColors.panel)
                .border(r.dp(2), AppColors.borderStrong, RoundedCornerShape(r.dp(14))),
            contentAlignment = Alignment.Center,
        ) {
            ReplayButton(
                onSet = { s.requestReplay(user.userId) }, color = AppColors.accentAlert,
                left = s.replays.leftFor(user.userId), counting = s.replays.countingFor(user.userId),
                size = if (large) 54f else 34f,
            )
        }
    }
    val shape = RoundedCornerShape(r.dp(16))
    val deco = Modifier.clip(shape).background(if (online) AppColors.panel else AppColors.panelAlt)
        .border(r.dp(2), if (live) AppColors.error else AppColors.borderStrong, shape)

    if (!large) {
        Row(modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Row(
                Modifier.weight(1f).height(r.tap(56) + r.dp(4)).then(deco)
                    .then(if (canTake) Modifier.clickable { view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP); s.roster.takeCamera(user) } else Modifier)
                    .padding(horizontal = r.dp(8)),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IndexBadge(number, muted = !online)
                Spacer(Modifier.width(r.dp(8)))
                Text(
                    name, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f),
                    style = AppText.body(r.fs(15), if (online) AppColors.textPrimary else AppColors.textSecondary, FontWeight.ExtraBold),
                )
                when {
                    live -> OnAirMark()
                    !online -> LinkMark(connected = false)
                    // A cue, not a separate button: the whole tile is the target.
                    else -> Box(
                        Modifier.height(r.dp(34)).clip(RoundedCornerShape(r.dp(10))).background(AppColors.accentPrimary).padding(horizontal = r.dp(14)),
                        contentAlignment = Alignment.Center,
                    ) { Text("TAKE", style = AppText.display(r.fs(16), AppColors.onMediaText)) }
                }
            }
            Spacer(Modifier.width(r.dp(6)))
            ring()
        }
        return
    }

    Column(modifier.fillMaxSize().then(deco).padding(r.dp(10))) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            IndexBadge(number, size = 26f, muted = !online)
            Spacer(Modifier.width(r.dp(8)))
            Text(
                name, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f),
                style = AppText.body(r.fs(18), if (online) AppColors.textPrimary else AppColors.textSecondary, FontWeight.ExtraBold),
            )
            if (live) OnAirMark() else LinkMark(connected = online)
        }
        Spacer(Modifier.height(r.dp(8)))
        Row(Modifier.weight(1f).fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.weight(1f).fillMaxSize()) {
                ConsoleButton(
                    tone = if (canTake) ConsoleTone.PRIMARY else ConsoleTone.NEUTRAL, expand = true,
                    onTap = if (canTake) ({ s.roster.takeCamera(user) }) else null,
                ) { Text(if (live) "ON AIR" else if (online) "TAKE" else "OFFLINE", style = AppText.display(r.fs(30)), maxLines = 1) }
            }
            Spacer(Modifier.width(r.dp(8)))
            ring()
        }
    }
}

/** Narrow column of tiles: what the host (and a delegate who also logs events) keeps under the camera preview. */
@Composable
fun CameraTakeList(s: StreamingService) {
    val r = rs()
    val users = s.roster.users.collectAsStateValue()
    LazyColumn(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(r.dp(6))) {
        itemsIndexed(users, key = { _, u -> u.userId }) { i, u -> CameraTile(s, u, i + 1) }
    }
}

/** The big grid a camera switcher gets on the right: all cameras at once, large TAKE buttons. */
@Composable
fun CameraGrid(s: StreamingService) {
    val r = rs()
    val users = s.roster.users.collectAsStateValue()
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val rows = ((users.size + 1) / 2).coerceIn(1, 2)
        val gap = r.dp(8)
        val tileH: Dp = (maxHeight - gap * (rows - 1)) / rows
        LazyVerticalGrid(
            GridCells.Fixed(2), Modifier.fillMaxSize(),
            horizontalArrangement = Arrangement.spacedBy(gap), verticalArrangement = Arrangement.spacedBy(gap),
        ) {
            itemsIndexed(users, key = { _, u -> u.userId }) { i, u -> CameraTile(s, u, i + 1, Modifier.height(tileH), large = true) }
        }
    }
}

/** Read-only strip: who is connected and who is on air. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun CameraStatusStrip(s: StreamingService) {
    val r = rs()
    val users = s.roster.users.collectAsStateValue()
    FlowRow(horizontalArrangement = Arrangement.spacedBy(r.dp(6)), verticalArrangement = Arrangement.spacedBy(r.dp(6))) {
        users.forEachIndexed { i, u ->
            Row(
                Modifier.clip(RoundedCornerShape(r.dp(14))).background(AppColors.panel)
                    .border(r.dp(2), if (u.live) AppColors.error else AppColors.borderStrong, RoundedCornerShape(r.dp(14)))
                    .padding(horizontal = r.dp(8), vertical = r.dp(6)),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IndexBadge(i + 1, size = 22f, muted = !u.connected)
                Spacer(Modifier.width(r.dp(6)))
                if (u.live) OnAirMark(size = 18f) else LinkMark(connected = u.connected)
            }
        }
    }
}

@Composable
internal fun <T> kotlinx.coroutines.flow.StateFlow<T>.collectAsStateValue(): T =
    this.collectAsState().value
