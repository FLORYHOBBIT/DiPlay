package com.shilapi.xcertplay.media

/** Voice jitter reserve for the verified AION firmware; the caller owns device/type gating. */
internal object AionCallAudioBuffer {
    const val START_MILLIS = 200
    const val HEADROOM_MILLIS = 100

    fun plan(sampleRate: Int, channels: Int, minBufferBytes: Int): MediaAudioBuffer.Plan {
        require(sampleRate > 0) { "Invalid call sample rate" }
        require(channels in 1..2) { "Invalid call channel count" }
        require(minBufferBytes in 1..Int.MAX_VALUE / 4) { "Invalid minimum call buffer" }
        val frameBytes = channels * 2L
        fun bytesFor(millis: Int) = ((sampleRate.toLong() * millis + 999) / 1_000) * frameBytes
        val targetStart = bytesFor(START_MILLIS)
        val headroom = bytesFor(HEADROOM_MILLIS)
        require(targetStart + headroom <= Int.MAX_VALUE) { "Call buffer exceeds supported size" }
        val original = MediaAudioBuffer.plan(false, sampleRate, channels, minBufferBytes,
            MediaAudioBuffer.DEFAULT_MILLIS)
        val start = maxOf(original.startBytes.toLong(), targetStart)
        val capacity = maxOf(original.trackBufferBytes.toLong(), start + headroom)
        require(capacity <= Int.MAX_VALUE) { "Call buffer exceeds supported size" }
        return MediaAudioBuffer.Plan(capacity.toInt(), start.toInt())
    }
}
