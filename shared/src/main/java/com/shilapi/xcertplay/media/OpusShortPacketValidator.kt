package com.shilapi.xcertplay.media

import org.concentus.OpusDecoder

/**
 * Worker-owned, fail-closed check for 1–3 byte Opus access units from authenticated audio RTP.
 *
 * A short packet can be a valid DTX frame. Decode it in memory before exposing the platform
 * decoder to it: malformed input can terminate an Android 8.1 OMX decoder. This does not replace
 * the playback decoder or validate longer packets. No payloads are logged or retained here;
 * scratch PCM is cleared after each attempt and is never returned to the caller.
 */
internal class OpusShortPacketValidator(
    sampleRate: Int,
    channels: Int,
    private val createDecoder: (Int, Int) -> OpusDecoder = { rate, count -> OpusDecoder(rate, count) },
) {
    init {
        require(sampleRate in setOf(8_000, 12_000, 16_000, 24_000, 48_000))
        require(channels in 1..2)
    }

    private val rate = sampleRate
    private val channelCount = channels
    private val maximumSamples = sampleRate * MAXIMUM_PACKET_MILLIS / 1_000
    private val scratch = ShortArray(maximumSamples * channels)
    private var decoder: OpusDecoder? = null

    /** Returns false for empty/longer packets; their handling belongs to the existing RTP path. */
    fun accepts(packet: ByteArray): Boolean {
        if (packet.size !in 1..3) return false
        return try {
            val current = decoder ?: createDecoder(rate, channelCount).also { decoder = it }
            val samples = current.decode(packet, 0, packet.size, scratch, 0, maximumSamples, false)
            if (samples in 1..maximumSamples) true else reject()
        } catch (_: Exception) {
            reject()
        } catch (_: AssertionError) {
            // Concentus consistency checks can throw AssertionError; do not kill the renderer.
            reject()
        } finally {
            scratch.fill(0)
        }
    }

    private fun reject(): Boolean {
        // A failed decode may have changed codec state. The next candidate gets a fresh decoder.
        decoder = null
        return false
    }

    private companion object {
        const val MAXIMUM_PACKET_MILLIS = 120
    }
}
