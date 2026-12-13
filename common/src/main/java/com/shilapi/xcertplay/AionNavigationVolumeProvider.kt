package com.shilapi.xcertplay

import android.media.AudioManager
import android.media.VolumeProvider
import android.util.Log

internal interface AionNavigationVolumeDriver {
    fun maximum(stream: Int): Int
    fun current(stream: Int): Int
    fun adjust(stream: Int, direction: Int, flags: Int)
    fun set(stream: Int, volume: Int, flags: Int)
}

internal class NativeAionNavigationVolumeDriver(private val manager: AudioManager) : AionNavigationVolumeDriver {
    override fun maximum(stream: Int) = manager.getStreamMaxVolume(stream)
    override fun current(stream: Int) = manager.getStreamVolume(stream)
    override fun adjust(stream: Int, direction: Int, flags: Int) = manager.adjustStreamVolume(stream, direction, flags)
    override fun set(stream: Int, volume: Int, flags: Int) = manager.setStreamVolume(stream, volume, flags)
}

/** This ROM routes navigation playback to 11 but maps navigation MediaSession attributes back to music. */
internal class AionNavigationVolumeProvider private constructor(
    maximum: Int,
    current: Int,
    private val driver: AionNavigationVolumeDriver,
    private val dispatchIfCurrent: (() -> Unit) -> Unit,
) : VolumeProvider(VOLUME_CONTROL_ABSOLUTE, maximum, current) {
    override fun onAdjustVolume(direction: Int) = dispatchIfCurrent {
        runCatching {
            driver.adjust(STREAM_NAVIGATION, direction, AudioManager.FLAG_SHOW_UI)
            refresh()
        }.onFailure { Log.w(TAG, "AION navigation volume adjustment failed", it) }
        Unit
    }

    override fun onSetVolumeTo(volume: Int) = dispatchIfCurrent {
        runCatching {
            driver.set(STREAM_NAVIGATION, volume.coerceIn(0, maxVolume), AudioManager.FLAG_SHOW_UI)
            refresh()
        }.onFailure { Log.w(TAG, "AION navigation volume update failed", it) }
        Unit
    }

    fun refresh() {
        runCatching { setCurrentVolume(driver.current(STREAM_NAVIGATION).coerceIn(0, maxVolume)) }
            .onFailure { Log.w(TAG, "AION navigation volume read failed", it) }
    }

    companion object {
        // Verified on this firmware in AudioService/AudioFlinger and through the native volume API.
        const val STREAM_NAVIGATION = 11
        private const val TAG = "DiPlay-MediaKeys"

        fun create(driver: AionNavigationVolumeDriver,
            dispatchIfCurrent: (() -> Unit) -> Unit): AionNavigationVolumeProvider? = runCatching {
            val maximum = driver.maximum(STREAM_NAVIGATION)
            require(maximum > 0) { "Navigation stream unavailable" }
            AionNavigationVolumeProvider(maximum, driver.current(STREAM_NAVIGATION).coerceIn(0, maximum),
                driver, dispatchIfCurrent)
        }.onFailure { Log.w(TAG, "AION navigation volume unavailable", it) }.getOrNull()
    }
}
