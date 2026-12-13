package com.shilapi.xcertplay

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import com.shilapi.xcertplay.airplay.EntertainmentAudioCapabilities
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean

/** An initialized, unplayed default-rate track follows the same route construction as music. */
internal object AionMusicOutputProbe {
    private val busy = AtomicBoolean(false)
    private val worker by lazy {
        Executors.newSingleThreadExecutor { task -> Thread(task, "AionMusicProbe").apply { isDaemon = true } }
    }
    internal interface Track {
        val initialized: Boolean
        val sampleRate: Int
        val channels: Int
        fun release()
    }

    data class Result(
        val configuredStream: Int,
        val audioOffered: Boolean,
        val initialized: Boolean,
        val sampleRate: Int?,
        val channels: Int?,
        val failure: String?,
        val releaseFailure: String?,
        val elapsedMillis: Long,
    ) {
        val verified: Boolean get() = initialized && failure == null && releaseFailure == null && channels == 2 &&
            sampleRate in EntertainmentAudioCapabilities.supportedSampleRates
        val sampleRates: List<Int> get() = EntertainmentAudioCapabilities
            .sampleRatesForVerifiedOutput(sampleRate.takeIf { verified })

        fun summary(): String = if (!audioOffered) "Audio: AION music probe=skipped carPlayAudio=not-offered"
        else "Audio: AION music probe=default-track-unplayed configuredStream=$configuredStream " +
            "initialized=$initialized trackRate=$sampleRate channels=$channels verified=$verified " +
            "offered=${sampleRates.joinToString(",")} failure=${failure ?: "none"} " +
            "releaseFailure=${releaseFailure ?: "none"} elapsedMs=$elapsedMillis"
    }

    /** Bound connection startup even if a vendor's native track setup or release blocks. */
    fun readBounded(
        configuredStream: Int,
        audioOffered: Boolean,
        timeoutMillis: Long = 500,
        create: (Int) -> Track = ::createTrack,
    ): Result {
        if (!audioOffered) return read(configuredStream, false, create)
        val started = System.nanoTime()
        fun fallback(reason: String) = Result(configuredStream, true, false, null, null, reason, null,
            (System.nanoTime() - started) / 1_000_000)
        if (!busy.compareAndSet(false, true)) return fallback("probe-busy")
        val future = try {
            worker.submit<Result> { try { read(configuredStream, true, create) } finally { busy.set(false) } }
        } catch (error: Exception) {
            busy.set(false)
            return fallback(error.javaClass.simpleName)
        }
        return try {
            future.get(timeoutMillis, TimeUnit.MILLISECONDS)
        } catch (_: TimeoutException) {
            // Do not interrupt JNI or queue another probe: the worker owns eventual release().
            fallback("probe-timeout")
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            fallback("probe-interrupted")
        } catch (error: Exception) {
            fallback(error.javaClass.simpleName)
        }
    }

    fun read(
        configuredStream: Int,
        audioOffered: Boolean,
        create: (Int) -> Track = ::createTrack,
    ): Result {
        if (!audioOffered) return Result(configuredStream, false, false, null, null, "audio-disabled", null, 0)
        val started = System.nanoTime()
        var track: Track? = null
        var initialized = false
        var rate: Int? = null
        var channels: Int? = null
        var failure: String? = null
        var releaseFailure: String? = null
        try {
            track = create(configuredStream)
            initialized = track.initialized
            if (!initialized) failure = "track-uninitialized"
            else {
                rate = track.sampleRate
                channels = track.channels
                failure = when {
                    channels != 2 -> "channels-not-stereo"
                    rate !in EntertainmentAudioCapabilities.supportedSampleRates -> "unsupported-sample-rate"
                    else -> null
                }
            }
        } catch (error: Exception) {
            failure = error.javaClass.simpleName
        } finally {
            try { track?.release() } catch (error: Exception) { releaseFailure = error.javaClass.simpleName }
        }
        return Result(configuredStream, true, initialized, rate, channels, failure, releaseFailure,
            (System.nanoTime() - started) / 1_000_000)
    }

    @Suppress("DEPRECATION")
    private fun createTrack(stream: Int): Track {
        // On Android 8.1 a zero source rate is replaced with the chosen AudioFlinger output's
        // rate during successful native initialization. Unlike getNativeOutputSampleRate(),
        // that setup fails if the output query fails; it does not return the JNI 44100 default.
        val native = if (stream == 0) AudioTrack.Builder()
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
            .setAudioFormat(AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                .setSampleRate(AudioFormat.SAMPLE_RATE_UNSPECIFIED).build())
            .setTransferMode(AudioTrack.MODE_STREAM).setBufferSizeInBytes(PROBE_BUFFER_BYTES).build()
        else AudioTrack(stream, AudioFormat.SAMPLE_RATE_UNSPECIFIED, AudioFormat.CHANNEL_OUT_STEREO,
            AudioFormat.ENCODING_PCM_16BIT, PROBE_BUFFER_BYTES, AudioTrack.MODE_STREAM)
        return object : Track {
            override val initialized get() = native.state == AudioTrack.STATE_INITIALIZED
            override val sampleRate get() = native.sampleRate
            override val channels get() = native.channelCount
            override fun release() = native.release()
        }
    }

    private const val PROBE_BUFFER_BYTES = 1024 * 2 * 2
}
