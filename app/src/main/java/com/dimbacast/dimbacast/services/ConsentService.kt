package com.dimbacast.dimbacast.services

import android.content.Context
import android.content.Intent
import android.net.Uri
import com.dimbacast.dimbacast.core.App

object ConsentService {
    const val TERMS_URL = "https://dimbacast.com/terms"
    const val PRIVACY_URL = "https://dimbacast.com/privacy"

    /** Bump when the documents change materially so users accept again. */
    const val VERSION = 1
    private const val KEY = "consent_version"
    private const val PREFS = "dimbacast_prefs"

    private fun prefs() = App.app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun hasAccepted(): Boolean = prefs().getInt(KEY, 0) >= VERSION
    fun accept() { prefs().edit().putInt(KEY, VERSION).apply() }

    fun open(url: String): Boolean = try {
        App.app.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        true
    } catch (_: Exception) { false }
}
