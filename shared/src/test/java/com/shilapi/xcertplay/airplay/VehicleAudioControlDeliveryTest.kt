package com.shilapi.xcertplay.airplay

import com.shilapi.xcertplay.iap2.message.Iap2Messages
import com.shilapi.xcertplay.iap2.wire.Iap2Frame
import org.junit.Assert.*
import org.junit.Test
import java.net.Socket

class VehicleAudioControlDeliveryTest {
    @Test fun anOldSessionsUnduckCannotRestoreMusicDuringANewerPrompt() {
        val changes = mutableListOf<Boolean>()
        val engine = CarPlayMediaEngine(object : MediaSink {
            override fun onAudioDuck(ducked: Boolean) { changes += ducked }
        })
        val old = session(); val current = session()
        try {
            engine.onAudioDuck(old, true); engine.onAudioDuck(current, true)
            engine.onAudioDuck(old, false)
            assertEquals(listOf(true, true), changes)
            engine.onAudioDuck(current, false)
            assertEquals(listOf(true, true, false), changes)
        } finally { old.close(); current.close() }
    }

    @Test fun authenticatedCallStateFramesReachTheSinkWithoutVendorOutputDependencies() {
        val received = mutableListOf<Iap2Frame>()
        val engine = CarPlayMediaEngine(object : MediaSink {
            override fun onPhoneCallFrame(frame: Iap2Frame) { received += frame }
        })
        val frame = Iap2Messages.buildRaw(0x4155) { u8(2, 2); string(4, "test-call") }
        engine.onPhoneCallFrame(frame)
        assertEquals(listOf(frame), received)
    }

    private fun session() = AirPlaySession(
        socket = Socket(),
        config = AirPlayConfig("test", "02:00:00:00:00:02", "02:00:00:00:00:01", "1.0",
            main = AirPlayDisplayConfig(800, 480)),
        identity = AirPlayIdentity.generate(), pairings = PairingStore(), mfi = null,
        listener = object : AirPlaySessionListener {}, media = object : AirPlayMediaHandler {},
    )
}
