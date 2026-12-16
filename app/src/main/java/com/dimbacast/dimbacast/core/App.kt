package com.dimbacast.dimbacast.core

import android.app.Application
import com.dimbacast.dimbacast.stream.NativeBridge
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

/** Process-wide handles. Initialised once from [com.dimbacast.dimbacast.DimbaCastApp]. */
object App {
    lateinit var app: Application
        private set

    /** Long-lived scope for services that outlive a single screen. */
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    /** The camera / encoder / control-socket bridge. */
    val bridge: NativeBridge by lazy { NativeBridge(app) }

    fun init(application: Application) {
        app = application
        AppToast.init(application)
    }
}
