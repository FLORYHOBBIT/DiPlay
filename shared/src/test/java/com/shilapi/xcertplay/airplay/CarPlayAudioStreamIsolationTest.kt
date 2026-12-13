package com.shilapi.xcertplay.airplay

import java.io.Closeable
import java.net.Socket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.security.SecureRandom
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], manifest = Config.NONE)
class CarPlayAudioStreamIsolationTest {
    @Test fun onlyOptedInOpusGuidanceRequestsAdvertisedRedundancy() {
        val session = session()
        val engine = CarPlayMediaEngine(object : MediaSink {
            override fun requestNavigationRedundancy() = true
        })
        try {
            val voice = setup("default") + mapOf("audioFormat" to 0x10000000L)
            val offered = voice + ("supportsRTPPacketRedundancy" to true)
            assertNull(engine.onAudio(session, 101, voice)!!["redundantAudio"])
            assertNull(engine.onAudio(session, 100, offered)!!["redundantAudio"])
            assertEquals(1, engine.onAudio(session, 101, offered)!!["redundantAudio"])
        } finally {
            engine.onSessionClosed(session)
            session.close()
        }
    }
    @Test fun teardownWaitsForAnInFlightCallStartAndTheReplacementUsesItsNewMicrophonePort() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val newMicrophone = CountDownLatch(1)
        val events = CopyOnWriteArrayList<String>()
        val engine = CarPlayMediaEngine(object : MediaSink {
            override fun onAudioStarted(id: AudioStreamId, format: AudioFormat, firstSample: Int) {
                entered.countDown()
                check(release.await(5, TimeUnit.SECONDS))
            }
            override fun onMicrophoneStarted(id: AudioStreamId, config: MicrophoneConfig) {
                events += "start:${config.port}"
                if (config.port == 40002) newMicrophone.countDown()
            }
            override fun onMicrophoneStopped(id: AudioStreamId) { events += "stop" }
        }, microphoneEnabled = true)
        val session = session()
        val pool = Executors.newSingleThreadExecutor()
        fun start(port: Int): Int = requireNotNull(engine.onAudio(session, 100,
            setup("telephony") + mapOf("audioFormat" to 0x40000000L, "input" to true, "dataPort" to port)))
            .getValue("dataPort").let { (it as Number).toInt() }
        fun send(port: Int) {
            val key = AirPlayCrypto.hkdfSha512(requireNotNull(session.sharedSecret),
                "DataStream-Salt42".toByteArray(), "DataStream-Output-Encryption-Key".toByteArray(), 32)
            val wire = MicrophonePacketizer.sealPacket(key, 100, MicrophoneCounters(),
                byteArrayOf(0xf8.toByte(), 0xff.toByte(), 0xfe.toByte()), 960)
            DatagramSocket().use { it.send(DatagramPacket(wire, wire.size, InetAddress.getLoopbackAddress(), port)) }
        }
        try {
            val first = start(40001)
            events.clear()
            send(first)
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            val teardownEntered = CountDownLatch(1)
            val teardown = pool.submit { teardownEntered.countDown(); engine.onTeardown(session, 100) }
            assertTrue(teardownEntered.await(5, TimeUnit.SECONDS))
            // A return here would allow SETUP to reuse the old, still-starting uplink.
            try { teardown.get(100, TimeUnit.MILLISECONDS); fail("teardown raced microphone startup") }
            catch (_: java.util.concurrent.TimeoutException) { /* It must wait for delivery. */ }
            release.countDown()
            teardown.get(5, TimeUnit.SECONDS)
            assertEquals(listOf("start:40001", "stop"), events.toList())
            send(start(40002))
            assertTrue(newMicrophone.await(5, TimeUnit.SECONDS))
            assertEquals(listOf("start:40001", "stop", "start:40002"), events.toList())
        } finally {
            release.countDown()
            engine.onSessionClosed(session)
            session.close()
            pool.shutdownNow()
        }
    }

    @Test fun guidanceSetupAndMediaReplacementKeepTheOtherAudioStreamAlive() {
        val session = session()
        val engine = CarPlayMediaEngine(object : MediaSink {})
        try {
            assertNotNull(engine.onAudio(session, 100, setup("media")))
            val streams = streams(engine)
            val mediaKey = CarPlayMediaEngine.StreamKey(session, 100, "media")
            val firstMedia = streams[mediaKey]
            assertNotNull(engine.onAudio(session, 100, setup("default")))
            val guidanceKey = CarPlayMediaEngine.StreamKey(session, 100, "default")
            val guidance = streams[guidanceKey]
            assertSame(firstMedia, streams[mediaKey])
            assertEquals(2, streams.size)
            assertNotNull(engine.onAudio(session, 100, setup("MEDIA")))
            assertNotSame(firstMedia, streams[mediaKey])
            assertSame(guidance, streams[guidanceKey])
            assertEquals(2, streams.size)
        } finally {
            engine.onSessionClosed(session)
            session.close()
        }
    }

    @Test fun typeTeardownClosesEveryVariantButKeepsOtherTypes() {
        val stopped = mutableListOf<AudioStreamId>()
        val engine = CarPlayMediaEngine(object : MediaSink {
            override fun onAudioStopped(id: AudioStreamId) { stopped.add(id) }
        })
        val session = session()
        try {
            assertNotNull(engine.onAudio(session, 100, setup("media")))
            assertNotNull(engine.onAudio(session, 100, setup("default")))
            assertNotNull(engine.onAudio(session, 102, setup("media")))
            stopped.clear()
            engine.onTeardown(session, 100)
            assertEquals(setOf(AudioStreamId(100, "media"), AudioStreamId(100, "default")), stopped.toSet())
            assertEquals(setOf(CarPlayMediaEngine.StreamKey(session, 102, "media")), streams(engine).keys)
        } finally {
            engine.onSessionClosed(session)
            session.close()
        }
    }

    private fun setup(audioType: String): Map<String, Any?> = mapOf(
        "audioType" to audioType,
        "audioFormat" to 0x8000L,
        "streamConnectionID" to 42L,
    )

    @Suppress("UNCHECKED_CAST")
    private fun streams(engine: CarPlayMediaEngine): MutableMap<CarPlayMediaEngine.StreamKey, Closeable> =
        CarPlayMediaEngine::class.java.getDeclaredField("streams").apply { isAccessible = true }
            .get(engine) as MutableMap<CarPlayMediaEngine.StreamKey, Closeable>

    private fun session(): AirPlaySession {
        val session = AirPlaySession(
            socket = object : Socket() {
                override fun getInetAddress() = InetAddress.getLoopbackAddress()
                override fun getRemoteSocketAddress() = InetSocketAddress(InetAddress.getLoopbackAddress(), 12345)
            },
            config = AirPlayConfig(
                deviceName = "test", deviceId = "02:00:00:00:00:02", btMac = "02:00:00:00:00:01",
                sourceVersion = "1.0", main = AirPlayDisplayConfig(widthPixels = 800, heightPixels = 480),
            ),
            identity = AirPlayIdentity.generate(), pairings = PairingStore(), mfi = null,
            listener = object : AirPlaySessionListener {}, media = object : AirPlayMediaHandler {},
        )
        val secret = ByteArray(32).also(SecureRandom()::nextBytes)
        session.pairVerify.javaClass.getDeclaredField("sharedSecret").apply { isAccessible = true }
            .set(session.pairVerify, secret)
        return session
    }
}
