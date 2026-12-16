package com.dimbacast.dimbacast

import android.app.Application
import com.dimbacast.dimbacast.core.App

class DimbaCastApp : Application() {
    override fun onCreate() {
        super.onCreate()
        App.init(this)
    }
}
