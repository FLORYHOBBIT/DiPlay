package com.shilapi.xcertplay.airplay

import org.junit.Assert.*
import org.junit.Test

class EntertainmentAudioCapabilitiesTest {
    @Test fun nativeRouteRateDeterminesTheOfferAndDecoderRate() {
        for ((rate, aacBits, pcmMusicBits) in listOf(
            Triple(44_100, 0x400000L, 0xc00L),
            Triple(48_000, 0x800000L, 0xc000L),
        )) {
            val rates = EntertainmentAudioCapabilities.sampleRatesForVerifiedOutput(rate)
            assertEquals(listOf(rate), rates)
            val formats = formats(rates)
            assertEquals(pcmMusicBits, bits(formats, 100) and 0xcc00L)
            for (type in listOf(102, BufferedAudioStream.STREAM_TYPE)) {
                assertEquals(aacBits, bits(formats, type))
                assertEquals(rate, AudioStreamCodec.fromFormatBits(bits(formats, type), 96, "media").sampleRate)
            }
        }
    }

    @Test fun unavailableOrUnsupportedNativeRateKeepsTheOriginal48000Offer() {
        for (nativeRate in listOf(null, 0, -1, 32_000, 96_000)) {
            val rates = EntertainmentAudioCapabilities.sampleRatesForVerifiedOutput(nativeRate)
            assertEquals(listOf(48_000), rates)
            val formats = formats(rates)
            assertEquals(0xc000L, bits(formats, 100) and 0xcc00L)
            assertEquals(0x800000L, bits(formats, 102))
            assertEquals(0x800000L, bits(formats, BufferedAudioStream.STREAM_TYPE))
        }
    }

    @Test fun unsupportedRatesAreNeverSilentlyAdvertisedAs44100() {
        for (rates in listOf(emptyList(), listOf(32_000), listOf(44_100, 96_000))) {
            assertThrows(IllegalArgumentException::class.java) { formats(rates) }
        }
    }

    @Test fun musicRateNeverChangesVoiceNavigationOrMicrophoneOffers() {
        for (microphone in listOf(false, true)) for (opus in listOf(false, true))
            for (speech in listOf(false, true)) for (callRate in listOf(false, true)) {
                val base = AirPlayConfig("test", "02:00:00:00:00:02", "02:00:00:00:00:02", "366.0",
                    main = AirPlayDisplayConfig(1280, 720), microphone = microphone,
                    microphoneOpus = opus, speechWithout8And16Khz = speech,
                    callAtCallRate = callRate, mainBufferedAudio = true)
                fun nonMusic(config: AirPlayConfig) =
                    (AirPlayInfoPlist.build(config)["audioFormats"] as List<*>).map { it as Map<*, *> }
                        .filter { it["audioType"] != "media" }
                val original = nonMusic(base)
                for (rates in listOf(listOf(44_100), listOf(48_000), listOf(44_100, 48_000))) {
                    assertEquals(original, nonMusic(base.copy(entertainmentSampleRates = rates)))
                }
            }
    }

    private fun formats(rates: List<Int>): List<Map<*, *>> {
        val config = AirPlayConfig("test", "02:00:00:00:00:02", "02:00:00:00:00:02", "366.0",
            main = AirPlayDisplayConfig(1280, 720), entertainmentSampleRates = rates, mainBufferedAudio = true)
        return (AirPlayInfoPlist.build(config)["audioFormats"] as List<*>).map { it as Map<*, *> }
    }

    private fun bits(formats: List<Map<*, *>>, type: Int): Long =
        (formats.single { it["type"] == type && it["audioType"] == "media" }["audioOutputFormats"] as Number).toLong()
}
