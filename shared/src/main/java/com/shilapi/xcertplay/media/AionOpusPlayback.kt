package com.shilapi.xcertplay.media

import org.concentus.OpusDecoder
import org.concentus.OpusPacketInfo

/** Worker-owned AION voice decoder. Keeps the RTP timeline across short, confirmed packet loss. */
internal class AionOpusPlayback(private val sampleRate: Int, private val channels: Int,
    private val rtpClockRate: Int, navigation: Boolean = false) {
    init {
        require(sampleRate in setOf(8_000, 12_000, 16_000, 24_000, 48_000))
        require(channels in 1..2 && rtpClockRate > 0)
    }
    private val decoder = OpusDecoder(sampleRate, channels)
    private val maximumSamples = sampleRate * 120 / 1_000
    private val scratch = ShortArray(maximumSamples * channels)
    private var lastSequence: Int? = null
    private var lastTimestamp = 0
    private var lastSamples = 0
    private val join = if (navigation && channels == 1) NavigationPcmJoin(sampleRate) else null
    val smoothedEdges get() = join?.smoothedEdges ?: 0L
    var gapEvents = 0L; private set
    var longestGapFrames = 0; private set
    var concealedFrames = 0L; private set
    var decodedPackets = 0L; private set
    var rejectedPackets = 0L; private set
    var latePackets = 0L; private set
    var resets = 0L; private set

    fun reset() {
        decoder.resetState()
        lastSequence = null
        lastSamples = 0
        join?.reset()
        scratch.fill(0)
        resets++
    }

    /** PCM is emitted immediately and never retained or logged. Sequence ordering precedes this call. */
    fun decode(packet: ByteArray, sequence: Int, timestamp: Int, emit: (ByteArray) -> Unit) {
        if (packet.isEmpty()) { rejectedPackets++; return }
        val seq = sequence and 0xffff
        val previous = lastSequence
        val delta = previous?.let { (seq - it) and 0xffff } ?: 1
        if (previous != null && (delta == 0 || delta >= 0x8000)) { latePackets++; return }
        val output = mutableListOf<ByteArray>()
        try {
            val samples = OpusPacketInfo.getNumSamples(packet, 0, packet.size, sampleRate)
            require(samples in 1..maximumSamples)
            if (previous != null) {
                val ticks = (timestamp.toLong() - lastTimestamp) and 0xffff_ffffL
                val scaled = ticks * sampleRate
                val missing = scaled / rtpClockRate - lastSamples
                if (delta > 1 && delta <= 7 && scaled % rtpClockRate == 0L &&
                    missing in 1..maximumSamples.toLong() && missing % (sampleRate / 400) == 0L) {
                    // Last missing frame may carry in-band FEC in the next packet. Earlier losses use PLC.
                    var remaining = missing.toInt()
                    gapEvents++
                    longestGapFrames = maxOf(longestGapFrames, remaining)
                    while (remaining > 0) {
                        val count = minOf(remaining, lastSamples)
                        val final = remaining == count
                        val produced = decoder.decode(if (final) packet else null, 0,
                            if (final) packet.size else 0, scratch, 0, count, final)
                        check(produced == count)
                        output += pcm(produced, recovered = true)
                        concealedFrames += produced
                        remaining -= produced
                    }
                } else if (delta > 1 || missing != 0L) {
                    // A long pause, timestamp restart or inconsistent clock is not a hole to fill.
                    reset()
                }
            }
            val produced = decoder.decode(packet, 0, packet.size, scratch, 0, maximumSamples, false)
            check(produced == samples)
            output += pcm(produced)
            decodedPackets++
            lastSequence = seq
            lastTimestamp = timestamp
            lastSamples = produced
        } catch (_: Exception) {
            rejectedPackets++
            reset()
            output.clear()
        } catch (_: AssertionError) {
            rejectedPackets++
            reset()
            output.clear()
        } finally {
            scratch.fill(0)
        }
        output.forEach(emit)
    }

    private fun pcm(samples: Int, recovered: Boolean = false): ByteArray {
        join?.process(scratch, samples, recovered)
        val pcm = ByteArray(samples * channels * 2)
        for (i in 0 until samples * channels) {
            pcm[i * 2] = scratch[i].toByte()
            pcm[i * 2 + 1] = (scratch[i].toInt() shr 8).toByte()
        }
        return pcm
    }
}

/** A short, bounded blend at a discontinuity bordering an Opus repair. Does not
 * stretch speech, alter decoder state or touch ordinary packet boundaries. */
internal class NavigationPcmJoin(sampleRate: Int) {
    private val blendFrames = sampleRate / 1000
    private var last: Short? = null
    private var afterRecovery = false
    var smoothedEdges = 0L; private set

    fun reset() { last = null; afterRecovery = false }

    fun process(pcm: ShortArray, count: Int, recovered: Boolean) {
        val previous = last
        if (previous != null && (recovered || afterRecovery) &&
            kotlin.math.abs(pcm[0] - previous) > 2048) {
            val n = minOf(count, blendFrames)
            for (i in 0 until n) {
                val t = (i + 1f) / n
                val gain = t * t * (3f - 2f * t)
                pcm[i] = (previous + (pcm[i] - previous) * gain).toInt().toShort()
            }
            smoothedEdges++
        }
        last = pcm[count - 1]
        afterRecovery = recovered
    }
}
