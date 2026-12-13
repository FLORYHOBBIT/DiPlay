package com.shilapi.xcertplay

import android.content.Intent
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import android.view.ViewGroup
import android.widget.Switch
import android.widget.TextView
import android.widget.LinearLayout
import com.shilapi.xcertplay.host.R
import com.shilapi.xcertplay.orchestration.MfiTarget
import java.io.File
import java.util.Locale
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito
import org.mockito.stubbing.Answer
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class AionAudioSettingsScreenshotsTest {
    @Test fun audioControlsFitCompactFullAndRtlAtLargeFont() {
        Mockito.mockStatic(AionIntegration::class.java, Answer { invocation ->
            when (invocation.method.name) { "enabled" -> true; "supported" -> false; else -> invocation.callRealMethod() }
        }).use {
            for ((name, qualifiers) in listOf("compact-zh" to "zh-rCN-w320dp-h800dp-xhdpi",
                "full-zh" to "zh-rCN-w1000dp-h800dp-xhdpi", "compact-ar" to "ar-w320dp-h800dp-xhdpi")) {
                RuntimeEnvironment.setQualifiers(qualifiers)
                RuntimeEnvironment.setFontScale(1.4f)
                val context = RuntimeEnvironment.getApplication()
                AirPlayPersistence.saveMfiTarget(context, MfiTarget.USB_CH341)
                val controller = Robolectric.buildActivity(DiPlayActivity::class.java,
                    Intent(context, DiPlayActivity::class.java).putExtra("page", "settings")).setup()
                val screen = controller.get()
                try {
                    // Production AION stays Chinese-only. Build the same section directly with
                    // Arabic resources to check the shared row alignment without changing that policy.
                    val locale = Locale.forLanguageTag(if (name.endsWith("ar")) "ar-SA" else "zh-CN")
                    val config = Configuration(screen.resources.configuration).apply {
                        fontScale = 1.4f; setLocale(locale); setLayoutDirection(locale)
                    }
                    @Suppress("DEPRECATION")
                    screen.resources.updateConfiguration(config, screen.resources.displayMetrics)
                    for ((section, title) in listOf(SettingsSection.AUDIO_ROUTING to R.string.settings_aion_call_echo_cancellation,
                        SettingsSection.AION_BLUETOOTH to R.string.settings_aion_auto_phone_disconnect)) {
                    ReflectionHelpers.setField(screen, "settingsSectionFilter", setOf(section))
                    val root = LinearLayout(screen).apply {
                        orientation = LinearLayout.VERTICAL
                        layoutDirection = screen.resources.configuration.layoutDirection
                    }
                    ReflectionHelpers.callInstanceMethod<Unit>(screen, "allSettingsSections",
                        ReflectionHelpers.ClassParameter(LinearLayout::class.java, root))
                    val metrics = screen.resources.displayMetrics
                    root.measure(View.MeasureSpec.makeMeasureSpec(metrics.widthPixels, View.MeasureSpec.EXACTLY),
                        View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
                    root.layout(0, 0, metrics.widthPixels, root.measuredHeight)
                    val echo = descendants(root).filterIsInstance<Switch>().single {
                        it.contentDescription == screen.getString(title)
                    }
                    val card = echo.parent.parent as ViewGroup
                    assertTrue(card.width > 0 && card.width <= metrics.widthPixels)
                    card.measure(View.MeasureSpec.makeMeasureSpec(card.width, View.MeasureSpec.EXACTLY),
                        View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
                    card.layout(0, 0, card.measuredWidth, card.measuredHeight)
                    for (label in descendants(card).filterIsInstance<TextView>()) {
                        val textLayout = label.layout ?: continue
                        for (line in 0 until textLayout.lineCount)
                            assertEquals("truncated: ${label.text}", 0, textLayout.getEllipsisCount(line))
                        if (label is android.widget.Button)
                            assertTrue("clipped vertically: ${label.text}",
                                textLayout.height <= label.height - label.compoundPaddingTop - label.compoundPaddingBottom)
                    }
                    val image = Bitmap.createBitmap(card.width, card.height, Bitmap.Config.ARGB_8888)
                    try {
                        card.draw(Canvas(image))
                        val folder = File("build/reports/aion-call-audio-ui").apply { mkdirs() }
                        File(folder, "$name-${section.name.lowercase()}.png").outputStream().use { stream ->
                            assertTrue(image.compress(Bitmap.CompressFormat.PNG, 100, stream))
                        }
                    } finally { image.recycle() }
                    }
                } finally { controller.pause().stop().destroy() }
            }
        }
        RuntimeEnvironment.setFontScale(1f)
    }
    private fun descendants(view: View): Sequence<View> = sequence {
        yield(view)
        if (view is ViewGroup) for (i in 0 until view.childCount) yieldAll(descendants(view.getChildAt(i)))
    }
}
