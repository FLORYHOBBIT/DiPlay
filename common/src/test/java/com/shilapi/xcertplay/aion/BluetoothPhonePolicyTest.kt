package com.shilapi.xcertplay.aion

import org.junit.Assert.*
import org.junit.Test

class BluetoothPhonePolicyTest {
    @Test fun telephoneDisconnectRequiresExplicitEnableConnectedCarPlayAndNoCall() {
        for (enabled in listOf(false, true)) for (ready in listOf(false, true))
            for (calling in listOf(false, true)) for (phone in -1..3)
                assertEquals(enabled && ready && !calling && phone == 2,
                    BluetoothRule.shouldDisconnectPhone(enabled, ready, calling, phone))
    }
}
