package com.shilapi.xcertplay.airplay

/** Intersect a successfully initialized default-rate track with the implemented music formats. */
object EntertainmentAudioCapabilities {
    // These are protocol/decoder capabilities, not a vehicle-specific output preference.
    val supportedSampleRates: List<Int> = listOf(44_100, 48_000)

    // Do not pass AudioTrack.getNativeOutputSampleRate(): JNI failures also return 44100.
    fun sampleRatesForVerifiedOutput(nativeRate: Int?): List<Int> =
        if (nativeRate in supportedSampleRates) listOf(requireNotNull(nativeRate)) else listOf(48_000)
}
