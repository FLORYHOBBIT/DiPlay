package com.shilapi.xcertplay.media

import org.junit.Assert.*
import org.junit.Test

class MicrophonePcmDownmixTest {
    private fun pcm(vararg values: Int): ByteArray = ByteArray(values.size * 2).also { bytes ->
        values.forEachIndexed { i, sample -> bytes[i * 2] = sample.toByte(); bytes[i * 2 + 1] = (sample shr 8).toByte() }
    }
    private fun sample(bytes: ByteArray, index: Int) =
        (bytes[index * 2].toInt() and 0xff) or (bytes[index * 2 + 1].toInt() shl 8)

    @Test fun fiveSecondsOfEightChannelCaptureProducesFiveSecondsOfMonoNotForty() {
        val converter = MicrophonePcmDownmix(8)
        val input = ByteArray(48_000 * 5 * 8 * 2)
        val output = ByteArray(input.size)
        val converted = converter.convert(input, input.size, output)
        assertEquals(48_000 * 5 * 2, converted)
        assertEquals(250, converted / (960 * 2)) // 20 ms, 50 RTP frames/sec.
    }

    @Test fun interruptedReadsPreserveWholeInterleavedFramesAndSamplePolarity() {
        val converter = MicrophonePcmDownmix(8)
        val input = pcm(800, 1600, 2400, 3200, -800, -1600, -2400, -3200,
            -32768, -32768, -32768, -32768, -32768, -32768, -32768, -32768)
        val result = mutableListOf<Byte>()
        var at = 0
        for (size in listOf(1, 2, 7, 5, 3, 14)) {
            val output = ByteArray(32)
            val chunk = input.copyOfRange(at, at + size)
            val n = converter.convert(chunk, chunk.size, output)
            result.addAll(output.take(n)); at += size
        }
        assertArrayEquals(pcm(0, -32768), result.toByteArray())
    }

    @Test fun averagingDoesNotClipFullScaleOrAccumulateStaleReadBytes() {
        val converter = MicrophonePcmDownmix(8)
        val input = pcm(*IntArray(16) { 32767 })
        val output = ByteArray(32)
        assertEquals(2, converter.convert(input, 16, output))
        assertEquals(32767, sample(output, 0))
        assertEquals(0, converter.convert(input, 0, output))
    }

    @Test fun restartingDiscardsAnIncompleteOldFrameAndLevelsResetWithoutAudioRetention() {
        val converter = MicrophonePcmDownmix(2)
        val output = ByteArray(32)
        converter.convert(pcm(32767), 2, output)
        converter.discardPartial()
        assertEquals(2, converter.convert(pcm(1000, -500), 4, output))
        assertEquals(250, sample(output, 0))
        assertTrue(converter.levelsAndReset().contains("frames=1 peakDbfs=[-30,-36]"))
        assertEquals("frames=0 peakDbfs=[silent,silent] rmsDbfs=[silent,silent]", converter.levelsAndReset())
    }

    @Test fun matchingMonoRemainsBitExact() {
        val converter = MicrophonePcmDownmix(1)
        val input = pcm(-32768, -1, 0, 1, 32767)
        val output = ByteArray(input.size)
        assertEquals(input.size, converter.convert(input, input.size, output))
        assertArrayEquals(input, output)
    }

    @Test fun verifiedSpeechChannelExcludesTheConstantLaneWithoutDividingSpeechByEight() {
        val converter = MicrophonePcmDownmix(8, selectedChannel = 0)
        val input = pcm(12000, 2081, 0, 0, 0, 0, 0, 0,
            -12000, 2081, 0, 0, 0, 0, 0, 0)
        val output = ByteArray(4)
        assertEquals(4, converter.convert(input, input.size, output))
        assertArrayEquals(pcm(12000, -12000), output)
    }
}
