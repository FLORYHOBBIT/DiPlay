package com.shilapi.xcertplay

import android.media.AudioAttributes
import android.media.AudioManager
import android.media.VolumeProvider
import android.media.session.MediaSession
import android.os.Looper
import android.view.Surface
import java.time.Duration
import com.shilapi.xcertplay.compat.AudioFocusRequestCompat
import com.shilapi.xcertplay.media.AndroidMediaSink
import com.shilapi.xcertplay.media.CarPlayNowPlaying
import com.shilapi.xcertplay.orchestration.CarPlayController
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.ArgumentCaptor
import org.mockito.MockedStatic
import org.mockito.MockedConstruction
import org.mockito.Mockito.*
import org.mockito.stubbing.Answer
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [27], manifest = Config.NONE)
@LooperMode(LooperMode.Mode.PAUSED)
class AionMediaAudioPurposeTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val audio get() = app.getSystemService(AudioManager::class.java)
    private val controllers = mutableListOf<CarPlayController>()
    private lateinit var edition: MockedStatic<AionIntegration>
    private lateinit var navigationDrivers: MockedConstruction<NativeAionNavigationVolumeDriver>
    private lateinit var nativeDrivers: MockedConstruction<NativeAionVolumeControlDriver>
    private var matchingCar = true
    private var nativeNavigationUnavailable = false

    @Before fun setup() {
        edition = mockStatic(AionIntegration::class.java, Answer { call ->
            when (call.method.name) {
                "enabled" -> true
                "supported" -> matchingCar
                else -> call.callRealMethod()
            }
        })
        AirPlayPersistence.saveDisableMediaKeyAudioFocus(app, false)
        shadowOf(audio).setNextFocusRequestResponse(AudioManager.AUDIOFOCUS_REQUEST_GRANTED)
        navigationDrivers = mockConstruction(NativeAionNavigationVolumeDriver::class.java) { driver, _ ->
            `when`(driver.maximum(11)).thenReturn(10)
            `when`(driver.current(11)).thenReturn(3)
        }
        nativeDrivers = mockConstruction(NativeAionVolumeControlDriver::class.java) { driver, _ ->
            if (nativeNavigationUnavailable) doThrow(UnsupportedOperationException()).`when`(driver).force(11)
        }
    }

    @After fun cleanup() {
        controllers.forEach(CarPlayMediaKeys::detach)
        CarPlayBackgroundSession.clear()
        idle()
        navigationDrivers.close()
        nativeDrivers.close()
        edition.close()
        AirPlayPersistence.saveDisableMediaKeyAudioFocus(app, false)
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()
    private fun request(): AudioFocusRequestCompat? = ReflectionHelpers.getField(CarPlayMediaKeys, "focusRequest")
    private fun session(): MediaSession = ReflectionHelpers.getField(CarPlayMediaKeys, "session")
    private fun listener(request: AudioFocusRequestCompat) =
        ReflectionHelpers.getField<AudioManager.OnAudioFocusChangeListener>(request, "listener")
    private fun controller() = mock(CarPlayController::class.java).also {
        controllers += it
        `when`(it.nowPlayingSnapshot()).thenReturn(CarPlayNowPlaying())
    }
    private fun sink(usage: Int?) = mock(AndroidMediaSink::class.java).also {
        `when`(it.currentVehicleAudioUsage()).thenReturn(usage)
    }
    private fun attach(controller: CarPlayController, sink: AndroidMediaSink) {
        CarPlayBackgroundSession.store(controller, sink, 800, 480, Any(),
            CarPlaySessionDisplay(800, 480, Surface.ROTATION_0, false, false, 800, 480)) {}
        CarPlayMediaKeys.attach(app, controller, sink)
        idle()
        clearInvocations(sink)
    }
    private fun purpose(sink: AndroidMediaSink, usage: Int?) {
        CarPlayMediaKeys.onVehicleAudioUsageChanged(sink, usage)
        idle()
    }

    @Test fun anExternalFocusLossReleasesNativeControlAndMediaCallbacksCannotReacquireIt() {
        val sink = sink(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
        attach(controller(), sink)
        val held = request()!!
        val driver = nativeDrivers.constructed().single()
        clearInvocations(driver)
        listener(held).onAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
        verify(driver).force(-1)
        CarPlayMediaKeys.onMediaAudioChanged(true)
        idle()
        verify(driver, never()).force(11)
        listener(held).onAudioFocusChange(AudioManager.AUDIOFOCUS_GAIN)
        verify(driver, times(2)).force(11)
    }

    @Test fun navigationAndMusicRequestReplacementBeforeReleasingOldFocus() {
        mockConstruction(AudioFocusRequestCompat::class.java) { request, _ ->
            `when`(request.request(audio)).thenReturn(AudioManager.AUDIOFOCUS_REQUEST_GRANTED)
        }.use { requests ->
            val sink = sink(AudioAttributes.USAGE_MEDIA)
            val controller = controller()
            attach(controller, sink)
            purpose(sink, AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
            purpose(sink, AudioAttributes.USAGE_MEDIA)
            val (music, guidance, restored) = requests.constructed()
            val order = inOrder(music, guidance, restored)
            order.verify(music).request(audio)
            order.verify(guidance).request(audio)
            order.verify(music).abandon(audio)
            order.verify(restored).request(audio)
            order.verify(guidance).abandon(audio)
            CarPlayMediaKeys.detach(controller)
            order.verify(restored).abandon(audio)
        }
    }

    @Test fun playingMusicKeepsItsFocusWhileGuidanceOwnsVolumeKeys() {
        val sink = sink(AudioAttributes.USAGE_MEDIA)
        attach(controller(), sink)
        CarPlayMediaKeys.onMediaAudioChanged(true)
        idle()
        val music = request()!!
        val driver = nativeDrivers.constructed().single()
        purpose(sink, AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
        assertSame(music, request())
        verify(driver, times(2)).force(11)
        purpose(sink, AudioAttributes.USAGE_MEDIA)
        assertSame(music, request())
        verify(driver).force(-1)
        purpose(sink, AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
        CarPlayMediaKeys.onMediaAudioChanged(false)
        idle()
        assertEquals(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE, request()!!.attributes.usage)
    }

    @Test fun aCallStillTakesPriorityWhileGuidanceSharesMusicFocus() {
        val sink = sink(AudioAttributes.USAGE_MEDIA)
        attach(controller(), sink)
        CarPlayMediaKeys.onMediaAudioChanged(true)
        idle()
        val music = request()!!
        purpose(sink, AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
        assertSame(music, request())
        purpose(sink, AudioAttributes.USAGE_VOICE_COMMUNICATION)
        assertEquals(AudioAttributes.USAGE_VOICE_COMMUNICATION, request()!!.attributes.usage)
        assertEquals(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT, request()!!.gain)
    }

    @Test fun deniedFocusNeverForcesTheVehicleVolumeTarget() {
        shadowOf(audio).setNextFocusRequestResponse(AudioManager.AUDIOFOCUS_REQUEST_FAILED)
        attach(controller(), sink(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE))
        assertTrue(nativeDrivers.constructed().isEmpty())
        assertFalse(ReflectionHelpers.getField<Boolean>(CarPlayMediaKeys, "focusHeld"))
    }

    @Test fun phoneAndNavigationChangeBothFocusAndMediaSessionVolumePurpose() {
        val sink = sink(AudioAttributes.USAGE_MEDIA)
        attach(controller(), sink)
        assertEquals(AudioAttributes.USAGE_MEDIA, request()!!.attributes.usage)
        val mediaSession = spy(session())
        ReflectionHelpers.setField(CarPlayMediaKeys, "session", mediaSession)
        for ((usage, gain) in listOf(
            AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE to AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK,
            AudioAttributes.USAGE_VOICE_COMMUNICATION to AudioManager.AUDIOFOCUS_GAIN_TRANSIENT,
            AudioAttributes.USAGE_MEDIA to AudioManager.AUDIOFOCUS_GAIN,
        )) {
            clearInvocations(mediaSession)
            purpose(sink, usage)
            assertEquals(usage, request()!!.attributes.usage)
            assertEquals(gain, request()!!.gain)
            val sent = ArgumentCaptor.forClass(AudioAttributes::class.java)
            verify(mediaSession).setPlaybackToLocal(sent.capture())
            assertEquals(usage, sent.value.usage)
            verify(mediaSession, never()).setPlaybackToRemote(any(VolumeProvider::class.java))
        }
        verify(nativeDrivers.constructed().single(), times(2)).force(11)
        verify(nativeDrivers.constructed().single(), times(2)).force(0)
    }

    @Test fun phoneBeforeMusicCreatesItsSessionAndMediaPlayingCannotRevertItsPurpose() {
        val controller = controller()
        val sink = sink(AudioAttributes.USAGE_VOICE_COMMUNICATION)
        attach(controller, sink)
        assertTrue(session().isActive)
        val phoneRequest = request()!!
        CarPlayMediaKeys.onMediaAudioChanged(true)
        CarPlayMediaKeys::class.java.getDeclaredMethod("onIphonePlaying",
            CarPlayController::class.java, Boolean::class.javaPrimitiveType).apply { isAccessible = true }
            .invoke(CarPlayMediaKeys, controller, true)
        idle()
        assertSame(phoneRequest, request())
        assertEquals(AudioAttributes.USAGE_VOICE_COMMUNICATION, request()!!.attributes.usage)
    }

    @Test fun idleReleasesFocusAndCannotBeUndoneByMediaActivityOrOldFocusGain() {
        val sink = sink(AudioAttributes.USAGE_MEDIA)
        attach(controller(), sink)
        val oldRequest = request()!!
        purpose(sink, null)
        CarPlayMediaKeys.onMediaAudioChanged(true)
        idle()
        assertNull(request())
        assertNull(ReflectionHelpers.getField<Any?>(CarPlayMediaKeys, "focusOwner"))
        assertFalse(ReflectionHelpers.getField(CarPlayMediaKeys, "focusHeld"))
        clearInvocations(sink)
        listener(oldRequest).onAudioFocusChange(AudioManager.AUDIOFOCUS_GAIN)
        verify(sink, never()).onMediaAudioFocusChanged(anyInt())
        assertNull(request())
    }

    @Test fun queuedUsageEventsCoalesceAndOldRequestCallbacksCannotTouchTheirReplacement() {
        val sink = sink(AudioAttributes.USAGE_MEDIA)
        attach(controller(), sink)
        val oldListener = listener(request()!!)
        CarPlayMediaKeys.onVehicleAudioUsageChanged(sink, AudioAttributes.USAGE_VOICE_COMMUNICATION)
        CarPlayMediaKeys.onVehicleAudioUsageChanged(sink, AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
        idle()
        assertEquals(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE, request()!!.attributes.usage)
        clearInvocations(sink)
        oldListener.onAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
        oldListener.onAudioFocusChange(AudioManager.AUDIOFOCUS_GAIN)
        verify(sink, never()).onMediaAudioFocusChanged(anyInt())
    }

    @Test fun lateOldSinkUsageCannotReplaceANewControllerPurpose() {
        val oldSink = sink(AudioAttributes.USAGE_MEDIA)
        attach(controller(), oldSink)
        CarPlayMediaKeys.onVehicleAudioUsageChanged(oldSink, AudioAttributes.USAGE_VOICE_COMMUNICATION)
        val currentSink = sink(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
        attach(controller(), currentSink)
        purpose(oldSink, null)
        assertEquals(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE, request()!!.attributes.usage)
    }

    @Test fun aFreshCallbackDuringAttachCannotBeRolledBackByTheInitialSnapshot() {
        val sink = sink(null)
        doAnswer {
            assertFalse(Thread.holdsLock(CarPlayMediaKeys))
            CarPlayMediaKeys.onVehicleAudioUsageChanged(sink, AudioAttributes.USAGE_VOICE_COMMUNICATION)
            AudioAttributes.USAGE_MEDIA
        }.`when`(sink).currentVehicleAudioUsage()
        attach(controller(), sink)
        assertEquals(AudioAttributes.USAGE_VOICE_COMMUNICATION, request()!!.attributes.usage)
    }

    @Test fun nonmatchingFirmwareKeepsTheLegacyFocusDisableOption() {
        matchingCar = false
        AirPlayPersistence.saveDisableMediaKeyAudioFocus(app, true)
        val sink = sink(AudioAttributes.USAGE_VOICE_COMMUNICATION)
        attach(controller(), sink)
        CarPlayMediaKeys.onMediaAudioChanged(true)
        idle()
        assertTrue(session().isActive)
        assertNull(request())
        purpose(sink, AudioAttributes.USAGE_VOICE_COMMUNICATION)
        assertNull(request())
    }

    @Test fun aCallInvalidatesAnAlreadyQueuedNavigationAdjustmentBeforeItsMainThreadApply() {
        nativeNavigationUnavailable = true // Retain the safe v5 volume-provider fallback.
        val sink = sink(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
        attach(controller(), sink)
        val provider = ReflectionHelpers.getField<AionNavigationVolumeProvider>(CarPlayMediaKeys, "navigationVolumeProvider")
        val driver = navigationDrivers.constructed().single()
        provider.onAdjustVolume(AudioManager.ADJUST_RAISE) // Queued first.
        CarPlayMediaKeys.onVehicleAudioUsageChanged(sink, AudioAttributes.USAGE_VOICE_COMMUNICATION)
        idle()
        verify(driver, never()).adjust(anyInt(), anyInt(), anyInt())
        provider.onSetVolumeTo(9)
        idle()
        verify(driver, never()).set(anyInt(), anyInt(), anyInt())
        assertEquals(AudioAttributes.USAGE_VOICE_COMMUNICATION, request()!!.attributes.usage)
    }

    @Test fun aProviderFromAnEarlierPromptCannotControlANewNavigationPromptOrAnIdleSession() {
        nativeNavigationUnavailable = true
        val sink = sink(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
        attach(controller(), sink)
        val old = ReflectionHelpers.getField<AionNavigationVolumeProvider>(CarPlayMediaKeys, "navigationVolumeProvider")
        val firstDriver = navigationDrivers.constructed().single()
        purpose(sink, null)
        purpose(sink, AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
        val current = ReflectionHelpers.getField<AionNavigationVolumeProvider>(CarPlayMediaKeys, "navigationVolumeProvider")
        assertNotSame(old, current)
        old.onAdjustVolume(AudioManager.ADJUST_RAISE)
        idle()
        verify(firstDriver, never()).adjust(anyInt(), anyInt(), anyInt())
        current.onAdjustVolume(AudioManager.ADJUST_LOWER)
        idle()
        verify(navigationDrivers.constructed().last()).adjust(11, AudioManager.ADJUST_LOWER, AudioManager.FLAG_SHOW_UI)
    }

    @Test fun aCallReleasesNativeNavigationImmediatelyAndItsOldRenewalCannotReturn() {
        val sink = sink(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
        attach(controller(), sink)
        val driver = nativeDrivers.constructed().single()
        verify(driver, times(2)).force(11)
        CarPlayMediaKeys.onVehicleAudioUsageChanged(sink, AudioAttributes.USAGE_VOICE_COMMUNICATION)
        verify(driver).force(-1) // Cleanup happens before the queued platform purpose update.
        idle()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(2))
        verify(driver, times(2)).force(11)
        verify(driver, times(2)).force(0)
        assertEquals(AudioAttributes.USAGE_VOICE_COMMUNICATION, request()!!.attributes.usage)
    }
}
