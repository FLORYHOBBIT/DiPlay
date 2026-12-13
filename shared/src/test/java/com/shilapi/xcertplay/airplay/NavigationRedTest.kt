package com.shilapi.xcertplay.airplay

import org.junit.Assert.*
import org.junit.Test
import java.nio.ByteBuffer
import org.concentus.OpusApplication
import org.concentus.OpusEncoder
import com.shilapi.xcertplay.media.AionOpusPlayback

class NavigationRedTest {
    private val key = ByteArray(32) { it.toByte() }
    private val opus = byteArrayOf(0xf8.toByte(), -1, -2)
    private var disabled = 0
    private val parser = NavigationRed(16000) { disabled++ }

    private fun send(seq: Int, time: Int, red: Boolean = true, aad: Boolean = true,
                     first: Boolean = false, bad: Boolean = false,
                     prior: ByteArray = opus, current: ByteArray = opus): NavigationRed.Output {
        val rtp = ByteBuffer.allocate(12).put(0x80.toByte()).put(101).putShort(seq.toShort())
            .putInt(time).putInt(0).array()
        val prefix = when {
            !red -> byteArrayOf()
            first -> byteArrayOf(101)
            else -> byteArrayOf(0xe5.toByte(), 5, (prior.size ushr 8).toByte(), prior.size.toByte(), 101)
        }
        val nonce = ByteBuffer.allocate(12).putInt(8, seq).array()
        val body = if (red && !first) prior + current else current
        val encrypted = AirPlayCrypto.chachaSeal(key, nonce, body,
            rtp.copyOfRange(4, 12) + if (aad) prefix else byteArrayOf())
        if (bad) encrypted[0] = encrypted[0].inc()
        return parser.open(key, rtp + prefix + encrypted + nonce.copyOfRange(4, 12), nonce, time)
    }

    @Test fun isolatedLossesInLongPromptDecodeIdenticallyToIntactStream() {
        val encoder = OpusEncoder(48_000, 1, OpusApplication.OPUS_APPLICATION_VOIP)
        val reference = AionOpusPlayback(48_000, 1, 16_000)
        val repaired = AionOpusPlayback(48_000, 1, 16_000)
        val expected = ArrayDeque<ByteArray>()
        fun play(seq: Int, packet: ByteArray) {
            repaired.decode(packet, seq, seq * 320) { assertArrayEquals(expected.removeFirst(), it) }
        }
        var previous = byteArrayOf()
        repeat(1325) { seq ->
            val pcm = ShortArray(960) { (kotlin.math.sin((it + seq * 960) * .053) * 6000).toInt().toShort() }
            val buffer = ByteArray(1275)
            val packet = buffer.copyOf(encoder.encode(pcm, 0, 960, buffer, 0, buffer.size))
            reference.decode(packet, seq, seq * 320) { expected.addLast(it) }
            if (seq % 29 != 25) {
                val output = send(seq, seq * 320, aad = false, first = seq == 0,
                    prior = previous, current = packet)
                output.previous?.let { play(ByteBuffer.wrap(it).getShort(2).toInt(), it.copyOfRange(12, it.size)) }
                play(seq, output.current)
            }
            previous = packet
        }
        assertTrue(expected.isEmpty())
        assertEquals(45, parser.recovered)
        assertEquals(1325, repaired.decodedPackets)
        assertEquals(0, repaired.concealedFrames)
    }

    @Test fun missingFrameIsInsertedOnceAndHeaderWraps() {
        assertArrayEquals(opus, send(65534, -640, first = true).current)
        val output = send(0, 0)
        assertArrayEquals(opus, output.current)
        val previous = ByteBuffer.wrap(output.previous!!)
        assertEquals(-1, previous.getShort(2).toInt())
        assertEquals(-320, previous.getInt(4))
        assertArrayEquals(opus, output.previous.copyOfRange(12, 15))
        assertNull(send(1, 320).previous)
        assertNull(send(2, 640).previous)
        assertEquals(1, parser.recovered)
    }

    @Test fun ignoredNegotiationKeepsOrdinaryPackets() {
        assertArrayEquals(opus, send(1, 0, red = false).current)
        assertNull(send(3, 640, red = false).previous)
        assertEquals(0, parser.blocks)
    }

    @Test fun burstOnlyRestoresLastLostPacketAndLeavesEarlierGapToDecoder() {
        val decoder = AionOpusPlayback(48_000, 1, 16_000)
        var bytes = 0
        decoder.decode(send(1, 0, first = true, aad = false).current, 1, 0) { bytes += it.size }
        val output = send(5, 1280, aad = false)
        val repair = ByteBuffer.wrap(output.previous!!)
        assertEquals(4, repair.getShort(2).toInt())
        assertEquals(960, repair.getInt(4))
        decoder.decode(output.previous.copyOfRange(12, repair.limit()), 4, 960) { bytes += it.size }
        decoder.decode(output.current, 5, 1280) { bytes += it.size }
        assertEquals(1, parser.recovered)
        assertEquals(1920, decoder.concealedFrames)
        assertEquals(5 * 1920, bytes)
    }

    @Test fun noInventedPacketAcrossTimestampRestart() {
        send(1, 0, aad = false)
        assertNull(send(3, 5000, aad = false).previous)
    }

    @Test fun invalidTagsNeverReachPlaybackAndDisableSubsequentOffers() {
        repeat(5) {
            assertTrue(runCatching { send(it, it * 320, bad = true) }.isFailure)
            parser.failed()
        }
        assertEquals(1, disabled)
        assertEquals(0, parser.recovered)
    }
}
