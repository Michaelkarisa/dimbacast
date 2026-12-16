package com.dimbacast.dimbacast.ui.events

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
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
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.outlined.Bookmark
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.Movie
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import com.dimbacast.dimbacast.core.AppToast
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.dimbacast.dimbacast.core.AppColors
import com.dimbacast.dimbacast.core.AppText
import com.dimbacast.dimbacast.core.rs
import com.dimbacast.dimbacast.models.EncodedEvent
import com.dimbacast.dimbacast.models.SavedEvent
import com.dimbacast.dimbacast.services.SavedEventsService
import com.dimbacast.dimbacast.services.StreamingService
import com.dimbacast.dimbacast.ui.common.AdaptiveSpinner
import com.dimbacast.dimbacast.ui.common.BottomSheetDialog
import com.dimbacast.dimbacast.ui.common.ConsoleButton
import com.dimbacast.dimbacast.ui.common.ConsoleTone
import com.dimbacast.dimbacast.ui.common.OverlayController
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * The EventManager on the phone. "Save event" captures the last seconds of this camera; here they are
 * listed, turned into .mp4 files, and cleaned up. Reached from the More menu.
 */
fun showSavedEvents(overlay: OverlayController, s: StreamingService) {
    s.saved.refresh()
    overlay.show { dismiss -> BottomSheetDialog(dismiss) { SavedEventsSheet(s.saved, dismiss) } }
}

private fun size(bytes: Long) = if (bytes >= 1L shl 20) "%.1f MB".format(bytes / (1 shl 20).toDouble()) else "%.0f KB".format(bytes / 1024.0)
private fun whenText(ms: Long) = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date(ms))

@Composable
private fun SavedEventsSheet(service: SavedEventsService, onClose: () -> Unit) {
    val r = rs()
    val st by service.state.collectAsState()
    var tab by remember { mutableIntStateOf(0) }
    var confirm by remember { mutableStateOf<Pair<String, () -> Unit>?>(null) }

    confirm?.let { (what, run) ->
        AlertDialog(
            onDismissRequest = { confirm = null },
            title = { Text("Delete $what?") }, text = { Text("This cannot be undone.") },
            dismissButton = { TextButton(onClick = { confirm = null }) { Text("Cancel") } },
            confirmButton = { TextButton(onClick = { confirm = null; run() }) { Text("Delete", color = AppColors.error) } },
        )
    }

    Column(Modifier.padding(horizontal = r.dp(14), vertical = r.dp(10))) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("SAVED EVENTS", style = AppText.display(r.fs(22)), modifier = Modifier.weight(1f))
            if (st.loading) AdaptiveSpinner(size = 22f)
            Spacer(Modifier.width(r.dp(8)))
            ConsoleButton(width = 44f, height = 44f, description = "Refresh", onTap = { service.refresh() }) { Icon(Icons.Filled.Refresh, null, modifier = Modifier.size(r.dp(22))) }
            Spacer(Modifier.width(r.dp(8)))
            ConsoleButton(width = 44f, height = 44f, description = "Close", onTap = onClose) { Icon(Icons.Filled.Close, null, modifier = Modifier.size(r.dp(22))) }
        }
        TabRow(selectedTabIndex = tab, containerColor = Color0, contentColor = AppColors.accentPrimary) {
            Tab(tab == 0, { tab = 0 }, text = { Text("Not encoded (${st.events.size})") }, selectedContentColor = AppColors.accentPrimary, unselectedContentColor = AppColors.textSecondary)
            Tab(tab == 1, { tab = 1 }, text = { Text("Videos (${st.encoded.size})") }, selectedContentColor = AppColors.accentPrimary, unselectedContentColor = AppColors.textSecondary)
        }
        Box(Modifier.fillMaxWidth().height(r.dp(230)).padding(top = r.dp(6))) {
            if (tab == 0) EventList(service, st.events, st.busy) { what, run -> confirm = what to run }
            else VideoList(service, st.encoded, st.busy) { what, run -> confirm = what to run }
        }
        st.message?.let { Text(it, style = AppText.body(r.fs(14), AppColors.textSecondary), modifier = Modifier.padding(top = r.dp(6))) }
    }
}

private val Color0 = androidx.compose.ui.graphics.Color.Transparent

@Composable
private fun Empty(text: String) {
    val r = rs()
    Box(Modifier.fillMaxWidth().height(r.dp(230)), contentAlignment = Alignment.Center) { Text(text, style = AppText.body(r.fs(15), AppColors.textSecondary)) }
}

@Composable
private fun EventList(service: SavedEventsService, events: List<SavedEvent>, busyIds: Set<String>, confirm: (String, () -> Unit) -> Unit) {
    val r = rs()
    if (events.isEmpty()) { Empty("No saved events. Use Save on the camera."); return }
    LazyColumn(verticalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(r.dp(6))) {
        items(events, key = { it.id }) { e ->
            val busy = busyIds.contains(e.id)
            ItemRow(Icons.Outlined.Bookmark, if (e.id.startsWith("event_")) whenText(e.createdAtMs) else e.id, "${whenText(e.createdAtMs)} · ${"%.1f".format(e.durationMs / 1000.0)} s · ${size(e.sizeBytes)}", busy) {
                ConsoleButton(tone = ConsoleTone.PRIMARY, width = 104f, height = 44f, onTap = if (busy) null else ({ service.encode(e) })) { Text("ENCODE", style = AppText.display(r.fs(16))) }
                Spacer(Modifier.width(r.dp(6)))
                Trash(if (busy) null else ({ confirm("this event") { service.deleteEvent(e) } }))
            }
        }
    }
}

@Composable
private fun VideoList(service: SavedEventsService, list: List<EncodedEvent>, busyIds: Set<String>, confirm: (String, () -> Unit) -> Unit) {
    val r = rs()
    val context = LocalContext.current
    if (list.isEmpty()) { Empty("No videos yet. Encode a saved event."); return }
    LazyColumn(verticalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(r.dp(6))) {
        items(list, key = { it.relativePath }) { e ->
            val busy = busyIds.contains(e.relativePath)
            ItemRow(Icons.Outlined.Movie, e.name, "${e.relativePath} · ${size(e.sizeBytes)}", busy) {
                ConsoleButton(width = 104f, height = 44f, onTap = if (busy) null else ({ service.decode(e) })) { Text("TO H.264", style = AppText.display(r.fs(15))) }
                Spacer(Modifier.width(r.dp(6)))
                ConsoleButton(tone = ConsoleTone.PRIMARY, width = 44f, height = 44f, description = "Share", onTap = if (busy) null else ({
                    service.share(context, e)?.let { AppToast.show(it) }
                })) { Icon(Icons.Filled.Share, null, modifier = Modifier.size(r.dp(22))) }
                Spacer(Modifier.width(r.dp(6)))
                Trash(if (busy) null else ({ confirm(e.name) { service.deleteFile(e) } }))
            }
        }
    }
}

@Composable
private fun Trash(onTap: (() -> Unit)?) {
    val r = rs()
    ConsoleButton(width = 44f, height = 44f, description = "Delete", onTap = onTap) {
        Icon(Icons.Outlined.DeleteOutline, null, modifier = Modifier.size(r.dp(22)), tint = if (onTap == null) androidx.compose.material3.LocalContentColor.current else AppColors.error)
    }
}

@Composable
private fun ItemRow(icon: ImageVector, title: String, meta: String, busy: Boolean, actions: @Composable () -> Unit) {
    val r = rs()
    val shape = RoundedCornerShape(r.dp(14))
    Row(Modifier.fillMaxWidth().clip(shape).background(AppColors.bg).border(1.dp, AppColors.border, shape).padding(r.dp(8)), verticalAlignment = Alignment.CenterVertically) {
        Icon(icon, null, tint = AppColors.textSecondary, modifier = Modifier.size(r.dp(26)))
        Spacer(Modifier.width(r.dp(10)))
        Column(Modifier.weight(1f)) {
            Text(title, maxLines = 1, overflow = TextOverflow.Ellipsis, style = AppText.body(r.fs(16), weight = FontWeight.ExtraBold))
            Text(meta, maxLines = 1, overflow = TextOverflow.Ellipsis, style = AppText.body(r.fs(14), AppColors.textSecondary))
        }
        if (busy) AdaptiveSpinner(size = 22f) else actions()
    }
}
