package com.shilapi.xcertplay.media

import org.concentus.OpusApplication
import org.concentus.OpusEncoder
import org.junit.Assert.*
import org.junit.Test

class AionOpusPlaybackTest {
    private val dtx = byteArrayOf(0xf8.toByte(), 0xff.toByte(), 0xfe.toByte()) // 20 ms
    private fun output(decoder: AionOpusPlayback, seq: Int, ts: Int, packet: ByteArray = dtx) =
        mutableListOf<ByteArray>().also { result -> decoder.decode(packet, seq, ts) { result += it } }

    @Test fun aLostTwentyMillisecondPacketDoesNotShortenThePlaybackTimeline() {
        val decoder = AionOpusPlayback(48_000, 1, 48_000)
        assertEquals(1920, output(decoder, 10, 0).sumOf { it.size })
        assertEquals(3840, output(decoder, 12, 1920).sumOf { it.size })
        assertEquals(960, decoder.concealedFrames)
        assertEquals(2, decoder.decodedPackets)
        assertEquals(0, decoder.rejectedPackets)
    }

    @Test fun navigationUsesItsNegotiatedRtpClockRatherThanThePcmRate() {
        val decoder = AionOpusPlayback(48_000, 1, 16_000)
        output(decoder, 1, 100)
        assertEquals(5760, output(decoder, 4, 1060).sumOf { it.size })
        assertEquals(1920, decoder.concealedFrames)
    }

    @Test fun ordinaryPacketsDoNotGenerateExtraAudio() {
        val decoder = AionOpusPlayback(48_000, 1, 16_000)
        repeat(50) { assertEquals(1920, output(decoder, it, it * 320).sumOf { pcm -> pcm.size }) }
        assertEquals(0, decoder.concealedFrames)
        assertEquals(0, decoder.resets)
    }

    @Test fun timestampAndSequenceWrapStillRecoverOneMissingFrame() {
        val decoder = AionOpusPlayback(48_000, 1, 48_000)
        output(decoder, 65535, -960)
        assertEquals(3840, output(decoder, 1, 960).sumOf { it.size })
        assertEquals(960, decoder.concealedFrames)
    }

    @Test fun duplicateAndLatePacketsCannotReplaySound() {
        val decoder = AionOpusPlayback(48_000, 1, 48_000)
        output(decoder, 8, 0)
        assertTrue(output(decoder, 8, 0).isEmpty())
        assertTrue(output(decoder, 7, -960).isEmpty())
        assertEquals(2, decoder.latePackets)
        assertEquals(1920, output(decoder, 9, 960).sumOf { it.size })
    }

    @Test fun aLongPauseOrRestartDoesNotProduceSecondsOfStaleSpeech() {
        val decoder = AionOpusPlayback(48_000, 1, 48_000)
        output(decoder, 1, 0)
        assertEquals(1920, output(decoder, 502, 480_000).sumOf { it.size })
        assertEquals(0, decoder.concealedFrames)
        decoder.reset()
        assertEquals(1920, output(decoder, 0, 0).sumOf { it.size })
    }

    @Test fun malformedAndEmptyPacketsCannotKillOrPoisonTheNextDecode() {
        val decoder = AionOpusPlayback(48_000, 1, 48_000)
        assertTrue(output(decoder, 1, 0, byteArrayOf()).isEmpty())
        assertTrue(output(decoder, 2, 960, byteArrayOf(0xfb.toByte())).isEmpty())
        assertEquals(1920, output(decoder, 3, 1920).sumOf { it.size })
        assertEquals(2, decoder.rejectedPackets)
    }

    @Test fun decodedPcmMatchesConcentusForRealSpeechPackets() {
        val encoder = OpusEncoder(48_000, 1, OpusApplication.OPUS_APPLICATION_VOIP)
        val reference = org.concentus.OpusDecoder(48_000, 1)
        val decoder = AionOpusPlayback(48_000, 1, 48_000)
        repeat(5) { index ->
            val pcm = ShortArray(960) { (kotlin.math.sin((it + index * 960) * .05) * 6000).toInt().toShort() }
            val packet = ByteArray(1275)
            val count = encoder.encode(pcm, 0, 960, packet, 0, packet.size)
            val encoded = packet.copyOf(count)
            val expected = ShortArray(5760)
            val samples = reference.decode(encoded, 0, count, expected, 0, 5760, false)
            val actual = output(decoder, index, index * 960, encoded).single()
            assertEquals(samples * 2, actual.size)
            repeat(samples) { n -> assertEquals(expected[n].toInt(),
                (actual[n * 2].toInt() and 255) or (actual[n * 2 + 1].toInt() shl 8)) }
        }
    }

    @Test fun navigationBlendsOnlyLargeEdgesAdjacentToRecoveredAudio() {
        val join = NavigationPcmJoin(48_000)
        fun block(level: Int, repaired: Boolean) = ShortArray(960) { level.toShort() }.also {
            join.process(it, it.size, repaired)
        }
        block(30000, false)
        assertTrue(block(-30000, false).all { it.toInt() == -30000 })
        val gap = block(30000, true)
        assertTrue(gap.first() < -29000)
        assertTrue(gap.drop(47).all { it.toInt() == 30000 })
        val real = block(-30000, false)
        assertTrue(real.first() > 29000)
        assertTrue(real.drop(47).all { it.toInt() == -30000 })
        assertTrue(block(-29990, true).all { it.toInt() == -29990 })
        join.reset()
        assertTrue(block(30000, false).all { it.toInt() == 30000 })
        assertEquals(2L, join.smoothedEdges)
    }

    @Test fun repeatedIsolatedLossAtVehicleClockPreservesDuration() {
        val decoder = AionOpusPlayback(48_000, 1, 16_000, navigation = true)
        val encoder = OpusEncoder(48_000, 1, OpusApplication.OPUS_APPLICATION_VOIP)
        var bytes = 0
        repeat(355) { n ->
            val pcm = ShortArray(960) { (kotlin.math.sin((n * 960 + it) * .05) * 6000).toInt().toShort() }
            val packet = ByteArray(1275)
            val len = encoder.encode(pcm, 0, 960, packet, 0, packet.size)
            if (n % 10 != 3) decoder.decode(packet.copyOf(len), n, n * 320) { bytes += it.size }
        }
        assertEquals(319L, decoder.decodedPackets)
        assertEquals(36L, decoder.gapEvents)
        assertEquals(960, decoder.longestGapFrames)
        assertEquals(355 * 960 * 2, bytes)
        assertEquals(0L, decoder.rejectedPackets)
    }

    @Test fun outputFailuresAreNotMisreportedAsBadNetworkPackets() {
        val decoder = AionOpusPlayback(48_000, 1, 48_000)
        try {
            decoder.decode(dtx, 1, 0) { throw IllegalStateException("track failed") }
            fail("output failure was swallowed")
        } catch (expected: IllegalStateException) { assertEquals("track failed", expected.message) }
        assertEquals(0, decoder.rejectedPackets)
    }
}
