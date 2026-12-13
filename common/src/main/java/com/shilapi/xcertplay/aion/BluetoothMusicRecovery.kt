package com.shilapi.xcertplay.aion

import android.bluetooth.BluetoothDevice
import android.content.Context
import android.media.AudioManager
import android.os.Handler
import android.os.SystemClock
import android.util.Log
import com.shilapi.xcertplay.CarPlayBackgroundSession
import com.shilapi.xcertplay.airplay.AirPlaySession
import java.lang.ref.WeakReference

/** One attempt for the two profile disconnects. Only the policy service's own accepted
 * requests can arm this, never a spontaneous loss of Bluetooth or a periodic status read. */
internal class BluetoothMusicRecovery(
    context: Context, private val handler: Handler,
) {
    private val audio = context.getSystemService(AudioManager::class.java)
    private val prefs = BluetoothPolicyService.preferences(context)
    private var observed = WeakReference<AirPlaySession>(null)
    private var used = WeakReference<AirPlaySession>(null)
    @Volatile private var cancelled = false

    // The first NowPlaying update can arrive after the first video frame.
    fun waitForPlayback(): Boolean {
        val controller = CarPlayBackgroundSession.snapshot()?.controller ?: return false
        val session = controller.activeAirPlaySession() ?: return false
        if (observed.get() === session || used.get() === session) return false
        observed = WeakReference(session)
        return controller.playingCheckpoint() == null
    }

    fun cancel() { cancelled = true }

    fun disconnect(profiles: BluetoothProfiles, device: BluetoothDevice, phone: Boolean): Boolean {
        val owner = CarPlayBackgroundSession.snapshot()
        val controller = owner?.controller
        val session = controller?.activeAirPlaySession()
        val before = controller?.playingCheckpoint()
        val eligible = owner != null && CarPlayBackgroundSession.active &&
            owner.sink.canResumeVehicleMusic() && audio?.mode == AudioManager.MODE_NORMAL
        val accepted = if (phone) profiles.disconnectPhone(device) else profiles.disconnectMedia(device)
        if (!accepted || !eligible || controller == null || session == null ||
            before == null || used.get() === session) return accepted
        used = WeakReference(session)
        val started = SystemClock.elapsedRealtime()
        val checkPhone = prefs.getBoolean(BluetoothPolicyService.AUTO_PHONE, false)
        val checkMedia = prefs.getBoolean(BluetoothPolicyService.ENABLED, false)
        fun valid() = !cancelled && SystemClock.elapsedRealtime() - started <= WINDOW_MS &&
            CarPlayBackgroundSession.active && CarPlayBackgroundSession.snapshot()?.controller === controller &&
            controller.activeAirPlaySession() === session && owner.sink.canResumeVehicleMusic() &&
            audio?.mode == AudioManager.MODE_NORMAL && device.address == prefs.getString(BluetoothPolicyService.ADDRESS, "") &&
            checkPhone == prefs.getBoolean(BluetoothPolicyService.AUTO_PHONE, false) &&
            checkMedia == prefs.getBoolean(BluetoothPolicyService.ENABLED, false)
        Log.i(TAG, "armed phone=$checkPhone media=$checkMedia")
        handler.postDelayed(object : Runnable {
            private var pausedAt: Long? = null
            private var disconnectedAt: Long? = null
            override fun run() {
                if (!valid()) {
                    Log.i(TAG, "cancelled or expired")
                    return
                }
                val now = SystemClock.elapsedRealtime()
                val disconnected = (!checkPhone || profiles.state(true, device) == 0) &&
                    (!checkMedia || profiles.state(false, device) == 0)
                if (disconnected && disconnectedAt == null) disconnectedAt = now
                if (!disconnected && disconnectedAt != null) return
                if (disconnected && pausedAt == null && now - checkNotNull(disconnectedAt) > PAUSE_WINDOW_MS) return
                if (disconnected && controller.pausedSince(before)) {
                    val first = pausedAt
                    if (first == null) pausedAt = now
                    else if (now - first >= SETTLE_MS) {
                        Log.i(TAG, "confirmed disconnect and pause, queue PLAY elapsedMs=${now - started}")
                        controller.resumeAfterBluetooth(session, before, ::valid)
                        return
                    }
                } else pausedAt = null
                handler.postDelayed(this, POLL_MS)
            }
        }, POLL_MS)
        return true
    }

    private companion object {
        const val TAG = "AionMusicRecovery"
        const val POLL_MS = 250L
        const val SETTLE_MS = 750L
        const val PAUSE_WINDOW_MS = 1_250L
        const val WINDOW_MS = 4_500L
    }
}
