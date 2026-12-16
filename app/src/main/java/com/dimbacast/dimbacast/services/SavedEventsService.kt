package com.dimbacast.dimbacast.services

import android.content.ClipData
import android.content.Context
import android.content.Intent
import androidx.core.content.FileProvider
import com.dimbacast.dimbacast.core.App
import com.dimbacast.dimbacast.models.EncodedEvent
import com.dimbacast.dimbacast.models.SavedEvent
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class SavedEventsState(
    val events: List<SavedEvent> = emptyList(),
    val encoded: List<EncodedEvent> = emptyList(),
    /** ids or paths with an action running */
    val busy: Set<String> = emptySet(),
    val message: String? = null,
    val loading: Boolean = false,
)

/**
 * The EventManager on the phone: replay snapshots saved with "Save event", their .mp4 encodes, and
 * cleaning up. Every call is blocking file I/O so it runs on IO, and the lists refresh afterwards.
 */
class SavedEventsService {
    private val _state = MutableStateFlow(SavedEventsState())
    val state: StateFlow<SavedEventsState> = _state.asStateFlow()

    private val mgr get() = App.bridge.events

    fun refresh() { App.scope.launch { refreshNow() } }

    private suspend fun refreshNow() {
        _state.update { it.copy(loading = true) }
        try {
            val (e, enc) = withContext(Dispatchers.IO) { mgr.listEvents() to mgr.listEncodedEvents() }
            _state.update { it.copy(events = e, encoded = enc) }
        } catch (_: Exception) {
            _state.update { it.copy(message = "Could not read saved events") }
        }
        _state.update { it.copy(loading = false) }
    }

    private fun run(key: String, job: suspend () -> String?) {
        App.scope.launch {
            _state.update { it.copy(busy = it.busy + key, message = null) }
            val msg = try { withContext(Dispatchers.IO) { job() } } catch (e: Exception) { "Failed: ${e.message}" }
            _state.update { it.copy(busy = it.busy - key, message = msg) }
            refreshNow()
        }
    }

    fun encode(e: SavedEvent) = run(e.id) {
        val path = mgr.encode(e.id)
        if (path == null) "Encoding failed" else "Saved ${path.substringAfterLast('/')}"
    }

    fun decode(e: EncodedEvent) = run(e.relativePath) {
        val file = mgr.decode(e.relativePath)
        if (file == null) "Decoding failed" else "H.264 written to ${file.absolutePath}"
    }

    fun deleteEvent(e: SavedEvent) = run(e.id) { if (mgr.deleteEvent(e.id)) "Event deleted" else "Could not delete" }
    fun deleteFile(e: EncodedEvent) = run(e.relativePath) { if (mgr.deleteFile(e.relativePath)) "Video deleted" else "Could not delete" }

    /**
     * Opens the system share sheet (WhatsApp, Telegram, Drive, ...) for an encoded clip. [context] should be
     * an Activity so the chooser opens on top of the app. Returns an error message, or null on success.
     */
    fun share(context: Context, e: EncodedEvent): String? {
        val file = try { mgr.resolve(e.relativePath) } catch (_: Exception) { null }
        if (file == null || !file.isFile) return "The video file is missing"
        return try {
            val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
            val send = Intent(Intent.ACTION_SEND).apply {
                type = "video/mp4"
                putExtra(Intent.EXTRA_STREAM, uri)
                putExtra(Intent.EXTRA_SUBJECT, e.name)
                clipData = ClipData.newRawUri(e.name, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            val chooser = Intent.createChooser(send, "Share ${e.name}").apply {
                if (context !is android.app.Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(chooser)
            null
        } catch (ex: Exception) {
            "Could not share: ${ex.message}"
        }
    }
}
