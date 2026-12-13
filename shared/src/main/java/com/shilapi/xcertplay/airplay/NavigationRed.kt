package com.shilapi.xcertplay.airplay

import org.concentus.OpusPacketInfo

/** One previous Opus block per navigation packet. Scoped to one SETUP and its receive thread. */
internal class NavigationRed(private val clock: Int, private val disable: () -> Unit) {
    data class Output(val current: ByteArray, val previous: ByteArray? = null, val offset: Int = 0)
    private var lastSeq: Int? = null
    private var lastTime = 0
    private var failures = 0
    private var mode: Mode? = null
    private enum class Mode { RED_AAD, RED, PLAIN }
    var recovered = 0; private set
    var blocks = 0; private set
    var errors = 0; private set
    fun summary() = "mode=$mode blocks=$blocks recovered=$recovered errors=$errors"

    fun failed() {
        errors++
        if (++failures == 4) disable()
    }

    fun open(key: ByteArray, wire: ByteArray, nonce: ByteArray, sample: Int): Output {
        val seq = ((wire[2].toInt() and 255) shl 8) or (wire[3].toInt() and 255)
        val end = wire.size - 8
        val header = if (wire[12] < 0) 5 else 1
        fun decrypt(layout: Mode): ByteArray {
            val dataStart = if (layout == Mode.PLAIN) 12 else 12 + header
            val aadEnd = if (layout == Mode.RED_AAD) dataStart else 12
            return AirPlayCrypto.chachaOpen(key, nonce, wire.copyOfRange(dataStart, end), wire.copyOfRange(4, aadEnd))
        }
        val selected = mode
        val plain = if (selected != null) decrypt(selected) else {
            // Pin only a layout that passes the authentication tag. A peer may ignore the request.
            Mode.entries.firstNotNullOfOrNull { layout ->
                try { decrypt(layout).also { mode = layout } } catch (_: Exception) { null }
            } ?: throw IllegalArgumentException("Unrecognized authenticated navigation framing")
        }
        failures = 0
        if (mode == Mode.PLAIN) return Output(plain)
        val delta = lastSeq?.let { (seq - it) and 65535 } ?: 1
        val result = if (header == 1) Output(plain) else {
            // RFC 2198: 14-bit timestamp offset, 10-bit length, one final primary header.
            require(wire[16] >= 0)
            val offset = ((wire[13].toInt() and 255) shl 6) or ((wire[14].toInt() and 255) ushr 2)
            val length = ((wire[14].toInt() and 3) shl 8) or (wire[15].toInt() and 255)
            require(length in 0 until plain.size)
            val current = plain.copyOfRange(length, plain.size)
            if (length > 0) blocks++
            val repair = length > 0 && delta in 2..7 && offset == clock / 50 &&
                sample - lastTime == delta * offset && runCatching {
                    OpusPacketInfo.getNumSamples(plain, 0, length, 48_000) == 960
                }.getOrDefault(false)
            if (repair) {
                recovered++
                val prev = wire.copyOf(12) + plain.copyOf(length)
                prev[1] = (wire[12].toInt() and 127).toByte()
                prev[2] = ((seq - 1) ushr 8).toByte()
                prev[3] = (seq - 1).toByte()
                for (i in 0..3) prev[4 + i] = ((sample - offset) ushr (24 - 8 * i)).toByte()
                Output(current, prev, offset)
            } else Output(current)
        }
        if (delta in 1..32767) { lastSeq = seq; lastTime = sample }
        return result
    }
}
