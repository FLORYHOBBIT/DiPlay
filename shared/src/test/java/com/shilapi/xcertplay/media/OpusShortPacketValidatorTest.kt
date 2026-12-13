package com.shilapi.xcertplay.media

import org.concentus.OpusDecoder
import org.junit.Assert.*
import org.junit.Test

class OpusShortPacketValidatorTest {
    private fun packet(vararg bytes: Int) = ByteArray(bytes.size) { bytes[it].toByte() }

    @Test fun legalOneTwoAndThreeByteDtxPacketsAreAccepted() {
        val validator = OpusShortPacketValidator(48_000, 1)
        for (candidate in listOf(packet(0xf8), packet(0xf8, 0xff, 0xfe),
            packet(0xfa, 0x00), packet(0xfb, 0x01))) {
            assertTrue("valid ${candidate.size}-byte Opus packet", validator.accepts(candidate))
        }
    }

    @Test fun truncatedCodeThreePacketsAreRejectedWithoutPoisoningTheNextFrame() {
        val validator = OpusShortPacketValidator(48_000, 1)
        assertFalse(validator.accepts(packet(0xfb)))
        assertTrue(validator.accepts(packet(0xf8)))
        assertFalse(validator.accepts(packet(0xfb)))
        assertTrue(validator.accepts(packet(0xf8, 0xff, 0xfe)))
    }

    @Test fun emptyAndNormalLengthPacketsNeverEnterTheShortPacketDecoder() {
        var creations = 0
        val validator = OpusShortPacketValidator(48_000, 1) { rate, channels ->
            creations++; OpusDecoder(rate, channels)
        }
        assertFalse(validator.accepts(byteArrayOf()))
        assertFalse(validator.accepts(packet(0xf8, 0xff, 0xfe, 0)))
        assertEquals(0, creations)
    }

    @Test fun maximumLegalDurationFitsButOverlongPacketsAreRejected() {
        val validator = OpusShortPacketValidator(48_000, 1)
        assertTrue(validator.accepts(packet(0xfb, 0x06))) // Six 20 ms empty frames, 120 ms.
        assertFalse(validator.accepts(packet(0xfb, 0x07))) // 140 ms exceeds the Opus limit.
        assertTrue(validator.accepts(packet(0xf8)))
    }

    @Test fun validPacketsCanBeCheckedAtEverySupportedRateAndInStereo() {
        for (rate in listOf(8_000, 12_000, 16_000, 24_000, 48_000)) {
            for (channels in 1..2) {
                assertTrue("rate=$rate channels=$channels",
                    OpusShortPacketValidator(rate, channels).accepts(packet(0xf8)))
            }
        }
    }

    @Test fun codecAssertionsRejectOnePacketAndReplaceTheDecoder() {
        var creations = 0
        var scratch: ShortArray? = null
        val validator = OpusShortPacketValidator(48_000, 2) { rate, channels ->
            creations++
            if (creations != 1) OpusDecoder(rate, channels) else object : OpusDecoder(rate, channels) {
                override fun decode(input: ByteArray, inputOffset: Int, length: Int, pcm: ShortArray,
                    pcmOffset: Int, frameSize: Int, fec: Boolean): Int {
                    assertEquals(5_760, frameSize)
                    assertEquals(11_520, pcm.size)
                    pcm.fill(123)
                    scratch = pcm
                    throw AssertionError("codec consistency check")
                }
            }
        }
        assertFalse(validator.accepts(packet(0xf8)))
        assertTrue(requireNotNull(scratch).all { it == 0.toShort() })
        assertTrue(validator.accepts(packet(0xf8)))
        assertEquals(2, creations)
    }

    @Test fun failedInitializationIsRetriedOnlyForTheNextCandidate() {
        var creations = 0
        val validator = OpusShortPacketValidator(48_000, 1) { rate, channels ->
            if (++creations == 1) throw IllegalStateException("temporary codec initialization failure")
            OpusDecoder(rate, channels)
        }
        assertFalse(validator.accepts(packet(0xf8)))
        assertEquals(1, creations)
        assertTrue(validator.accepts(packet(0xf8)))
        assertEquals(2, creations)
    }

    @Test fun impossibleDecodedDurationsAreRejectedAndReplaced() {
        for (invalidSamples in listOf(0, 5_761)) {
            var creations = 0
            val validator = OpusShortPacketValidator(48_000, 1) { rate, channels ->
                if (++creations != 1) OpusDecoder(rate, channels) else object : OpusDecoder(rate, channels) {
                    override fun decode(input: ByteArray, inputOffset: Int, length: Int, pcm: ShortArray,
                        pcmOffset: Int, frameSize: Int, fec: Boolean): Int = invalidSamples
                }
            }
            assertFalse(validator.accepts(packet(0xf8)))
            assertTrue(validator.accepts(packet(0xf8)))
            assertEquals(2, creations)
        }
    }
}
