package com.shilapi.xcertplay.media

import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.sqrt

/** Converts complete interleaved PCM16 capture frames to mono, preserving incomplete reads. */
internal class MicrophonePcmDownmix(val sourceChannels: Int, val selectedChannel: Int? = null) {
    init {
        require(sourceChannels in 1..8)
        require(selectedChannel == null || selectedChannel in 0 until sourceChannels)
    }
    private val partial = ByteArray(sourceChannels * 2)
    private var filled = 0
    private var frames = 0L
    private val peaks = IntArray(sourceChannels)
    private val squares = LongArray(sourceChannels)

    fun convert(input: ByteArray, count: Int, output: ByteArray): Int {
        require(count in 0..input.size)
        require(output.size >= ((filled + count) / partial.size) * 2)
        var offset = 0
        var written = 0
        while (offset < count) {
            val copied = minOf(partial.size - filled, count - offset)
            input.copyInto(partial, filled, offset, offset + copied)
            offset += copied
            filled += copied
            if (filled != partial.size) continue
            var sum = 0
            var selected = 0
            for (channel in 0 until sourceChannels) {
                val at = channel * 2
                val sample = (partial[at].toInt() and 0xff) or (partial[at + 1].toInt() shl 8)
                peaks[channel] = maxOf(peaks[channel], abs(sample))
                squares[channel] += sample.toLong() * sample
                sum += sample
                if (channel == selectedChannel) selected = sample
            }
            val mono = if (selectedChannel != null) selected else sum / sourceChannels
            output[written++] = mono.toByte()
            output[written++] = (mono shr 8).toByte()
            frames++
            filled = 0
        }
        return written
    }

    fun discardPartial() { filled = 0 }

    /** Numerical levels only; no samples, encoded audio or device identifiers are retained. */
    fun levelsAndReset(): String {
        fun db(value: Double): String = if (value <= 0) "silent" else
            Math.round(20 * log10(value / 32768.0)).toString()
        val result = "frames=$frames peakDbfs=" + peaks.joinToString(",", "[", "]") { db(it.toDouble()) } +
            " rmsDbfs=" + squares.joinToString(",", "[", "]") {
                db(if (frames == 0L) 0.0 else sqrt(it.toDouble() / frames))
            }
        frames = 0
        peaks.fill(0)
        squares.fill(0)
        return result
    }
}
