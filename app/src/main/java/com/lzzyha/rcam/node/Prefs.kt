package com.lzzyha.rcam.node

import android.content.Context
import android.content.SharedPreferences
import com.lzzyha.rcam.core.KeyValueStore
import com.lzzyha.rcam.core.NodeSettings

class Prefs(context: Context) : KeyValueStore {
    private val sp: SharedPreferences = context.applicationContext.getSharedPreferences("rcam_a", Context.MODE_PRIVATE)

    override fun getString(key: String): String? = sp.getString(key, null)

    override fun putString(key: String, value: String?) {
        sp.edit().apply {
            if (value == null) remove(key) else putString(key, value)
        }.apply()
    }

    fun loadSettings(): NodeSettings = NodeSettings(
        photoQuality = sp.getInt("settings.photoQuality", 92),
        videoQuality = sp.getString("settings.videoQuality", "FHD") ?: "FHD",
        previewFps = sp.getInt("settings.previewFps", 10),
        previewWidth = sp.getInt("settings.previewWidth", 960),
        recordAudio = sp.getBoolean("settings.recordAudio", false),
        videoFps = sp.getInt("settings.videoFps", 30),
        stabilization = sp.getBoolean("settings.stabilization", true),
        whiteBalance = sp.getString("settings.whiteBalance", "AUTO") ?: "AUTO",
        intervalSec = sp.getInt("settings.intervalSec", 0),
        loopSec = sp.getInt("settings.loopSec", 0),
        loopMaxMb = sp.getInt("settings.loopMaxMb", 2048),
        prerecOn = sp.getBoolean("settings.prerecOn", false),
        prerecSec = sp.getInt("settings.prerecSec", 10),
    ).sanitized()

    fun saveSettings(settings: NodeSettings) {
        sp.edit()
            .putInt("settings.photoQuality", settings.photoQuality)
            .putString("settings.videoQuality", settings.videoQuality)
            .putInt("settings.previewFps", settings.previewFps)
            .putInt("settings.previewWidth", settings.previewWidth)
            .putBoolean("settings.recordAudio", settings.recordAudio)
            .putInt("settings.videoFps", settings.videoFps)
            .putBoolean("settings.stabilization", settings.stabilization)
            .putString("settings.whiteBalance", settings.whiteBalance)
            .putInt("settings.intervalSec", settings.intervalSec)
            .putInt("settings.loopSec", settings.loopSec)
            .putInt("settings.loopMaxMb", settings.loopMaxMb)
            .putBoolean("settings.prerecOn", settings.prerecOn)
            .putInt("settings.prerecSec", settings.prerecSec)
            .apply()
    }

    fun gridOn(): Boolean = sp.getBoolean("ui.grid", false)
    fun setGridOn(on: Boolean) { sp.edit().putBoolean("ui.grid", on).apply() }

    fun levelOn(): Boolean = sp.getBoolean("ui.level", false)
    fun setLevelOn(on: Boolean) { sp.edit().putBoolean("ui.level", on).apply() }

    /** Whether the user left time-lapse running; only then may onResume re-arm it.
     *  intervalSec alone is a settings value (>0 always) and must not auto-start. */
    fun intervalWasOn(): Boolean = sp.getBoolean("ui.intervalOn", false)
    fun setIntervalWasOn(on: Boolean) { sp.edit().putBoolean("ui.intervalOn", on).apply() }

    /** Action-cam kiosk: app is the default HOME; boot lands in the viewfinder. */
    fun kioskOn(): Boolean = sp.getBoolean("ui.kiosk", false)
    fun setKioskOn(on: Boolean) { sp.edit().putBoolean("ui.kiosk", on).apply() }

    fun serverPort(): Int = sp.getInt("settings.port", 8765)

    fun autoHotspot(): Boolean = sp.getBoolean("settings.autoHotspot", true)

    fun setAutoHotspot(enabled: Boolean) {
        sp.edit().putBoolean("settings.autoHotspot", enabled).apply()
    }

    fun bootStart(): Boolean = sp.getBoolean("settings.bootStart", true)

    fun setBootStart(enabled: Boolean) {
        sp.edit().putBoolean("settings.bootStart", enabled).apply()
    }

    fun askedBattery(): Boolean = sp.getBoolean("settings.askedBattery", false)

    fun markAskedBattery() {
        sp.edit().putBoolean("settings.askedBattery", true).apply()
    }
}