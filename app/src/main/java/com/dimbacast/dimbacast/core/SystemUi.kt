package com.dimbacast.dimbacast.core

import android.app.Activity
import android.content.pm.ActivityInfo
import android.os.Build
import android.view.View
import android.view.Window
import android.view.WindowManager
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import kotlinx.coroutines.flow.MutableStateFlow
import java.lang.ref.WeakReference

/** Which way the phone is held while streaming. LANDSCAPE_LEFT = top of the phone to the left. */
enum class DeviceOrientation { PORTRAIT_UP, LANDSCAPE_LEFT, LANDSCAPE_RIGHT }

/** Window-level switches the streaming session needs: orientation, immersive mode, keep-screen-on. */
object SystemUi {
    private var ref: WeakReference<Activity>? = null
    private val activity: Activity? get() = ref?.get()

    /** The orientation last requested. The camera preview reads this to rotate itself. */
    val orientation = MutableStateFlow(DeviceOrientation.PORTRAIT_UP)

    fun attach(a: Activity) { ref = WeakReference(a) }
    fun detach(a: Activity) { if (activity === a) ref = null }

    fun setOrientation(o: DeviceOrientation) {
        orientation.value = o
        activity?.requestedOrientation = when (o) {
            DeviceOrientation.PORTRAIT_UP -> ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
            DeviceOrientation.LANDSCAPE_LEFT -> ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
            DeviceOrientation.LANDSCAPE_RIGHT -> ActivityInfo.SCREEN_ORIENTATION_REVERSE_LANDSCAPE
        }
    }

    /** True while the streaming screen is up: every window (including dialogs) then hides the system bars. */
    @Volatile var isImmersive = false
        private set

    /**
     * Keeps a window OUT of the punch hole / notch area: the system lays it out beside the cutout (leaving
     * that strip black) so nothing of the app is ever drawn there. Applied to the activity and to every dialog.
     */
    fun avoidCutout(window: Window) {
        if (Build.VERSION.SDK_INT < 28) return
        val attrs = window.attributes
        attrs.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_NEVER
        window.attributes = attrs
    }

    /** Applies the current immersive state to one window. */
    private fun applyImmersive(window: Window, view: View, on: Boolean) {
        avoidCutout(window)
        val controller = WindowCompat.getInsetsController(window, view)
        if (on) {
            controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            controller.hide(WindowInsetsCompat.Type.systemBars())
        } else {
            controller.show(WindowInsetsCompat.Type.systemBars())
        }
    }

    /** Hides the status and navigation bars (swipe to reveal) or brings them back. */
    fun immersive(on: Boolean) {
        isImmersive = on
        val a = activity ?: return
        applyImmersive(a.window, a.window.decorView, on)
    }

    /** Dialogs and sheets are separate windows: they follow the activity's state, so the lineup page matches the console. */
    fun applyToDialog(window: Window) = applyImmersive(window, window.decorView, isImmersive)

    fun keepScreenOn(on: Boolean) {
        val w = activity?.window ?: return
        if (on) w.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else w.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }
}
