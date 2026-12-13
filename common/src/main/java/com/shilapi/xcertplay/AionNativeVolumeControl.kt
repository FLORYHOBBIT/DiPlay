package com.shilapi.xcertplay

import android.media.AudioManager
import android.os.SystemClock
import android.util.Log
import java.lang.reflect.InvocationTargetException

/** SDK 27's wrapper supplies AudioManager's process-owned Binder death token to AudioService. */
internal class NativeAionVolumeControlDriver(private val manager: AudioManager) {
    private val method by lazy {
        AudioManager::class.java.getMethod("forceVolumeControlStream", Int::class.javaPrimitiveType)
    }

    fun force(stream: Int) {
        try {
            method.invoke(manager, stream)
        } catch (error: InvocationTargetException) {
            throw error.cause ?: error
        }
    }
}

/** Serialized by the media-keys monitor. No user volume is changed by this lease. */
internal class AionNativeVolumeControl(
    private val force: (Int) -> Unit,
    private val schedule: (Long, () -> Unit) -> (() -> Unit),
    private val unavailable: () -> Unit = {},
    private val nowMillis: () -> Long = SystemClock::uptimeMillis,
    private val report: (String) -> Unit = { Log.i("DiPlay-MediaKeys", it) },
) {
    private var stream: Int? = null
    private var blockedStream: Int? = null
    private var timedOut = false
    private var generation = 0L
    private var deadline = 0L
    private var cancel: (() -> Unit)? = null
    private var closed = false

    fun request(target: Int?): Boolean {
        if (closed) return false
        if (target == null) {
            release()
            blockedStream = null
            return true
        }
        require(target == AudioManager.STREAM_VOICE_CALL || target == AionNavigationVolumeProvider.STREAM_NAVIGATION)
        if (blockedStream == target) return false
        if (stream == target) return true
        release()
        stream = target // A partial request must still be released if its second call fails.
        if (!apply(target)) return fail(target, "request")
        report("AION native volume-control requested stream=$target")
        if (target == AionNavigationVolumeProvider.STREAM_NAVIGATION) {
            deadline = nowMillis() + MAX_NAVIGATION_HOLD_MILLIS
            renew(generation)
        }
        return true
    }

    private fun apply(target: Int): Boolean = runCatching {
        // In Android 8.1 the first call sets a hint; the second selects it over active music.
        force(target)
        force(target)
    }.isSuccess

    private fun renew(expected: Long) {
        cancel = schedule(RENEW_MILLIS) {
            if (closed || expected != generation || stream == null) return@schedule
            val target = stream ?: return@schedule
            if (nowMillis() >= deadline) {
                fail(target, "timeout")
            } else if (!apply(target)) {
                fail(target, "renew")
            } else {
                renew(expected)
            }
        }
    }

    private fun fail(target: Int, reason: String): Boolean {
        release()
        blockedStream = target
        timedOut = reason == "timeout"
        report("AION native volume-control unavailable stream=$target reason=$reason; using volume provider fallback")
        unavailable()
        return false
    }

    fun release() {
        generation++
        blockedStream = null
        timedOut = false
        cancel?.invoke()
        cancel = null
        val previous = stream
        stream = null
        if (previous != null) {
            runCatching { force(-1) }.onFailure {
                report("AION native volume-control release failed error=${it.javaClass.simpleName}")
            }
        }
    }

    /** Only a new protocol duck renews the watchdog, never ordinary media-session updates. */
    fun navigationHeartbeat() {
        if (closed) return
        if (stream == AionNavigationVolumeProvider.STREAM_NAVIGATION) {
            deadline = nowMillis() + MAX_NAVIGATION_HOLD_MILLIS
        } else if (blockedStream == AionNavigationVolumeProvider.STREAM_NAVIGATION && timedOut) {
            blockedStream = null
            timedOut = false
        }
    }

    fun close() { release(); closed = true }

    internal companion object {
        const val RENEW_MILLIS = 1_000L
        // The shared prompt policy normally releases after 30 s without another duck request.
        const val MAX_NAVIGATION_HOLD_MILLIS = 35_000L
    }
}
