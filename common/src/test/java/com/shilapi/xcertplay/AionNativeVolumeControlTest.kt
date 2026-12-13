package com.shilapi.xcertplay

import org.junit.Assert.*
import org.junit.Test

class AionNativeVolumeControlTest {
    private class Fixture {
        data class Task(val action: () -> Unit, var cancelled: Boolean = false)
        var now = 0L
        var failure: Int? = null
        var unavailable = 0
        val forced = mutableListOf<Int>()
        val tasks = mutableListOf<Task>()
        val control = AionNativeVolumeControl(
            force = { value -> forced += value; if (failure == value) error("refused") },
            schedule = { delay, action ->
                assertEquals(AionNativeVolumeControl.RENEW_MILLIS, delay)
                val task = Task(action); tasks += task
                val cancel: () -> Unit = { task.cancelled = true }; cancel
            },
            unavailable = { unavailable++ },
            nowMillis = { now }, report = {},
        )
        fun tick() { now += AionNativeVolumeControl.RENEW_MILLIS; tasks.last().action() }
    }

    @Test fun navigationSelectsTheNativeStreamOverMusicAndRenewsWithoutChangingUserVolume() {
        val f = Fixture()
        assertTrue(f.control.request(11))
        assertEquals(listOf(11, 11), f.forced)
        f.tick()
        assertEquals(listOf(11, 11, 11, 11), f.forced)
        assertTrue(f.control.request(11))
        assertEquals(4, f.forced.size) // Repeated media callbacks do not create additional timers.
    }

    @Test fun phoneReplacesNavigationAndAnAlreadyQueuedRenewCannotStealItBack() {
        val f = Fixture()
        f.control.request(11)
        val old = f.tasks.last()
        f.control.release() // New purpose is published before the main-thread request.
        assertTrue(old.cancelled)
        f.control.request(0)
        old.action()
        assertEquals(listOf(11, 11, -1, 0, 0), f.forced)
        assertEquals(1, f.tasks.size) // Phone already has a correct local volume mapping; no renewal loop.
    }

    @Test fun idleAndCloseReleaseAndIgnoreLateCallbacks() {
        val f = Fixture()
        f.control.request(11)
        val old = f.tasks.last()
        f.control.request(null)
        old.action()
        assertEquals(listOf(11, 11, -1), f.forced)
        f.control.request(0)
        f.control.close()
        assertEquals(-1, f.forced.last())
        assertFalse(f.control.request(11))
    }

    @Test fun aReflectionFailureReleasesAnyPartialRequestAndFallsBackOnce() {
        val f = Fixture().apply { failure = 11 }
        assertFalse(f.control.request(11))
        assertEquals(listOf(11, -1), f.forced)
        assertEquals(1, f.unavailable)
        assertFalse(f.control.request(11))
        assertEquals(1, f.unavailable)
        f.control.request(null)
        f.failure = null
        assertTrue(f.control.request(11))
    }

    @Test fun aLostEndEventCannotKeepNavigationForcedForever() {
        val f = Fixture()
        f.control.request(11)
        repeat((AionNativeVolumeControl.MAX_NAVIGATION_HOLD_MILLIS / AionNativeVolumeControl.RENEW_MILLIS).toInt()) { f.tick() }
        assertEquals(-1, f.forced.last())
        assertEquals(1, f.unavailable)
        assertFalse(f.control.request(11))
        f.control.release()
        assertTrue(f.control.request(11))
    }

    @Test fun realDuckHeartbeatsExtendTheLeaseButOrdinarySessionUpdatesDoNot() {
        val f = Fixture()
        f.control.request(11)
        repeat(20) { f.tick() }
        f.control.navigationHeartbeat()
        repeat(20) { f.control.request(11); f.tick() }
        assertEquals(0, f.unavailable)
        repeat(15) { f.tick() }
        assertEquals(1, f.unavailable)
        assertEquals(-1, f.forced.last())
        f.control.navigationHeartbeat() // A fresh real duck after the missed-end watchdog can start a new lease.
        assertTrue(f.control.request(11))
    }
}
