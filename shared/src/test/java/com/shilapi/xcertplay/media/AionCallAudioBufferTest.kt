package com.shilapi.xcertplay.media

import org.junit.Assert.*
import org.junit.Test

class AionCallAudioBufferTest {
    @Test fun measuredAionMonoOutputGetsTwoHundredMillisecondsWithoutShrinkingItsNativeCapacity() {
        val plan = AionCallAudioBuffer.plan(48_000, 1, 8_944)
        assertEquals(19_200, plan.startBytes)
        assertEquals(35_776, plan.trackBufferBytes)
        assertTrue(plan.startBytes + 9_600 <= plan.trackBufferBytes)
    }

    @Test fun reserveUsesTheActualRateAndChannelCount() {
        val mono = AionCallAudioBuffer.plan(44_100, 1, 1_024)
        val stereo = AionCallAudioBuffer.plan(44_100, 2, 1_024)
        assertEquals(17_640, mono.startBytes)
        assertEquals(26_460, mono.trackBufferBytes)
        assertEquals(35_280, stereo.startBytes)
        assertEquals(52_920, stereo.trackBufferBytes)
        val narrowband = AionCallAudioBuffer.plan(8_000, 1, 1_280)
        assertEquals(4_096, narrowband.startBytes)
        assertEquals(16_384, narrowband.trackBufferBytes)
    }

    @Test fun aLargerDeviceMinimumStillWins() {
        val plan = AionCallAudioBuffer.plan(48_000, 1, 24_000)
        assertEquals(24_000, plan.startBytes)
        assertEquals(96_000, plan.trackBufferBytes)
    }

    @Test fun fractionalMillisecondBoundariesRoundToWholePcmFrames() {
        val plan = AionCallAudioBuffer.plan(44_101, 2, 1_024)
        assertEquals(35_284, plan.startBytes)
        assertEquals(52_928, plan.trackBufferBytes)
        assertEquals(0, plan.startBytes % 4)
        assertEquals(0, plan.trackBufferBytes % 4)
    }

    @Test fun actualSmallerAudioTrackKeepsItsPrebufferBelowTheBlockingWriteLimit() {
        val plan = AionCallAudioBuffer.plan(48_000, 1, 8_944)
        val actualCapacity = 12_000
        val chunk = 2_048
        val start = MediaAudioBuffer.startBytesFor(plan.startBytes, actualCapacity, chunk)
        assertEquals(actualCapacity - chunk, start)
        assertTrue(start >= chunk)
        assertTrue(start + chunk <= actualCapacity)
        assertEquals(plan.startBytes, MediaAudioBuffer.startBytesFor(plan.startBytes, plan.trackBufferBytes, chunk))
    }

    @Test fun invalidOrOverflowingInputsAreRejected() {
        for (args in listOf(
            intArrayOf(0, 1, 1_024), intArrayOf(-1, 1, 1_024),
            intArrayOf(48_000, 0, 1_024), intArrayOf(48_000, 3, 1_024),
            intArrayOf(48_000, 1, 0), intArrayOf(48_000, 1, -1),
            intArrayOf(48_000, 1, Int.MAX_VALUE), intArrayOf(Int.MAX_VALUE, 2, 1_024),
        )) {
            try {
                AionCallAudioBuffer.plan(args[0], args[1], args[2])
                fail("accepted invalid call buffer inputs")
            } catch (_: IllegalArgumentException) {
                // Expected: malformed format must not wrap a positive buffer into a negative Int.
            }
        }
    }
}
