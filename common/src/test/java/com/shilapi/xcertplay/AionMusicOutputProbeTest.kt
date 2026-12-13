package com.shilapi.xcertplay

import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class AionMusicOutputProbeTest {
    private class FakeTrack(
        override val initialized: Boolean = true,
        private val rate: Int = 44_100,
        override val channels: Int = 2,
        private val readFailure: Boolean = false,
        private val releaseFailure: Boolean = false,
    ) : AionMusicOutputProbe.Track {
        var released = 0
        override val sampleRate: Int get() {
            if (readFailure) throw IllegalStateException("private detail")
            return rate
        }
        override fun release() {
            released++
            if (releaseFailure) throw IllegalArgumentException("private cleanup detail")
        }
    }

    @Test fun initializedDefaultTrackDeterminesMusicRateAndIsReleased() {
        for (stream in listOf(0, 14)) for (rate in listOf(44_100, 48_000)) {
            val track = FakeTrack(rate = rate)
            val requested = mutableListOf<Int>()
            val result = AionMusicOutputProbe.read(stream, true) { requested += it; track }
            assertEquals(listOf(stream), requested)
            assertTrue(result.verified)
            assertEquals(listOf(rate), result.sampleRates)
            assertEquals(1, track.released)
        }
    }

    @Test fun uninitializedTrackCannotTurnAReported44100IntoAnOffer() {
        val track = FakeTrack(initialized = false)
        val result = AionMusicOutputProbe.read(14, true) { track }
        assertFalse(result.verified)
        assertNull(result.sampleRate)
        assertEquals(listOf(48_000), result.sampleRates)
        assertEquals(1, track.released)
    }

    @Test fun unsupportedRateOrChannelsKeepTheOriginalOffer() {
        for (track in listOf(FakeTrack(rate = 0), FakeTrack(rate = 96_000), FakeTrack(channels = 8))) {
            val result = AionMusicOutputProbe.read(0, true) { track }
            assertFalse(result.verified)
            assertEquals(listOf(48_000), result.sampleRates)
            assertEquals(1, track.released)
        }
    }

    @Test fun readFailureStillReleasesTheTrackAndDoesNotLeakErrorText() {
        val track = FakeTrack(readFailure = true)
        val result = AionMusicOutputProbe.read(0, true) { track }
        assertEquals(1, track.released)
        assertFalse(result.verified)
        assertEquals(listOf(48_000), result.sampleRates)
        assertFalse(result.summary().contains("private detail"))
    }

    @Test fun creationFailureAndCleanupFailureNeverSelect44100() {
        val failedCreation = AionMusicOutputProbe.read(14, true) { throw IllegalArgumentException("rejected") }
        assertFalse(failedCreation.verified)
        assertEquals(listOf(48_000), failedCreation.sampleRates)
        val track = FakeTrack(releaseFailure = true)
        val failedCleanup = AionMusicOutputProbe.read(14, true) { track }
        assertEquals(1, track.released)
        assertFalse(failedCleanup.verified)
        assertEquals(listOf(48_000), failedCleanup.sampleRates)
        assertFalse(failedCleanup.summary().contains("private cleanup detail"))
    }

    @Test fun carBluetoothAudioSkipsProbeAndDoesNotClaimAnOffer() {
        val result = AionMusicOutputProbe.read(14, false) { error("Must not open a track") }
        assertFalse(result.verified)
        assertTrue(result.summary().contains("carPlayAudio=not-offered"))
        assertFalse(result.summary().contains("offered=48000"))
    }

    @Test fun timeoutDoesNotBlockStartupOrQueueMoreTracksAndCleanupStillRuns() {
        val entered = CountDownLatch(1)
        val unblock = CountDownLatch(1)
        val released = CountDownLatch(1)
        val track = object : AionMusicOutputProbe.Track {
            override val initialized = true
            override val channels = 2
            override val sampleRate: Int get() {
                entered.countDown()
                check(unblock.await(5, TimeUnit.SECONDS))
                return 44_100
            }
            override fun release() { released.countDown() }
        }
        try {
            val result = AionMusicOutputProbe.readBounded(0, true, timeoutMillis = 30) { track }
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            assertEquals("probe-timeout", result.failure)
            assertEquals(listOf(48_000), result.sampleRates)
            val busy = AionMusicOutputProbe.readBounded(0, true) { error("Must not queue another probe") }
            assertEquals("probe-busy", busy.failure)
        } finally {
            unblock.countDown()
            assertTrue(released.await(2, TimeUnit.SECONDS))
        }
    }
}
