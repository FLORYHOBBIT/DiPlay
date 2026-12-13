package com.shilapi.xcertplay

import android.content.Context
import android.content.Intent
import android.view.Surface
import android.view.View
import android.view.ViewGroup
import android.widget.SeekBar
import android.widget.Switch
import com.shilapi.xcertplay.host.R
import com.shilapi.xcertplay.aion.BluetoothPolicyService
import com.shilapi.xcertplay.media.AndroidMediaSink
import com.shilapi.xcertplay.orchestration.CarPlayController
import com.shilapi.xcertplay.orchestration.MfiTarget
import org.junit.Assert.*
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito
import org.mockito.stubbing.Answer
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [27], qualifiers = "zh-rCN-w1024dp-h600dp")
class AionAudioSettingsTest {
    private val context get() = RuntimeEnvironment.getApplication()
    @After fun cleanup() {
        CarPlayBackgroundSession.clear(); PendingReconnect.clear()
        for (name in listOf("xcertplay_airplay", "aion-edition", "diplay"))
            context.getSharedPreferences(name, Context.MODE_PRIVATE).edit().clear().commit()
    }
    private fun aion(block: () -> Unit) = Mockito.mockStatic(AionIntegration::class.java, Answer { invocation ->
        when (invocation.method.name) { "enabled" -> true; "supported" -> false; else -> invocation.callRealMethod() }
    }).use { block() }

    @Test fun echoControlStartsOnAndDoesNotOverrideTheDriversLaterOffChoice() = aion {
        // The old edition forced AEC on despite this generic preference being false.
        AirPlayPersistence.saveCallEchoCancellation(context, false)
        AionIntegration.initialize(context)
        assertTrue(AirPlayPersistence.loadCallEchoCancellation(context))
        AirPlayPersistence.saveCallEchoCancellation(context, false)
        AionIntegration.initialize(context)
        assertFalse(AirPlayPersistence.loadCallEchoCancellation(context))
    }

    @Test fun genericEditionKeepsItsOptInEchoDefault() {
        assertFalse(AirPlayPersistence.loadCallEchoCancellation(context))
        AionIntegration.initialize(context)
        assertFalse(AirPlayPersistence.loadCallEchoCancellation(context))
    }

    @Test fun audioControlsPersistAndDoNotDisconnectTheRunningSession() = aion {
        AirPlayPersistence.saveMfiTarget(context, MfiTarget.USB_CH341)
        val controller = Robolectric.buildActivity(DiPlayActivity::class.java,
            Intent(context, DiPlayActivity::class.java).putExtra("page", "settings")).setup()
        val screen = controller.get()
        val session = Mockito.mock(CarPlayController::class.java)
        val sink = Mockito.mock(AndroidMediaSink::class.java)
        var stops = 0
        CarPlayBackgroundSession.store(session, sink, 800, 480, Any(),
            CarPlaySessionDisplay(800, 480, Surface.ROTATION_0, false, false, 800, 480)) { stops++ }
        CarPlayBackgroundSession.active = true
        try {
            ReflectionHelpers.setField(screen, "settingsCategory", SettingsCategory.AUDIO)
            ReflectionHelpers.callInstanceMethod<Unit>(screen, "render")
            val echo = descendants(screen.window.decorView).filterIsInstance<Switch>().single {
                it.contentDescription == screen.getString(R.string.settings_aion_call_echo_cancellation)
            }
            assertTrue(echo.isChecked)
            echo.performClick()
            assertFalse(AirPlayPersistence.loadCallEchoCancellation(screen))
            assertTrue(PendingReconnect.isPending(session))
            val music = descendants(screen.window.decorView).filterIsInstance<SeekBar>().single {
                it.contentDescription?.startsWith(screen.getString(R.string.settings_aion_navigation_music)) == true
            }
            assertEquals(50, music.progress)
            music.progress = 75
            // Android sends the save callback when a real drag finishes.
            val listener = org.robolectric.Shadows.shadowOf(music).onSeekBarChangeListener
            listener.onProgressChanged(music, 75, true)
            listener.onStopTrackingTouch(music)
            assertEquals(75, AirPlayPersistence.loadNavigationMusicPercent(screen))
            Mockito.verify(sink).setNavigationMusicPercent(75)
            assertEquals(0, stops)
            assertSame(session, CarPlayBackgroundSession.snapshot()?.controller)
        } finally { CarPlayBackgroundSession.clear(); controller.pause().stop().destroy() }
    }

    @Test fun duckPreferenceDefaultsToHalfAndClampsImportedValues() {
        assertEquals(50, AirPlayPersistence.loadNavigationMusicPercent(context))
        AirPlayPersistence.saveNavigationMusicPercent(context, -5)
        assertEquals(0, AirPlayPersistence.loadNavigationMusicPercent(context))
        AirPlayPersistence.saveNavigationMusicPercent(context, 150)
        assertEquals(100, AirPlayPersistence.loadNavigationMusicPercent(context))
    }

    @Test fun automaticPhoneDisconnectIsOffUntilExplicitlyEnabledAndKeepsMediaPolicy() = aion {
        assertFalse(BluetoothPolicyService.autoPhoneEnabled(context))
        val prefs = context.getSharedPreferences("bluetooth-phone-only", Context.MODE_PRIVATE)
        prefs.edit().putString("address", "02:00:00:00:00:01").putBoolean("enabled", true).commit()
        BluetoothPolicyService.setAutoPhoneEnabled(context, true)
        assertTrue(BluetoothPolicyService.autoPhoneEnabled(context))
        BluetoothPolicyService.setAutoPhoneEnabled(context, false)
        assertFalse(BluetoothPolicyService.autoPhoneEnabled(context))
        assertTrue(prefs.getBoolean("enabled", false))
        prefs.edit().clear().commit()
    }
    private fun descendants(view: View): Sequence<View> = sequence {
        yield(view)
        if (view is ViewGroup) for (i in 0 until view.childCount) yieldAll(descendants(view.getChildAt(i)))
    }
}
