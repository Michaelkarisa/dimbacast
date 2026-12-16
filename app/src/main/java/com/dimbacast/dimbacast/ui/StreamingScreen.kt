package com.dimbacast.dimbacast.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import com.dimbacast.dimbacast.core.AppColors
import com.dimbacast.dimbacast.core.AppToast
import com.dimbacast.dimbacast.core.rs
import com.dimbacast.dimbacast.services.NetworkProvider
import com.dimbacast.dimbacast.services.StreamingService
import com.dimbacast.dimbacast.services.StreamingSession
import com.dimbacast.dimbacast.stream.StreamForegroundService
import com.dimbacast.dimbacast.ui.common.AdaptiveSpinner
import com.dimbacast.dimbacast.ui.common.OverlayController
import com.dimbacast.dimbacast.ui.common.OverlayHost
import com.dimbacast.dimbacast.ui.common.value
import com.dimbacast.dimbacast.ui.console.ConsoleLayout
import com.dimbacast.dimbacast.ui.console.FullCameraLayout
import com.dimbacast.dimbacast.ui.setup.StreamParams
import com.dimbacast.dimbacast.core.App
import kotlinx.coroutines.launch

/**
 * The match screen. It owns only navigation concerns (back, exit, the "stopping" overlay) and picks
 * between the whole-screen camera and the console. What is on the console is decided by the user's privileges.
 */
@Composable
fun StreamingScreen(params: StreamParams, network: NetworkProvider, onExit: () -> Unit) {
    val r = rs()
    val scope = rememberCoroutineScope()
    val session = remember { StreamingSession() }
    val overlay = remember { OverlayController() }
    val service by session.service.collectAsState()
    var expanded by remember { mutableStateOf(true) }   // true = whole-screen camera, false = console
    var stopping by remember { mutableStateOf(false) }
    var exiting by remember { mutableStateOf(false) }
    var confirmExit by remember { mutableStateOf(false) }
    var shuttingDown by remember { mutableStateOf(false) }

    /** Await the native teardown before leaving. */
    suspend fun shutdown() {
        if (shuttingDown) return
        shuttingDown = true
        stopping = true
        try { session.service.value?.stopNative() } catch (_: Exception) { /* must never block leaving the screen */ }
        finally { stopping = false }
    }

    fun exit() {
        scope.launch {
            exiting = true
            shutdown()
            confirmExit = false
            kotlinx.coroutines.delay(500)
            exiting = false
            onExit()
        }
    }

    LaunchedEffect(Unit) {
        session.start(params.matchData, params.otherMatchData, params.shared, params.role, params.rtmpUrls, params.username, params.quality, network)
    }
    DisposableEffect(Unit) {
        // The foreground service keeps the camera + mic alive when the app is in the background; its
        // notification's Stop button ends the stream cleanly.
        StreamForegroundService.start(App.app)
        StreamForegroundService.onStopRequested = { exit() }
        onDispose {
            StreamForegroundService.onStopRequested = null
            StreamForegroundService.stop(App.app)
            session.dispose()
        }
    }

    // A user who has just been given a job lands on the console (the job takes two thirds of the screen);
    // a user whose last job is taken back returns to the full camera.
    val s = service
    if (s != null) {
        val caps = s.roster.capabilities.value()
        val hasConsole = caps.showsConsole && s.rules.hasConsole
        var hadConsole by remember(s) { mutableStateOf(hasConsole) }
        LaunchedEffect(s) { expanded = !hasConsole }
        LaunchedEffect(hasConsole) { if (hasConsole != hadConsole) { hadConsole = hasConsole; expanded = !hasConsole } }
    }

    BackHandler {
        // Back from the full camera returns to the console first (if there is one).
        val cur = service
        if (expanded && cur != null && cur.caps.showsConsole && cur.rules.hasConsole) expanded = false
        else confirmExit = true
    }

    OverlayHost(overlay) {
        Box(Modifier.fillMaxSize().background(AppColors.bg).safeDrawingPadding()) {
            if (s == null) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { AdaptiveSpinner() }
            } else {
                if (expanded) FullCameraLayout(s, onCollapse = {
                    if (!s.rules.hasConsole) AppToast.show("${s.rules.label} console is not available yet") else expanded = false
                }) else ConsoleLayout(s, onExpandCamera = { expanded = true })

                if (stopping) {
                    Box(Modifier.fillMaxSize().background(AppColors.onMediaScrim), contentAlignment = Alignment.Center) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            AdaptiveSpinner()
                            Spacer(Modifier.height(r.dp(16)))
                            Text("Stopping…", color = AppColors.onMediaText, fontSize = r.fs(16))
                        }
                    }
                }
            }
        }
        if (confirmExit) {
            AlertDialog(
                onDismissRequest = { if (!exiting) confirmExit = false },
                title = { Text("Warning", color = Color.Red, fontWeight = androidx.compose.ui.text.font.FontWeight.Bold) },
                text = { Text("Do you want to exit broadcasting?") },
                dismissButton = { OutlinedButton(onClick = { confirmExit = false }, enabled = !exiting) { Text("Cancel") } },
                confirmButton = {
                    OutlinedButton(onClick = { exit() }, enabled = !exiting) {
                        if (exiting) { AdaptiveSpinner(size = 22f); Spacer(Modifier.width(8.dp)); Text("Exiting...") } else Text("Exit")
                    }
                },
            )
        }
    }
}
