package com.shilapi.xcertplay.aion

import android.bluetooth.BluetoothAdapter
import android.os.Handler
import android.os.Looper
import android.view.Surface
import com.shilapi.xcertplay.CarPlayBackgroundSession
import com.shilapi.xcertplay.CarPlaySessionDisplay
import com.shilapi.xcertplay.airplay.AirPlaySession
import com.shilapi.xcertplay.media.AndroidMediaSink
import com.shilapi.xcertplay.orchestration.CarPlayController
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.*
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [27], manifest = Config.NONE)
@LooperMode(LooperMode.Mode.PAUSED)
class BluetoothMusicRecoveryTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val device = BluetoothAdapter.getDefaultAdapter().getRemoteDevice("00:11:22:33:44:55")
    private val profiles = mock(BluetoothProfiles::class.java)
    private val controller = mock(CarPlayController::class.java)
    private val sink = mock(AndroidMediaSink::class.java)
    private val checkpoint = CarPlayController.PlaybackCheckpoint(0, 1)
    private lateinit var recovery: BluetoothMusicRecovery

    @Before fun setup() {
        BluetoothPolicyService.preferences(app).edit().putString(BluetoothPolicyService.ADDRESS, device.address)
            .putBoolean(BluetoothPolicyService.AUTO_PHONE, true).putBoolean(BluetoothPolicyService.ENABLED, true).commit()
        `when`(controller.activeAirPlaySession()).thenReturn(mock(AirPlaySession::class.java))
        `when`(controller.playingCheckpoint()).thenReturn(checkpoint)
        `when`(controller.pausedSince(checkpoint)).thenReturn(true)
        `when`(sink.canResumeVehicleMusic()).thenReturn(true)
        `when`(profiles.disconnectMedia(device)).thenReturn(true)
        `when`(profiles.disconnectPhone(device)).thenReturn(true)
        CarPlayBackgroundSession.store(controller, sink, 800, 480, Any(),
            CarPlaySessionDisplay(800, 480, Surface.ROTATION_0, false, false, 800, 480)) {}
        CarPlayBackgroundSession.active = true
        recovery = BluetoothMusicRecovery(app, Handler(Looper.getMainLooper()))
    }

    private fun advance(ms: Long) = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))
    private fun attempts() = mockingDetails(controller).invocations.count { it.method.name == "resumeAfterBluetooth" }
    @After fun cleanup() {
        recovery.cancel()
        CarPlayBackgroundSession.clear()
    }

    @Test fun bothDisconnectsMustFinishAndProduceOnlyOneAttempt() {
        `when`(profiles.state(true, device)).thenReturn(2)
        recovery.disconnect(profiles, device, false)
        advance(1500)
        assertEquals(0, attempts())
        recovery.disconnect(profiles, device, true)
        `when`(profiles.state(true, device)).thenReturn(0)
        advance(500)
        assertEquals(0, attempts())
        advance(5000)
        assertEquals(1, attempts())
    }

    @Test fun initialPauseWaitsOnceAndNeverStartsMusic() {
        `when`(controller.playingCheckpoint()).thenReturn(null)
        assertTrue(recovery.waitForPlayback())
        assertFalse(recovery.waitForPlayback())
        recovery.disconnect(profiles, device, true)
        advance(5000)
        assertEquals(0, attempts())
    }

    @Test fun voiceOrCallDuringRecoveryCancelsIt() {
        recovery.disconnect(profiles, device, true)
        advance(500)
        `when`(sink.canResumeVehicleMusic()).thenReturn(false)
        advance(500)
        `when`(sink.canResumeVehicleMusic()).thenReturn(true)
        advance(5000)
        assertEquals(0, attempts())
    }

    @Test fun latePauseAfterSuccessfulDisconnectIsLeftAlone() {
        `when`(controller.pausedSince(checkpoint)).thenReturn(false)
        recovery.disconnect(profiles, device, true)
        advance(2000)
        `when`(controller.pausedSince(checkpoint)).thenReturn(true)
        advance(3000)
        assertEquals(0, attempts())
    }

    @Test fun sessionReplacementCannotResumeTheNewPhone() {
        recovery.disconnect(profiles, device, true)
        advance(500)
        val replacement = mock(AirPlaySession::class.java)
        `when`(controller.activeAirPlaySession()).thenReturn(replacement)
        advance(5000)
        assertEquals(0, attempts())
    }

    @Test fun rejectedRequestOrDisconnectAfterDeadlineCannotPlay() {
        `when`(profiles.disconnectMedia(device)).thenReturn(false)
        assertFalse(recovery.disconnect(profiles, device, false))
        advance(1500)
        `when`(profiles.state(true, device)).thenReturn(2)
        recovery.disconnect(profiles, device, true)
        advance(5000)
        `when`(profiles.state(true, device)).thenReturn(0)
        advance(2000)
        assertEquals(0, attempts())
    }
}
