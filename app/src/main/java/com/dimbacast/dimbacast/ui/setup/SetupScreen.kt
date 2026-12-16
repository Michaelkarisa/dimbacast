package com.dimbacast.dimbacast.ui.setup

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.expandVertically
import androidx.compose.animation.scaleIn
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.BroadcastOnPersonal
import androidx.compose.material.icons.filled.CalendarToday
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Facebook
import androidx.compose.material.icons.filled.LocationOn
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.People
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Tag
import androidx.compose.material.icons.filled.Videocam
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material.icons.filled.VpnKey
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.viewmodel.compose.viewModel
import com.dimbacast.dimbacast.R
import com.dimbacast.dimbacast.api.Api
import com.dimbacast.dimbacast.core.AppConfig
import com.dimbacast.dimbacast.core.rs
import com.dimbacast.dimbacast.models.MatchData
import com.dimbacast.dimbacast.models.Role
import com.dimbacast.dimbacast.services.ConsentService
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private val Purple = Color(0xFF9C27B0)
private val Blue = Color(0xFF2196F3)
private val Grey600 = Color(0xFF757575)
private val Grey300 = Color(0xFFE0E0E0)

@Composable
fun SetupScreen(onStart: (StreamParams) -> Unit, vm: SetupViewModel = viewModel()) {
    val r = rs()
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val snack = remember { SnackbarHostState() }
    var splash by remember { mutableStateOf(true) }
    var showConsent by remember { mutableStateOf(false) }
    var showPermissions by remember { mutableStateOf(false) }
    var consentAccepted by remember { mutableStateOf(ConsentService.hasAccepted()) }

    fun granted() = listOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO)
        .all { ContextCompat.checkSelfPermission(ctx, it) == PackageManager.PERMISSION_GRANTED }

    val notifLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {}
    val permLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { res ->
        val ok = res.values.all { it }
        vm.permissionError = when {
            ok -> ""
            else -> {
                val activity = ctx as? android.app.Activity
                val permanent = activity != null && res.filterValues { !it }.keys.any { !androidx.core.app.ActivityCompat.shouldShowRequestPermissionRationale(activity, it) }
                if (permanent) "Camera/microphone access was denied. Enable it from system Settings to stream."
                else "Camera & microphone access is required to stream. Tap to grant access."
            }
        }
        if (ok && android.os.Build.VERSION.SDK_INT >= 33) notifLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
    }

    // Consent first, then the explained permission request, then the device benchmark.
    fun requestPermissions() {
        if (!consentAccepted) { showConsent = true; return }
        if (granted()) { vm.permissionError = ""; vm.checkCapabilities(); return }
        showPermissions = true
    }

    LaunchedEffect(Unit) { delay(2000); splash = false; requestPermissions() }
    LaunchedEffect(consentAccepted, granted()) { if (!splash && consentAccepted && granted()) vm.checkCapabilities() }

    if (splash) {
        Box(Modifier.fillMaxSize().background(Color.White), contentAlignment = Alignment.Center) {
            coil.compose.AsyncImage(
                model = R.drawable.splash_logo, contentDescription = "DimbaCast",
                modifier = Modifier.size((r.shortestSide * 0.8f).dp),
                contentScale = androidx.compose.ui.layout.ContentScale.Fit,
            )
        }
        return
    }

    if (showConsent) ConsentSheet(
        onAccept = { ConsentService.accept(); consentAccepted = true; showConsent = false; requestPermissions() },
        onDecline = { showConsent = false; vm.permissionError = "Please accept the Terms and Privacy Policy to start streaming." },
    )
    if (showPermissions) PermissionsSheet(
        onContinue = { showPermissions = false; permLauncher.launch(arrayOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO)) },
        onDismiss = {
            showPermissions = false
            vm.permissionError = "Camera & microphone access is required to stream. Tap to grant access."
        },
    )
    vm.warning?.let { w ->
        AlertDialog(
            onDismissRequest = { vm.warning = null },
            title = { Text("Warning", color = Color.Red, fontWeight = FontWeight.Bold, textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth()) },
            text = { Text(w, textAlign = TextAlign.Center) },
            confirmButton = { TextButton(onClick = { vm.warning = null }) { Text("Continue") } },
        )
    }

    val accent = if (vm.role == Role.HOST) Purple else Blue
    Box(Modifier.fillMaxSize().background(Color(0xFFFAFAFA)).safeDrawingPadding()) {
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = r.dp(20))) {
            Text("Setup Your Session", modifier = Modifier.fillMaxWidth().padding(vertical = r.dp(14)), textAlign = TextAlign.Center, fontSize = r.fs(20), fontWeight = FontWeight.SemiBold, color = Color.Black)
            if (AppConfig.debug) vm.deviceCaps.forEach { (k, v) -> Text("$k: $v") }
            Spacer(Modifier.height(r.dp(20)))
            if (vm.permissionError.isNotEmpty()) {
                PermissionBanner(vm.permissionError) {
                    if (vm.permissionError.contains("system Settings")) ctx.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${ctx.packageName}")))
                    else requestPermissions()
                }
                Spacer(Modifier.height(r.dp(16)))
            }

            RoleSelection(vm)
            Spacer(Modifier.height(r.dp(30)))
            StreamDetails(vm, accent)
            AnimatedVisibility(vm.matchData != null, enter = fadeIn(tween(500)) + slideInVertically(tween(500)) { it / 3 } + scaleIn(tween(500), 0.9f)) {
                Column { Spacer(Modifier.height(r.dp(20))); vm.matchData?.let { MatchCard(it) } }
            }
            if (vm.role == Role.STREAMER) { Spacer(Modifier.height(r.dp(8))); QualityRow(vm, Blue) }
            Spacer(Modifier.height(r.dp(20)))
            LabeledField("Username", vm.username, { vm.username = it }, Icons.Filled.Person, "Enter your username", accent)
            AnimatedVisibility(vm.role == Role.HOST, enter = fadeIn(tween(500)) + expandVertically(), exit = fadeOut() + shrinkVertically()) {
                Column { Spacer(Modifier.height(r.dp(30))); Platforms(vm) }
            }
            Spacer(Modifier.height(r.dp(40)))
            ActionButton(vm) {
                // Never open the camera screen without camera + microphone access (or without consent).
                if (!consentAccepted || !granted()) { requestPermissions(); return@ActionButton }
                if (vm.role == Role.HOST) {
                    val problem = vm.validateHost()
                    if (problem != null) { scope.launch { snack.showSnackbar(problem) }; return@ActionButton }
                }
                onStart(vm.buildParams())
            }
            Spacer(Modifier.height(r.dp(10)))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = { ConsentService.open(ConsentService.TERMS_URL) }) { Text("Terms") }
                Text("·")
                TextButton(onClick = { ConsentService.open(ConsentService.PRIVACY_URL) }) { Text("Privacy Policy") }
            }
            Spacer(Modifier.height(r.dp(20)))
        }
        SnackbarHost(snack, Modifier.align(Alignment.BottomCenter))
    }
}

@Composable
private fun RoleSelection(vm: SetupViewModel) {
    val r = rs()
    Column {
        Text("Choose Your Role", fontSize = r.fs(24), fontWeight = FontWeight.Bold, color = Color.Black)
        Spacer(Modifier.height(r.dp(8)))
        Text("Select how you want to participate in the live stream", fontSize = r.fs(16), color = Grey600)
        Spacer(Modifier.height(r.dp(20)))
        Row {
            RoleCard("Streamer", "Help the host broadcast", Icons.Filled.Videocam, Blue, vm.role == Role.STREAMER, Modifier.weight(1f)) { vm.role = Role.STREAMER }
            Spacer(Modifier.width(r.dp(15)))
            RoleCard("Host", "Broadcast your match", Icons.Filled.BroadcastOnPersonal, Purple, vm.role == Role.HOST, Modifier.weight(1f)) { vm.role = Role.HOST }
        }
    }
}

@Composable
private fun RoleCard(title: String, desc: String, icon: ImageVector, color: Color, selected: Boolean, modifier: Modifier, onTap: () -> Unit) {
    val r = rs()
    val shape = RoundedCornerShape(r.dp(16))
    Column(
        modifier.clip(shape).background(if (selected) color else Color.White)
            .border(r.dp(if (selected) 2 else 1), if (selected) color else Grey300, shape).clickable { onTap() }.padding(r.dp(20)),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Icon(icon, null, tint = if (selected) Color.White else color, modifier = Modifier.size(r.dp(28)))
        Spacer(Modifier.height(r.dp(12)))
        Text(title, fontSize = r.fs(18), fontWeight = FontWeight.Bold, color = if (selected) Color.White else Color.Black)
        Spacer(Modifier.height(r.dp(8)))
        Text(desc, textAlign = TextAlign.Center, fontSize = r.fs(14), color = if (selected) Color.White.copy(alpha = 0.9f) else Grey600)
    }
}

@Composable
private fun FieldLabel(icon: ImageVector, label: String, accent: Color) {
    val r = rs()
    Row(verticalAlignment = Alignment.CenterVertically) {
        Icon(icon, null, tint = accent, modifier = Modifier.size(r.dp(20)))
        Spacer(Modifier.width(r.dp(8)))
        Text(label, fontSize = r.fs(16), color = Color(0xFF616161), fontWeight = FontWeight.Medium)
    }
    Spacer(Modifier.height(r.dp(8)))
}

@Composable
private fun BoxedField(
    value: String, onChange: (String) -> Unit, hint: String, modifier: Modifier = Modifier,
    secret: Boolean = false, trailing: (@Composable () -> Unit)? = null,
    keyboardOptions: KeyboardOptions = KeyboardOptions.Default,
) {
    val r = rs()
    TextField(
        value, onChange, modifier.fillMaxWidth().clip(RoundedCornerShape(r.dp(12))).background(Color.White).border(1.dp, Grey300, RoundedCornerShape(r.dp(12))),
        placeholder = { Text(hint, color = Color(0xFF9E9E9E)) }, singleLine = true,
        visualTransformation = if (secret) PasswordVisualTransformation() else VisualTransformation.None,
        trailingIcon = trailing,
        keyboardOptions = keyboardOptions,
        colors = TextFieldDefaults.colors(focusedContainerColor = Color.White, unfocusedContainerColor = Color.White, focusedIndicatorColor = Color.Transparent, unfocusedIndicatorColor = Color.Transparent),
    )
}

@Composable
private fun LabeledField(label: String, value: String, onChange: (String) -> Unit, icon: ImageVector, hint: String, accent: Color) {
    Column { FieldLabel(icon, label, accent); BoxedField(value, onChange, hint) }
}

@Composable
private fun StreamDetails(vm: SetupViewModel, accent: Color) {
    val r = rs()
    Column {
        Text("Stream Details", fontSize = r.fs(24), fontWeight = FontWeight.Bold, color = Color.Black)
        Spacer(Modifier.height(r.dp(15)))
        FieldLabel(Icons.Filled.Tag, "Match ID", accent)
        BoxedField(vm.matchId, vm::onMatchIdChanged, "Enter match ID", trailing = {
            if (vm.isLoading) CircularProgressIndicator(Modifier.size(r.dp(23)), strokeWidth = r.dp(3), color = accent)
        })
        if (vm.error.isNotEmpty()) Text(vm.error, color = Color.Red, fontSize = r.fs(12), modifier = Modifier.padding(start = r.dp(8), top = r.dp(4)))
    }
}

@Composable
private fun MatchCard(m: MatchData) {
    val r = rs()
    val views = when { m.views >= 1_000_000 -> "%.1fM views".format(m.views / 1_000_000.0); m.views >= 1000 -> "%.1fK views".format(m.views / 1000.0); else -> "${m.views} views" }
    Column(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(r.dp(16)))
            .background(Brush.linearGradient(listOf(Color(0xFF66BB6A), Color(0xFF43A047)))).padding(r.dp(20)),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(Api.getIcon()[m.type] ?: Icons.Filled.Videocam, null, tint = Color.White)
            Spacer(Modifier.width(r.dp(8)))
            Text("Match Found!", fontSize = r.fs(18), fontWeight = FontWeight.Bold, color = Color.White, modifier = Modifier.weight(1f))
            Box(Modifier.clip(RoundedCornerShape(r.dp(20))).background(Color(0xFFFF9800)).padding(horizontal = r.dp(12), vertical = r.dp(6))) {
                Text(m.status, color = Color.White, fontSize = r.fs(12), fontWeight = FontWeight.Bold)
            }
        }
        Spacer(Modifier.height(r.dp(12)))
        Text(m.league.name, fontSize = r.fs(20), fontWeight = FontWeight.Bold, color = Color.White)
        Spacer(Modifier.height(r.dp(8)))
        MatchRow(Icons.Filled.People, "${m.homeTeam.name} vs ${m.awayTeam.name}")
        MatchRow(Icons.Filled.CalendarToday, "${m.date} at ${m.time}")
        MatchRow(Icons.Filled.LocationOn, m.stadium)
        MatchRow(Icons.Filled.Visibility, views)
    }
}

@Composable
private fun MatchRow(icon: ImageVector, text: String) {
    val r = rs()
    Row(Modifier.padding(bottom = r.dp(8)), verticalAlignment = Alignment.CenterVertically) {
        Icon(icon, null, tint = Color.White.copy(alpha = 0.9f), modifier = Modifier.size(r.dp(16)))
        Spacer(Modifier.width(r.dp(8)))
        Text(text, color = Color.White.copy(alpha = 0.9f), fontSize = r.fs(14))
    }
}

@Composable
private fun QualityRow(vm: SetupViewModel, color: Color) {
    val r = rs()
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        vm.qualities.forEach { q ->
            Row(Modifier.padding(r.dp(8)).clickable { vm.pickQuality(q) }, verticalAlignment = Alignment.CenterVertically) {
                Box(
                    Modifier.size(r.dp(20)).clip(RoundedCornerShape(r.dp(4))).background(if (vm.quality == q) color else Color.Transparent)
                        .border(r.dp(2), if (vm.quality == q) color else Color(0xFF484E51), RoundedCornerShape(r.dp(4))),
                    contentAlignment = Alignment.Center,
                ) { if (vm.quality == q) Icon(Icons.Filled.Check, null, tint = Color.White, modifier = Modifier.size(r.dp(14))) }
                Spacer(Modifier.width(r.dp(5)))
                Text("${q}p")
            }
        }
    }
}

@Composable
private fun Platforms(vm: SetupViewModel) {
    val r = rs()
    Column {
        Text("Streaming Platforms", fontSize = r.fs(24), fontWeight = FontWeight.Bold, color = Color.Black)
        Spacer(Modifier.height(r.dp(8)))
        QualityRow(vm, Purple)
        Spacer(Modifier.height(r.dp(8)))
        Text("Choose a platform to stream to", fontSize = r.fs(16), color = Grey600)
        Spacer(Modifier.height(r.dp(20)))
        PlatformTile("Facebook", Icons.Filled.Facebook, Color(0xFF1877F2), vm.facebookEnabled) {
            if (!vm.prewarmed) vm.prewarm(vm.quality)
            vm.facebookEnabled = !vm.facebookEnabled; if (vm.facebookEnabled) vm.youtubeEnabled = false
        }
        AnimatedVisibility(vm.facebookEnabled) { Column { Spacer(Modifier.height(r.dp(12))); KeyFields("Facebook", vm, vm.facebookKey, { vm.facebookKey = it }, vm.otherFacebookKey, { vm.otherFacebookKey = it }) } }
        Spacer(Modifier.height(r.dp(20)))
        PlatformTile("YouTube", Icons.Filled.PlayArrow, Color.Red, vm.youtubeEnabled) {
            if (!vm.prewarmed) vm.prewarm(vm.quality)
            vm.youtubeEnabled = !vm.youtubeEnabled; if (vm.youtubeEnabled) vm.facebookEnabled = false
        }
        AnimatedVisibility(vm.youtubeEnabled) { Column { Spacer(Modifier.height(r.dp(12))); KeyFields("YouTube", vm, vm.youtubeKey, { vm.youtubeKey = it }, vm.otherYoutubeKey, { vm.otherYoutubeKey = it }) } }
    }
}

@Composable
private fun PlatformTile(name: String, icon: ImageVector, color: Color, enabled: Boolean, onTap: () -> Unit) {
    val r = rs()
    val shape = RoundedCornerShape(r.dp(12))
    Row(
        Modifier.fillMaxWidth().clip(shape).background(Color.White).border(r.dp(if (enabled) 2 else 1), if (enabled) color else Grey300, shape)
            .clickable { onTap() }.padding(r.dp(16)),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(r.dp(40)).clip(RoundedCornerShape(r.dp(8))).background(color), contentAlignment = Alignment.Center) {
            Icon(icon, null, tint = Color.White, modifier = Modifier.size(r.dp(24)))
        }
        Spacer(Modifier.width(r.dp(16)))
        Text(name, fontSize = r.fs(18), fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
        Box(
            Modifier.size(r.dp(24)).clip(RoundedCornerShape(r.dp(4))).background(if (enabled) color else Color.Transparent).border(r.dp(2), if (enabled) color else Color(0xFFBDBDBD), RoundedCornerShape(r.dp(4))),
            contentAlignment = Alignment.Center,
        ) { if (enabled) Icon(Icons.Filled.Check, null, tint = Color.White, modifier = Modifier.size(r.dp(16))) }
    }
}

/**
 * Stream keys are pasted, not typed: long-press paste and the keyboard's clipboard suggestion both work
 * because the field stays a plain text field (no password input type, no auto-correct). A paste is cleaned
 * up: spaces and line breaks are dropped, and if a whole stream URL was copied only the key after the last
 * slash is kept.
 */
private val KeyOptions = KeyboardOptions(
    capitalization = androidx.compose.ui.text.input.KeyboardCapitalization.None,
    autoCorrectEnabled = false,
    keyboardType = androidx.compose.ui.text.input.KeyboardType.Text,
)

private fun cleanKey(raw: String): String = raw.filterNot { it.isWhitespace() }.substringAfterLast('/')

@Composable
private fun KeyFields(platform: String, vm: SetupViewModel, key: String, setKey: (String) -> Unit, otherKey: String, setOtherKey: (String) -> Unit) {
    val r = rs()
    var visible by remember { mutableStateOf(false) }
    var otherVisible by remember { mutableStateOf(false) }
    Column {
        FieldLabel(Icons.Filled.VpnKey, "Stream Key", Purple)
        BoxedField(key, { setKey(cleanKey(it)) }, "Paste your $platform stream key", secret = !visible, keyboardOptions = KeyOptions, trailing = {
            androidx.compose.material3.IconButton(onClick = { visible = !visible }) { Icon(if (visible) Icons.Filled.Visibility else Icons.Filled.VisibilityOff, null) }
        })
        Spacer(Modifier.height(r.dp(10)))
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.clickable { vm.share = !vm.share }) {
            Box(Modifier.padding(r.dp(5)).size(r.dp(20)).clip(RoundedCornerShape(r.dp(4))).background(if (vm.share) Purple else Color.Transparent).border(r.dp(2), if (vm.share) Purple else Grey600, RoundedCornerShape(r.dp(4))), contentAlignment = Alignment.Center) {
                if (vm.share) Icon(Icons.Filled.Check, null, tint = Color.White, modifier = Modifier.size(r.dp(14)))
            }
            Text("Share Stream Session", fontSize = r.fs(16), fontWeight = FontWeight.ExtraBold)
        }
        if (vm.share) {
            Spacer(Modifier.height(r.dp(10)))
            BoxedField(vm.otherMatchId, vm::onOtherMatchIdChanged, "Other team's match ID (optional)", trailing = {
                if (vm.isOtherLoading) CircularProgressIndicator(Modifier.size(r.dp(23)), strokeWidth = r.dp(3), color = Purple)
            })
            vm.otherMatchData?.let { Spacer(Modifier.height(r.dp(20))); MatchCard(it) }
            Spacer(Modifier.height(r.dp(10)))
            BoxedField(otherKey, { setOtherKey(cleanKey(it)) }, "Paste the other team's $platform stream key (required)", secret = !otherVisible, keyboardOptions = KeyOptions, trailing = {
                androidx.compose.material3.IconButton(onClick = { otherVisible = !otherVisible }) { Icon(if (otherVisible) Icons.Filled.Visibility else Icons.Filled.VisibilityOff, null) }
            })
            if (vm.otherError.isNotEmpty()) Text(vm.otherError, color = Color(0xFFE65100), fontSize = r.fs(12), modifier = Modifier.padding(start = r.dp(8), top = r.dp(4), end = r.dp(8)))
        }
    }
}

@Composable
private fun ActionButton(vm: SetupViewModel, onClick: () -> Unit) {
    val r = rs()
    val host = vm.role == Role.HOST
    val color = if (host) Purple else Blue
    Button(
        onClick, enabled = vm.canProceed, modifier = Modifier.fillMaxWidth().height(r.dp(60)), shape = RoundedCornerShape(r.dp(16)),
        colors = ButtonDefaults.buttonColors(containerColor = color, contentColor = Color.White),
        elevation = ButtonDefaults.buttonElevation(defaultElevation = 8.dp),
    ) {
        Icon(if (host) Icons.Filled.Videocam else Icons.Filled.PlayArrow, null, modifier = Modifier.size(r.dp(24)))
        Spacer(Modifier.width(r.dp(12)))
        Text(if (host) "Start Broadcasting" else "Join Stream", fontSize = r.fs(18), fontWeight = FontWeight.Bold)
    }
}

/** Retryable banner shown when camera/mic access isn't granted. */
@Composable
private fun PermissionBanner(message: String, onFix: () -> Unit) {
    val r = rs()
    val shape = RoundedCornerShape(r.dp(12))
    Row(Modifier.fillMaxWidth().clip(shape).background(Color(0x14FF9800)).border(1.dp, Color(0xFFFF9800), shape).padding(r.dp(14)), verticalAlignment = Alignment.CenterVertically) {
        Icon(Icons.Rounded.WarningAmber, null, tint = Color(0xFFFF9800))
        Spacer(Modifier.width(r.dp(10)))
        Text(message, modifier = Modifier.weight(1f), fontSize = r.fs(13), color = Color(0xDD000000))
        Spacer(Modifier.width(r.dp(8)))
        TextButton(onClick = onFix) { Text("Fix") }
    }
}

/** Explains each permission and requires an explicit per-item checkbox before the OS prompt fires. */
@Composable
private fun PermissionsSheet(onContinue: () -> Unit, onDismiss: () -> Unit) {
    val r = rs()
    var cam by remember { mutableStateOf(false) }
    var mic by remember { mutableStateOf(false) }
    com.dimbacast.dimbacast.ui.common.BottomSheetDialog(onDismiss = {}, maxWidthDp = 560) {
        Column(Modifier.padding(r.dp(20)).verticalScroll(rememberScrollState())) {
            Text("Before you start streaming", fontSize = r.fs(20), fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(r.dp(6)))
            Text("DimbaCast needs the following device access to broadcast the match:", fontSize = r.fs(14), color = Grey600)
            Spacer(Modifier.height(r.dp(16)))
            PermissionTile(Icons.Filled.Videocam, "Camera", "Used to capture and broadcast your live video feed of the match.", cam) { cam = it }
            Spacer(Modifier.height(r.dp(8)))
            PermissionTile(Icons.Filled.Mic, "Microphone", "Used to capture live match/crowd audio alongside your video.", mic) { mic = it }
            Spacer(Modifier.height(r.dp(20)))
            Button(onContinue, enabled = cam && mic, modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(r.dp(12)), contentPadding = androidx.compose.foundation.layout.PaddingValues(vertical = r.dp(14))) { Text("Continue") }
            TextButton(onDismiss, Modifier.fillMaxWidth()) { Text("Not now") }
        }
    }
}

@Composable
private fun PermissionTile(icon: ImageVector, title: String, description: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    val r = rs()
    val shape = RoundedCornerShape(r.dp(12))
    Row(
        Modifier.fillMaxWidth().clip(shape).background(if (checked) Blue.copy(alpha = 0.06f) else Color(0xFFFAFAFA)).border(1.dp, if (checked) Blue else Grey300, shape)
            .clickable { onChange(!checked) }.padding(r.dp(12)),
        verticalAlignment = Alignment.Top,
    ) {
        Icon(icon, null, tint = Blue)
        Spacer(Modifier.width(r.dp(12)))
        Column(Modifier.weight(1f)) {
            Text(title, fontWeight = FontWeight.Bold, fontSize = r.fs(15))
            Spacer(Modifier.height(r.dp(2)))
            Text(description, fontSize = r.fs(12), color = Grey600)
        }
        Checkbox(checked, onChange)
    }
}

@Composable
private fun ConsentSheet(onAccept: () -> Unit, onDecline: () -> Unit) {
    val r = rs()
    var agreed by remember { mutableStateOf(false) }
    com.dimbacast.dimbacast.ui.common.BottomSheetDialog(onDismiss = {}, maxWidthDp = 560) {
        Column(Modifier.padding(r.dp(20))) {
            Text("Terms & Privacy", fontSize = r.fs(20), fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(r.dp(8)))
            Text("DimbaCast sends your camera video, microphone audio and name to our servers to broadcast the match.")
            Spacer(Modifier.height(r.dp(12)))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Checkbox(agreed, { agreed = it })
                Text("I agree to the ")
                Text("Terms of Use", color = Blue, textDecoration = TextDecoration.Underline, modifier = Modifier.clickable { ConsentService.open(ConsentService.TERMS_URL) })
                Text(" and ")
                Text("Privacy Policy", color = Blue, textDecoration = TextDecoration.Underline, modifier = Modifier.clickable { ConsentService.open(ConsentService.PRIVACY_URL) })
                Text(".")
            }
            Spacer(Modifier.height(r.dp(12)))
            Button(onAccept, enabled = agreed, modifier = Modifier.fillMaxWidth()) { Text("Continue") }
            TextButton(onDecline, Modifier.fillMaxWidth()) { Text("Not now") }
        }
    }
}
