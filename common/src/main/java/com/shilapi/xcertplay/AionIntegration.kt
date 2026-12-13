package com.shilapi.xcertplay

import android.content.Context
import android.content.Intent
import android.os.Build
import com.shilapi.xcertplay.host.R
import com.shilapi.xcertplay.orchestration.WirelessHotspotMode
import com.shilapi.xcertplay.network.CarHotspotSettings
import com.shilapi.xcertplay.network.CarHotspotTethering

/** The mobile AION edition opts in explicitly; shared/sample builds keep their original behaviour. */
object AionIntegration {
    @JvmStatic fun carPlayReady(): Boolean = CarPlayBackgroundSession.active && CarPlayBackgroundSession.hasSession()
    @JvmStatic fun enabled(context: Context): Boolean = context.resources.getBoolean(R.bool.aion_edition)

    @JvmStatic fun supported(): Boolean = com.shilapi.xcertplay.aion.AionDevicePolicy.target(
        Build.VERSION.SDK_INT, Build.MODEL, Build.DISPLAY)

    @JvmStatic fun savePhone(context: Context, address: String, name: String) {
        DiPlayPreferences.savePhone(context, address, name)
        DiPlayPreferences.saveConnectOnPhoneBluetooth(context, true)
    }

    fun phoneSaved(context: Context, address: String, name: String) {
        if (!enabled(context)) return
        val prefs = context.getSharedPreferences("bluetooth-phone-only", Context.MODE_PRIVATE)
        val edit = prefs.edit().putString("address", address).putString("name", name)
        if (prefs.getString("address", null) != address) edit.remove("direct_start_elapsed")
        edit.apply()
    }

    @JvmStatic fun setMapEnabled(context: Context, enabled: Boolean) {
        AirPlayPersistence.saveClusterMapEnabled(context, enabled)
        context.getSharedPreferences("aion-edition", Context.MODE_PRIVATE).edit()
            .putBoolean("reconnect_needed", true).apply()
    }

    fun consumeReconnectNeeded(context: Context): Boolean {
        val prefs = context.getSharedPreferences("aion-edition", Context.MODE_PRIVATE)
        if (!prefs.getBoolean("reconnect_needed", false)) return false
        prefs.edit().putBoolean("reconnect_needed", false).apply()
        return true
    }

    @JvmStatic fun startCarPlay(context: Context, address: String): Boolean {
        if (!enabled(context) || !supported() || CarPlayBackgroundSession.hasSession() || CarPlayScreen.current() != null) return false
        if (!address.equals(DiPlayPreferences.phoneAddress(context), ignoreCase = true)) return false
        AirPlayPersistence.saveWirelessEnabled(context, true)
        val attempt = com.shilapi.xcertplay.aion.AionStartupTrace.begin(context)
        return runCatching {
            context.startActivity(CarPlayScreen.intent(context).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            })
            prepareHotspot(context.applicationContext, address)
        }.onFailure {
            com.shilapi.xcertplay.aion.AionStartupTrace.cancel(attempt)
            android.util.Log.w("AionBluetoothStart", "Direct CarPlay start failed", it)
        }.isSuccess
    }

    // Overlap host creation with hotspot startup. The controller checks readiness again
    // through the same serialized tethering API before advertising the CarPlay service.
    private fun prepareHotspot(app: Context, address: String) {
        if (!CarHotspotSettings.shouldEnable(app, true, AirPlayPersistence.loadWirelessHotspotMode(app))) return
        Thread({
            runCatching {
                CarHotspotTethering.enable(app, isCancelled = {
                    !CarHotspotSettings.enabled(app) || !address.equals(DiPlayPreferences.phoneAddress(app), true)
                }, timeoutMillis = 4_000L, log = {})
            }.onSuccess { android.util.Log.i("AionStartup", "hotspot preparation=$it") }
                .onFailure { android.util.Log.w("AionStartup", "hotspot preparation failed: ${it.javaClass.simpleName}") }
        }, "aion-hotspot").apply { isDaemon = true; start() }
    }

    /** Only a new edition install gets defaults. Subsequent launches preserve the driver's choices. */
    fun initialize(context: Context) {
        if (!enabled(context)) return
        com.shilapi.xcertplay.setup.SetupGuide.markSeen(context)
        val prefs = context.getSharedPreferences("aion-edition", Context.MODE_PRIVATE)
        // This AION update restores the requested automatic car-hotspot startup once.
        if (supported() && !prefs.getBoolean("hotspot_auto_restored_20261107", false)) {
            com.shilapi.xcertplay.network.CarHotspotSettings.setEnabled(context, true)
            prefs.edit().putBoolean("hotspot_auto_restored_20261107", true).apply()
        }
        // Previous AION builds always enabled call AEC, bypassing the generic preference.
        // Seed the new control once so the upgrade preserves that working default, then
        // leave subsequent on/off choices alone.
        if (!prefs.getBoolean("call_echo_control_default_20261115", false)) {
            AirPlayPersistence.saveCallEchoCancellation(context, true)
            prefs.edit().putBoolean("call_echo_control_default_20261115", true).apply()
        }
        if (prefs.getBoolean("initialized", false)) return
        AirPlayPersistence.saveWirelessHotspotMode(context, WirelessHotspotMode.MANUAL)
        AirPlayPersistence.saveWifiDirectScanPause(context, false)
        prefs.edit().putBoolean("initialized", true).apply()
    }

    internal fun categories(context: Context) = SettingsCategory.entries.filter {
        !enabled(context) || it !in setOf(SettingsCategory.LANGUAGE, SettingsCategory.ADVANCED)
    }

    internal fun section(context: Context, section: SettingsSection): Boolean = !enabled(context) || section in setOf(
        SettingsSection.CONNECTION_SETUP, SettingsSection.AUTOMATIC_CONNECTION,
        SettingsSection.USB_CONNECTION, SettingsSection.DISPLAY_AND_PERFORMANCE,
        SettingsSection.AUDIO_ROUTING, SettingsSection.LOCATION,
        SettingsSection.CARPLAY_CONTROLS, SettingsSection.CAR_BUTTON,
        SettingsSection.DIAGNOSTICS, SettingsSection.PERMISSIONS_AND_HELP,
        SettingsSection.AION_BLUETOOTH, SettingsSection.AION_MUSIC, SettingsSection.AION_MAP,
    )
}
