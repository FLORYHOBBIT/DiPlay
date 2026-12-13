package com.shilapi.xcertplay.aion

import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import com.shilapi.xcertplay.AionIntegration

/** Boot and adapter readiness can precede the factory phone connection by many seconds. */
class AionBluetoothReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (!AionIntegration.enabled(context) || !AionIntegration.supported()) return
        val prefs = BluetoothPolicyService.preferences(context)
        val selected = prefs.getString(BluetoothPolicyService.ADDRESS, null)
        val trigger = when (intent.action) {
            BluetoothDevice.ACTION_ACL_CONNECTED -> {
                @Suppress("DEPRECATION")
                val device = intent.getParcelableExtra<BluetoothDevice>(BluetoothDevice.EXTRA_DEVICE) ?: return
                if (!device.address.equals(selected, ignoreCase = true)) return
                "acl"
            }
            Intent.ACTION_BOOT_COMPLETED -> "boot"
            BluetoothAdapter.ACTION_STATE_CHANGED ->
                if (intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, -1) == BluetoothAdapter.STATE_ON) "radio" else null
            Intent.ACTION_MY_PACKAGE_REPLACED -> null
            else -> return
        }
        resume(context)
        if (trigger == null || selected == null || !prefs.getBoolean(BluetoothPolicyService.AUTO_DIPLAY, false)) return
        val now = SystemClock.elapsedRealtime()
        val last = lastLaunch
        if (last != null && last.app === context.applicationContext && last.address.equals(selected, true) &&
            now - last.elapsed in 0L until 15_000L) return
        if (trigger != "acl") {
            // Bond records sometimes arrive after STATE_ON. Leave ACL fallback armed in that case.
            val paired = runCatching {
                val adapter = BluetoothAdapter.getDefaultAdapter()
                adapter != null && adapter.isEnabled && adapter.bondedDevices.any { it.address.equals(selected, true) }
            }.getOrDefault(false)
            if (!paired) return
        }
        if (AionIntegration.startCarPlay(context, selected)) {
            lastLaunch = Launch(context.applicationContext, selected, now)
            android.util.Log.i("AionStartup", "trigger=$trigger uptimeMs=$now")
            prefs.edit().putLong("direct_start_elapsed", now).putString("startup_trigger", trigger)
                .putString(BluetoothPolicyService.LAUNCH_STATUS, "已请求连接所选 iPhone，等待 CarPlay 首帧").apply()
        }
    }

    companion object {
        private data class Launch(val app: Context, val address: String, val elapsed: Long)
        @Volatile private var lastLaunch: Launch? = null
        @JvmStatic fun resume(context: Context) {
            if (!AionIntegration.enabled(context) || !AionIntegration.supported()) return
            runCatching { BluetoothPolicyService.startIfEnabled(context) }.onFailure {
                BluetoothPolicyService.preferences(context).edit().putString(BluetoothPolicyService.STATUS,
                    "蓝牙媒体策略未启动：${it.javaClass.simpleName}").apply()
            }
        }
    }
}
