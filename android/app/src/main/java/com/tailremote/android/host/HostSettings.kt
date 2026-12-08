package com.tailremote.android.host

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import android.provider.Settings
import com.tailremote.android.net.DirectNetwork

/** Persisted host preferences: listener port, passcode, stream resolution cap, and cursor. */
class HostSettings(context: Context) {
    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences("host", Context.MODE_PRIVATE)

    var port: Int
        get() = prefs.getInt("port", DirectNetwork.DEFAULT_PORT).takeIf(DirectNetwork::isValidPort)
            ?: DirectNetwork.DEFAULT_PORT
        set(value) = prefs.edit().putInt("port", value).apply()

    /** Passcode viewers present once (as ?token= or in the sign-in form) to get a session cookie. */
    val token: String
        @Synchronized get() {
            prefs.getString("token", null)?.takeIf { it.isNotEmpty() }?.let { return it }
            return rotateToken()
        }

    @Synchronized
    fun rotateToken(): String {
        val next = DirectNetwork.generateToken()
        prefs.edit().putString("token", next).apply()
        return next
    }

    /**
     * Calls [onChange] (on the main thread) whenever the passcode is replaced. Keep the returned
     * handle and pass it to [stopObserving]; the preferences only hold it weakly.
     */
    fun observeToken(onChange: () -> Unit): SharedPreferences.OnSharedPreferenceChangeListener {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key -> if (key == "token") onChange() }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        return listener
    }

    fun stopObserving(listener: SharedPreferences.OnSharedPreferenceChangeListener) =
        prefs.unregisterOnSharedPreferenceChangeListener(listener)

    /** Longest side of the encoded stream in pixels; the screen is scaled down to fit. */
    var maxLongSide: Int
        get() = prefs.getInt("maxLongSide", 1920).coerceIn(640, 4096)
        set(value) = prefs.edit().putInt("maxLongSide", value).apply()

    /** Draw an arrow on the device where the viewer's mouse is. */
    var showCursor: Boolean
        get() = prefs.getBoolean("showCursor", true)
        set(value) = prefs.edit().putBoolean("showCursor", value).apply()

    val deviceName: String
        get() {
            val name = try {
                Settings.Global.getString(appContext.contentResolver, Settings.Global.DEVICE_NAME)
            } catch (_: Exception) {
                null
            }
            return name?.takeIf { it.isNotBlank() } ?: "${Build.MANUFACTURER} ${Build.MODEL}".trim()
        }
}
