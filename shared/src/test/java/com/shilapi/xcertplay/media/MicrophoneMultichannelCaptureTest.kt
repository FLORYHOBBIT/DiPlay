package com.shilapi.xcertplay.media

import android.Manifest
import android.media.AudioRecord
import android.media.AudioDeviceInfo
import com.shilapi.xcertplay.airplay.AudioCodecKind
import com.shilapi.xcertplay.airplay.MicrophoneConfig
import java.net.InetAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [27], manifest = Config.NONE, shadows = [MicrophoneMultichannelCaptureTest.EightChannels::class])
class MicrophoneMultichannelCaptureTest {
    @Test fun oneHardwareFrameReachesTheEncoderOnceInsteadOfEightTimes() {
        shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(Manifest.permission.RECORD_AUDIO)
        val reads = AtomicInteger()
        val encoded = AtomicInteger()
        val secondRead = CountDownLatch(1)
        val releaseRead = CountDownLatch(1)
        EightChannels.captureRead = { buffer, offset, size ->
            if (reads.incrementAndGet() == 1) {
                val bytes = 960 * 8 * 2
                check(size >= bytes)
                for (at in offset until offset + bytes step 2) {
                    buffer[at] = 0xe8.toByte(); buffer[at + 1] = 3 // All channels 1000.
                }
                bytes
            } else {
                secondRead.countDown()
                releaseRead.await(3, TimeUnit.SECONDS)
                Thread.sleep(5)
                0
            }
        }
        val encoder = object : MicrophoneOpusEncoder {
            override val implementation = "test"
            override val available = true
            override fun encode(pcm: ByteArray): List<ByteArray> {
                assertEquals(1920, pcm.size)
                assertEquals(1000, (pcm[0].toInt() and 0xff) or (pcm[1].toInt() shl 8))
                encoded.incrementAndGet()
                return emptyList()
            }
            override fun close() {}
        }
        val config = MicrophoneConfig(audioType = "speechrecognition", codec = AudioCodecKind.OPUS,
            sampleRate = 48_000, channels = 1, payloadType = 100, frameMillis = 20,
            host = InetAddress.getLoopbackAddress(), port = 9, key = ByteArray(32))
        val uplink = MicrophoneUplink(config, adaptCaptureChannels = true, opusEncoderFactory = { encoder })
        try {
            assertTrue(uplink.start())
            assertTrue("capture did not finish its first read", secondRead.await(3, TimeUnit.SECONDS))
            assertEquals(1, encoded.get())
        } finally {
            releaseRead.countDown()
            uplink.close()
            EightChannels.captureRead = { _, _, _ -> 0 }
        }
    }

    @Implements(AudioRecord::class)
    class EightChannels {
        @Implementation fun getChannelCount(): Int = 8
        @Implementation fun getSampleRate(): Int = 48_000
        @Implementation fun getState(): Int = AudioRecord.STATE_INITIALIZED
        @Implementation fun getAudioSessionId(): Int = 123
        @Implementation fun getRoutedDevice(): AudioDeviceInfo? = null
        @Implementation fun getRecordingState(): Int = AudioRecord.RECORDSTATE_RECORDING
        @Implementation fun startRecording() {}
        @Implementation fun stop() {}
        @Implementation fun release() {}
        @Implementation fun read(bytes: ByteArray, offset: Int, size: Int, mode: Int): Int = captureRead(bytes, offset, size)
        companion object {
            var captureRead: (ByteArray, Int, Int) -> Int = { _, _, _ -> 0 }
            @JvmStatic @Implementation fun getMinBufferSize(rate: Int, mask: Int, encoding: Int): Int = 4096
        }
    }
}
