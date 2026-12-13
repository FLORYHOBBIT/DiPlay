package com.shilapi.xcertplay

import android.media.AudioManager
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [27], manifest = Config.NONE)
class AionNavigationVolumeProviderTest {
    private class Driver : AionNavigationVolumeDriver {
        var volume = 3
        var max = 10
        val reads = mutableListOf<Int>()
        val adjustments = mutableListOf<Triple<Int, Int, Int>>()
        val sets = mutableListOf<Triple<Int, Int, Int>>()
        override fun maximum(stream: Int): Int { reads += stream; return max }
        override fun current(stream: Int): Int { reads += stream; return volume }
        override fun adjust(stream: Int, direction: Int, flags: Int) {
            adjustments += Triple(stream, direction, flags)
            volume = (volume + direction).coerceIn(0, max)
        }
        override fun set(stream: Int, volume: Int, flags: Int) {
            sets += Triple(stream, volume, flags); this.volume = volume
        }
    }

    @Test fun volumeKeysOnlyAdjustVerifiedNavigationStreamAndRefreshNativeVolume() {
        val driver = Driver()
        val provider = AionNavigationVolumeProvider.create(driver) { it() }!!
        assertEquals(10, provider.maxVolume)
        assertEquals(3, provider.currentVolume)
        provider.onAdjustVolume(AudioManager.ADJUST_RAISE)
        assertEquals(listOf(Triple(11, AudioManager.ADJUST_RAISE, AudioManager.FLAG_SHOW_UI)), driver.adjustments)
        assertEquals(4, provider.currentVolume)
        assertTrue(driver.reads.all { it == 11 })
        assertTrue(driver.sets.isEmpty())
    }

    @Test fun absoluteVolumeUsesNativeMaximumAndClampsToItsAvailableRange() {
        val driver = Driver()
        val provider = AionNavigationVolumeProvider.create(driver) { it() }!!
        provider.onSetVolumeTo(50)
        assertEquals(10, provider.currentVolume)
        provider.onSetVolumeTo(-1)
        assertEquals(0, provider.currentVolume)
        assertEquals(listOf(Triple(11, 10, AudioManager.FLAG_SHOW_UI), Triple(11, 0, AudioManager.FLAG_SHOW_UI)), driver.sets)
        assertTrue(driver.adjustments.isEmpty())
    }

    @Test fun aRouteThatHasEndedCannotAdjustVolumeThroughItsRetainedProvider() {
        val driver = Driver()
        var current = true
        val provider = AionNavigationVolumeProvider.create(driver) { if (current) it() }!!
        current = false
        provider.onAdjustVolume(AudioManager.ADJUST_RAISE)
        provider.onSetVolumeTo(8)
        assertTrue(driver.adjustments.isEmpty())
        assertTrue(driver.sets.isEmpty())
        assertEquals(3, driver.volume)
    }

    @Test fun unsupportedNativeVolumeRangeDoesNotGuessAnotherStream() {
        val driver = Driver().apply { max = 0 }
        assertNull(AionNavigationVolumeProvider.create(driver) { it() })
        assertEquals(listOf(11), driver.reads)
        assertTrue(driver.adjustments.isEmpty())
        assertTrue(driver.sets.isEmpty())
    }
}
