package com.shilapi.xcertplay.media

import android.media.AudioAttributes
import android.media.AudioManager
import android.media.AudioTrack
import com.shilapi.xcertplay.airplay.AudioCodecKind
import com.shilapi.xcertplay.airplay.AudioFormat
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.annotation.RealObject

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [27], manifest = Config.NONE, shadows = [VehicleAudioRendererTest.TrackState::class])
class VehicleAudioRendererTest {
    private val type = Class.forName("com.shilapi.xcertplay.media.AudioRenderer")
    private val renderers = mutableListOf<Any>()
    private val tracks = mutableListOf<AudioTrack>()
    private fun renderer(audioType: String, vehicle: Boolean = true): Any = type.declaredConstructors.single { it.parameterCount == 14 }
        .apply { isAccessible = true }.newInstance(
            AudioFormat(AudioCodecKind.LPCM, 48_000, 2, 96, audioType),
            false, false, 0, 0, AudioFocusCoordinator(null, false, false),
            0, 1000, false, { _: String -> }, 0L, false, null, false,
        ).also { renderers += it; if (vehicle) call(it, "enableVehiclePriority") }
    private fun set(renderer: Any, field: String, value: Any) =
        type.getDeclaredField(field).apply { isAccessible = true }.set(renderer, value)
    private fun call(renderer: Any, name: String, vararg arguments: Any): Any? =
        type.declaredMethods.single { it.name == name && it.parameterCount == arguments.size }
            .apply { isAccessible = true }.invoke(renderer, *arguments)
    private fun track(): AudioTrack = AudioTrack.Builder()
        .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).build())
        .setAudioFormat(android.media.AudioFormat.Builder().setSampleRate(48_000)
            .setEncoding(android.media.AudioFormat.ENCODING_PCM_16BIT)
            .setChannelMask(android.media.AudioFormat.CHANNEL_OUT_STEREO).build())
        .setBufferSizeInBytes(4096).build().also { tracks += it; stats(it).playState = AudioTrack.PLAYSTATE_PLAYING }
    private fun stats(track: AudioTrack) = TrackState.stats.getOrPut(track) { TrackStats() }

    @After fun cleanup() {
        renderers.forEach { call(it, "close") }
        tracks.forEach(AudioTrack::release)
        TrackState.stats.clear()
    }

    @Test fun callReallyPausesAndResumesExistingMusicWithoutFlushingItsBufferedPosition() {
        val renderer = renderer("media"); val track = track()
        set(renderer, "track", track); set(renderer, "playbackStarted", true)
        call(renderer, "setVehiclePriorityState", VehicleAudioPriority.State(true, 0f))
        assertEquals(true, call(renderer, "syncCallPause"))
        assertEquals(listOf(0f), stats(track).gains)
        assertEquals(1, stats(track).pauses); assertEquals(0, stats(track).flushes)
        call(renderer, "setVehiclePriorityState", VehicleAudioPriority.State(false, 1f))
        assertEquals(false, call(renderer, "syncCallPause"))
        assertEquals(1, stats(track).plays)
    }

    @Test fun obsoleteGuidanceIsFlushedAndWaitsForFreshPacketsInsteadOfReplayingAfterACall() {
        val renderer = renderer("default"); val track = track()
        set(renderer, "track", track); set(renderer, "playbackStarted", true)
        set(renderer, "prebufferBytes", 4096)
        call(renderer, "setVehiclePriorityState", VehicleAudioPriority.State(true, 0f))
        call(renderer, "syncCallPause")
        assertEquals(1, stats(track).pauses); assertEquals(1, stats(track).flushes)
        assertEquals(0, type.getDeclaredField("prebufferBytes").apply { isAccessible = true }.get(renderer))
        call(renderer, "setVehiclePriorityState", VehicleAudioPriority.State(false, 1f))
        call(renderer, "syncCallPause")
        assertEquals(0, stats(track).plays)
    }

    @Test fun aTrackThatWasNotPlayingIsNotForcedToPlayAtCallEnd() {
        val renderer = renderer("media"); val track = track()
        set(renderer, "track", track)
        call(renderer, "setVehiclePriorityState", VehicleAudioPriority.State(true, 0f))
        call(renderer, "syncCallPause")
        call(renderer, "setVehiclePriorityState", VehicleAudioPriority.State(false, 1f))
        call(renderer, "syncCallPause")
        assertEquals(0, stats(track).plays)
    }

    @Test fun focusGainCannotUnmuteACallAndDuckingIsNotMultipliedTwice() {
        val renderer = renderer("media"); val track = track()
        set(renderer, "track", track)
        call(renderer, "updateFocusGain", 0.2f)
        call(renderer, "setVehiclePriorityState", VehicleAudioPriority.State(false, 0.2f))
        assertEquals(listOf(0.2f), stats(track).gains)
        call(renderer, "setVehiclePriorityState", VehicleAudioPriority.State(true, 0f))
        call(renderer, "updateFocusGain", 1f)
        assertEquals(listOf(0.2f, 0f), stats(track).gains)
        call(renderer, "setVehiclePriorityState", VehicleAudioPriority.State(false, 1f))
        assertEquals(listOf(0.2f, 0f, 1f), stats(track).gains)
    }

    @Test fun aionCallPcmIsAttenuatedBeforeNativePlaybackWhileMusicAndGuidanceAreUnchanged() {
        for (audioType in listOf("telephony", "media", "default")) {
            val renderer = renderer(audioType); val track = track()
            set(renderer, "track", track); set(renderer, "playbackStarted", true); set(renderer, "fadeApplied", true)
            val pcm = byteArrayOf(-1, 127, 0, -128) // +32767, -32768.
            call(renderer, "writePcm", pcm, 0, pcm.size)
            val written = stats(track).written.single()
            fun sample(index: Int) = (written[index].toInt() and 0xff) or (written[index + 1].toInt() shl 8)
            if (audioType == "telephony") {
                assertTrue(sample(0) in 6500..6600); assertTrue(sample(2) in -6600..-6500)
            } else {
                assertArrayEquals(byteArrayOf(-1, 127, 0, -128), written)
            }
        }
    }

    @Test fun starvedAionCallAndNavigationRebuildTheirReserveWithoutFlushingOrRepeatingPcm() {
        for (audioType in listOf("telephony", "default")) {
            val renderer = renderer(audioType); val track = track()
            set(renderer, "track", track); set(renderer, "playbackStarted", true)
            set(renderer, "startThresholdBytes", 4096); set(renderer, "fadeApplied", true)
            val progress = type.getDeclaredField("bufferProgress").apply { isAccessible = true }
                .get(renderer) as AudioBufferProgress
            progress.written(2000)
            stats(track).head = 100; stats(track).underruns = 1 // 1600 bytes retained.
            call(renderer, "maintainPlaybackBuffer")
            assertEquals(1, stats(track).pauses); assertEquals(0, stats(track).flushes)
            call(renderer, "writePcm", ByteArray(2496), 0, 2496)
            assertEquals(1, stats(track).plays)
            assertEquals(2496, stats(track).written.sumOf { it.size })
        }
    }

    @Test fun onlyAionGuidanceReportsRemainingFramesAndFlushClearsTheTail() {
        for (vehicle in listOf(true, false)) {
            val renderer = renderer("default", vehicle)
            val track = track()
            set(renderer, "track", track)
            set(renderer, "mappedChannel", AudioChannel.NAVIGATION)
            set(renderer, "playbackStarted", true)
            val progress = type.getDeclaredField("bufferProgress").apply { isAccessible = true }
                .get(renderer) as AudioBufferProgress
            progress.written(48_000 * 4)
            stats(track).head = 24_000
            call(renderer, "reportNavigationPlayback", track)
            val remaining = call(renderer, "pendingNavigationMillis") as Long
            if (vehicle) {
                assertTrue(remaining in 1L..500L)
                call(renderer, "setVehiclePriorityState", VehicleAudioPriority.State(true, 0f))
                call(renderer, "syncCallPause")
                assertEquals(0L, call(renderer, "pendingNavigationMillis"))
            } else assertEquals(0L, remaining)
        }
    }

    @Test fun nonAionGuidanceKeepsItsExistingLowLatencyBufferPolicy() {
        val renderer = renderer("default", vehicle = false); val track = track()
        set(renderer, "track", track); set(renderer, "playbackStarted", true)
        set(renderer, "startThresholdBytes", 4096); stats(track).underruns = 1
        call(renderer, "maintainPlaybackBuffer")
        assertEquals(0, stats(track).pauses)
    }

    data class TrackStats(var playState: Int = AudioTrack.PLAYSTATE_STOPPED,
        var head: Int = 0, var underruns: Int = 0,
        var pauses: Int = 0, var plays: Int = 0, var flushes: Int = 0, val gains: MutableList<Float> = mutableListOf(),
        val written: MutableList<ByteArray> = mutableListOf())

    @Implements(AudioTrack::class)
    class TrackState {
        @RealObject private lateinit var track: AudioTrack
        private fun value() = stats.getOrPut(track) { TrackStats() }
        @Implementation fun getPlayState() = value().playState
        @Implementation fun getPlaybackHeadPosition() = value().head
        @Implementation fun getUnderrunCount() = value().underruns
        @Implementation fun pause() { value().pauses++; value().playState = AudioTrack.PLAYSTATE_PAUSED }
        @Implementation fun play() { value().plays++; value().playState = AudioTrack.PLAYSTATE_PLAYING }
        @Implementation fun flush() { value().flushes++ }
        @Implementation fun write(data: ByteArray, offset: Int, size: Int, mode: Int): Int {
            value().written += data.copyOfRange(offset, offset + size); return size
        }
        @Implementation fun setStereoVolume(left: Float, right: Float): Int {
            check(left == right); value().gains += left; return AudioTrack.SUCCESS
        }
        companion object { val stats = mutableMapOf<AudioTrack, TrackStats>() }
    }
}
