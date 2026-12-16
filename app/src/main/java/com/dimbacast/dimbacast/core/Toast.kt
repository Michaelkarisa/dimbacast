package com.dimbacast.dimbacast.core

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.widget.Toast

/** One place for transient messages that must work without a Compose context. */
object AppToast {
    private var appContext: Context? = null
    private val main = Handler(Looper.getMainLooper())

    fun init(context: Context) { appContext = context.applicationContext }

    fun show(message: String) {
        val ctx = appContext ?: return
        main.post { Toast.makeText(ctx, message, Toast.LENGTH_SHORT).show() }
    }
}
