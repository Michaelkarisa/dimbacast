package com.dimbacast.dimbacast

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewmodel.compose.viewModel
import com.dimbacast.dimbacast.core.App
import com.dimbacast.dimbacast.core.DimbaCastTheme
import com.dimbacast.dimbacast.core.SystemUi
import com.dimbacast.dimbacast.services.NetworkProvider
import com.dimbacast.dimbacast.ui.StreamingScreen
import com.dimbacast.dimbacast.ui.setup.SetupScreen
import com.dimbacast.dimbacast.ui.setup.StreamParams

/** Top-level navigation state: setup, or a running stream. Survives rotation. */
class AppViewModel : ViewModel() {
    var stream by mutableStateOf<StreamParams?>(null)
    val network = NetworkProvider()
    override fun onCleared() { network.dispose() }
}

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        // Never draw in the punch hole / notch area: the system keeps the window beside it (that strip stays
        // black). Applied again to every dialog window in Overlay.kt.
        SystemUi.avoidCutout(window)
        SystemUi.attach(this)
        setContent {
            // Fixed-height console rows cannot grow with the system font size, so cap it: still larger text
            // for people who need it, but never overflow.
            val d = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(d.density, d.fontScale.coerceIn(0.9f, 1.2f))) {
                DimbaCastTheme { Root() }
            }
        }
    }

    override fun onDestroy() {
        SystemUi.detach(this)
        // Release the camera / encoder / socket only when the app is really going away, not on rotation.
        if (isFinishing) App.bridge.shutdown()
        super.onDestroy()
    }
}

@Composable
private fun Root(vm: AppViewModel = viewModel(), setup: com.dimbacast.dimbacast.ui.setup.SetupViewModel = viewModel()) {
    val params = vm.stream
    if (params == null) SetupScreen(onStart = { vm.stream = it }, vm = setup)
    // Stream keys are wiped from memory the moment the stream ends.
    else StreamingScreen(params, vm.network, onExit = { vm.stream = null; setup.clearSecrets() })
}
