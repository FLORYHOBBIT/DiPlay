package com.shilapi.xcertplay.media

import com.shilapi.xcertplay.hud.CarPlayCallState
import com.shilapi.xcertplay.iap2.message.Iap2Messages
import org.junit.Assert.*
import org.junit.Test

class VehicleAudioPriorityTest {
    @Test fun musicDuckCanBeChangedDuringGuidanceWithoutChangingNavigationOrCallPriority() {
        tracks()
        policy.onNavigationDuck(true)
        policy.setNavigationMusicPercent(50)
        assertEquals(VehicleAudioPriority.State(false, .5f), states["music"])
        assertEquals(VehicleAudioPriority.State(false, 1f), states["navigation"])
        policy.setNavigationMusicPercent(100)
        assertEquals(1f, states.getValue("music").gain)
        policy.onCallFrame(call("one", 2))
        policy.setNavigationMusicPercent(75)
        assertTrue(states.getValue("music").pausedForCall)
        assertEquals(0f, states.getValue("music").gain)
        policy.onCallFrame(call("one", 0))
        assertEquals(.75f, states.getValue("music").gain)
        policy.onNavigationDuck(false)
        tasks.last().action()
        assertEquals(.75f, states.getValue("music").gain)
        finishRecovery()
        assertEquals(1f, states.getValue("music").gain)
    }

    @Test fun musicDuckBoundsIncludeMuteAndCannotAmplifyTheMusic() {
        tracks()
        policy.onNavigationDuck(true)
        policy.setNavigationMusicPercent(-1)
        assertEquals(0f, states.getValue("music").gain)
        policy.setNavigationMusicPercent(101)
        assertEquals(1f, states.getValue("music").gain)
    }
    private data class Task(val delay: Long, val action: () -> Unit, var cancelled: Boolean = false)
    private val tasks = mutableListOf<Task>()
    private val states = mutableMapOf<String, VehicleAudioPriority.State>()
    private val events = mutableListOf<Pair<String, VehicleAudioPriority.State>>()
    private val channels = mutableListOf<AudioChannel?>()
    private var now = 0L
    private var pending = 0L
    private val policy = VehicleAudioPriority<String>(
        schedule = { delay, action ->
            val task = Task(delay, action); tasks += task
            val cancel: () -> Unit = { task.cancelled = true }; cancel
        },
        apply = { track, state -> states[track] = state; events += track to state },
        onChannelChanged = channels::add,
        nowMillis = { now },
        pendingNavigationMillis = { pending },
    )
    private fun tick() {
        val task = tasks.last()
        assertFalse(task.cancelled)
        now += task.delay
        task.action()
    }
    private fun finishRecovery() = repeat(VehicleAudioPriority.FADE_STEPS) { tick() }

    @Test fun longPromptWaitsForPlaybackThenRestoresMonotonically() {
        tracks()
        policy.onNavigationDuck(true)
        policy.onNavigationDuck(false)
        pending = 200
        repeat(8) { tick() }
        assertEquals(AudioChannel.NAVIGATION, channels.last())
        assertEquals(.2f, states.getValue("music").gain)
        pending = 0
        tick()
        assertEquals(AudioChannel.MEDIA, channels.last())
        val started = now
        policy.onNavigationDuck(false)
        repeat(VehicleAudioPriority.FADE_STEPS) {
            val before = states.getValue("music").gain
            tick()
            val after = states.getValue("music").gain
            assertTrue(after > before && after <= 1f && after - before < .07f)
        }
        assertEquals(400L, now - started)
        assertEquals(1f, states.getValue("music").gain)
    }

    @Test fun endlessTailIsBoundedAndNewPromptCancelsPendingFade() {
        tracks()
        pending = 500
        policy.onNavigationDuck(true)
        policy.onNavigationDuck(false)
        repeat(20) { if (channels.last() == AudioChannel.NAVIGATION) tick() }
        assertEquals(VehicleAudioPriority.MAX_TAIL_MS, now)
        tick()
        assertTrue(states.getValue("music").gain > .2f)
        val stale = tasks.last()
        policy.onNavigationDuck(true)
        stale.action()
        assertEquals(.2f, states.getValue("music").gain)
        assertEquals(AudioChannel.NAVIGATION, channels.last())
    }

    @Test fun phoneDuringFadeCannotBeUnmutedByRemainingSteps() {
        tracks()
        policy.onNavigationDuck(true)
        policy.onNavigationDuck(false)
        tick()
        policy.register("phone", AudioChannel.PHONE)
        finishRecovery()
        assertEquals(VehicleAudioPriority.State(true, 0f), states["music"])
        assertEquals(AudioChannel.PHONE, channels.last())
    }
    private fun call(id: String, status: Int) = Iap2Messages.buildRaw(CarPlayCallState.CALL_STATE_UPDATE) {
        u8(2, status); string(4, id)
    }
    private fun tracks() {
        policy.register("music", AudioChannel.MEDIA)
        policy.register("navigation", AudioChannel.NAVIGATION)
    }

    @Test fun guidanceDucksOnlyMusicAndRestoresAfterItsBufferedTail() {
        tracks()
        policy.onNavigationDuck(true)
        assertEquals(VehicleAudioPriority.State(false, 0.2f), states["music"])
        assertEquals(VehicleAudioPriority.State(false, 1f), states["navigation"])
        policy.onNavigationDuck(false)
        assertEquals(0.2f, states.getValue("music").gain)
        assertEquals(VehicleAudioPriority.NAVIGATION_TAIL_MILLIS, tasks.last().delay)
        tasks.last().action()
        finishRecovery()
        assertEquals(VehicleAudioPriority.State(false, 1f), states["music"])
    }

    @Test fun callPreemptsBothOutputsAndAnUnduckCannotResumeThemEarly() {
        tracks()
        policy.onNavigationDuck(true)
        policy.onCallFrame(call("one", 2))
        policy.register("phone", AudioChannel.PHONE)
        assertEquals(VehicleAudioPriority.State(true, 0f), states["music"])
        assertEquals(VehicleAudioPriority.State(true, 0f), states["navigation"])
        assertEquals(VehicleAudioPriority.State(false, 1f), states["phone"])
        policy.onNavigationDuck(false)
        tasks.last().action()
        assertTrue(states.getValue("music").pausedForCall)
        assertTrue(states.getValue("navigation").pausedForCall)
        policy.remove("phone")
        policy.onCallFrame(call("one", 0))
        assertEquals(VehicleAudioPriority.State(false, 1f), states["music"])
        assertEquals(VehicleAudioPriority.State(false, 1f), states["navigation"])
    }

    @Test fun endingOneOfTwoCallsDoesNotResumeOutputAndHeldCallsStillPreempt() {
        tracks()
        policy.onCallFrame(call("one", 4))
        policy.onCallFrame(call("two", 2))
        policy.onCallFrame(call("one", 0))
        assertTrue(states.getValue("music").pausedForCall)
        policy.onCallFrame(call("two", 5))
        assertTrue(states.getValue("navigation").pausedForCall)
        policy.onCallFrame(call("two", 0))
        assertFalse(states.getValue("music").pausedForCall)
    }

    @Test fun callEndsIntoAnOngoingGuidanceDuckInsteadOfFullVolume() {
        tracks()
        policy.onCallFrame(call("one", 1))
        policy.onNavigationDuck(true)
        policy.onCallFrame(call("one", 0))
        assertEquals(VehicleAudioPriority.State(false, 0.2f), states["music"])
        assertEquals(VehicleAudioPriority.State(false, 1f), states["navigation"])
    }

    @Test fun disconnectingDoesNotRestoreMusicBeforeTheCallHasActuallyEnded() {
        tracks()
        policy.onCallFrame(call("one", 4))
        policy.onCallFrame(call("one", 6))
        assertTrue(states.getValue("music").pausedForCall)
        policy.onCallFrame(call("one", 0))
        assertFalse(states.getValue("music").pausedForCall)
    }

    @Test fun unknownOrMissingStatusCannotChangeCallPriority() {
        tracks()
        policy.onCallFrame(call("one", 4))
        policy.onCallFrame(call("one", 255))
        policy.onCallFrame(Iap2Messages.buildRaw(CarPlayCallState.CALL_STATE_UPDATE) { string(4, "one") })
        assertTrue(states.getValue("music").pausedForCall)
        policy.onCallFrame(call("one", 0))
        assertFalse(states.getValue("music").pausedForCall)
    }

    @Test fun newOutputDuringACallStartsPausedAndRemovedOutputIsNeverResumed() {
        policy.onCallFrame(call("one", 4))
        policy.register("late music", AudioChannel.MEDIA)
        assertEquals(VehicleAudioPriority.State(true, 0f), states["late music"])
        policy.remove("late music")
        events.clear()
        policy.onCallFrame(call("one", 0))
        assertTrue(events.isEmpty())
    }

    @Test fun staleTailCannotUnduckANewPromptAndMissingUnduckHasATimeout() {
        tracks()
        policy.onNavigationDuck(true)
        policy.onNavigationDuck(false)
        val stale = tasks.last()
        policy.onNavigationDuck(true)
        stale.action() // Cancellation alone does not prove a callback was not already queued.
        assertEquals(0.2f, states.getValue("music").gain)
        assertEquals(VehicleAudioPriority.NAVIGATION_TIMEOUT_MILLIS, tasks.last().delay)
        tasks.last().action()
        finishRecovery()
        assertEquals(1f, states.getValue("music").gain)
    }

    @Test fun closeIgnoresLateTimersAndCallEvents() {
        tracks(); policy.onNavigationDuck(true)
        val stale = tasks.last()
        policy.close(); events.clear()
        stale.action(); policy.onCallFrame(call("late", 2))
        policy.register("late", AudioChannel.MEDIA)
        assertTrue(events.isEmpty())
    }

    @Test fun focusAndNavigationDuckingComposeWithoutDoubleAttenuation() {
        assertEquals(0.2f, VehicleAudioPriority.combinedGain(0.2f, 0.2f))
        assertEquals(0f, VehicleAudioPriority.combinedGain(0f, 0.2f))
        assertEquals(0f, VehicleAudioPriority.combinedGain(1f, 0f))
        assertEquals(1f, VehicleAudioPriority.combinedGain(1f, 1f))
    }

    @Test fun nativeHfpReleasesOurFocusWhileRealCarplayCallHasPriorityOverNavigationAndMusic() {
        policy.register("music", AudioChannel.MEDIA)
        policy.onNavigationDuck(true)
        policy.onCallFrame(call("native", 4))
        assertNull(channels.last()) // OEM HFP owns phone focus until a CarPlay call track really exists.
        policy.register("call", AudioChannel.PHONE)
        assertEquals(AudioChannel.PHONE, channels.last())
        policy.onNavigationDuck(false)
        tasks.last().action()
        assertEquals(AudioChannel.PHONE, channels.last())
        policy.remove("call")
        assertNull(channels.last())
        policy.onCallFrame(call("native", 0))
        assertEquals(AudioChannel.MEDIA, channels.last())
        policy.remove("music")
        assertNull(channels.last())
    }

    @Test fun promptTailAndOldTimersCannotRollPhoneFocusBackToMusic() {
        policy.register("music", AudioChannel.MEDIA)
        policy.onNavigationDuck(true)
        assertEquals(AudioChannel.NAVIGATION, channels.last())
        policy.onNavigationDuck(false)
        val old = tasks.last()
        policy.register("phone", AudioChannel.PHONE)
        old.action()
        assertEquals(AudioChannel.PHONE, channels.last())
        policy.remove("phone")
        assertEquals(AudioChannel.MEDIA, channels.last())
        policy.close()
        assertNull(channels.last())
    }

    @Test fun realCallAudioPausesOtherOutputsEvenWhenIapCallStatusHasNotArrived() {
        policy.register("music", AudioChannel.MEDIA)
        policy.register("nav", AudioChannel.NAVIGATION)
        policy.register("call", AudioChannel.PHONE)
        assertTrue(states.getValue("music").pausedForCall)
        assertTrue(states.getValue("nav").pausedForCall)
        assertFalse(states.getValue("call").pausedForCall)
        policy.remove("call")
        assertFalse(states.getValue("music").pausedForCall)
        assertFalse(states.getValue("nav").pausedForCall)
    }

    @Test fun callAudioTeardownAndDisconnectedStatusMustBothReleasePriority() {
        policy.register("music", AudioChannel.MEDIA)
        policy.onCallFrame(call("one", 4))
        policy.register("call", AudioChannel.PHONE)
        policy.onCallFrame(call("one", 0))
        assertTrue(states.getValue("music").pausedForCall)
        policy.remove("call")
        assertFalse(states.getValue("music").pausedForCall)
    }

    @Test fun realNavigationDucksRefreshVolumeLeaseButCannotOverrideAPhoneOwner() {
        policy.register("music", AudioChannel.MEDIA)
        policy.onNavigationDuck(true)
        val first = channels.size
        policy.onNavigationDuck(true)
        assertEquals(first + 1, channels.size)
        assertEquals(AudioChannel.NAVIGATION, channels.last())
        policy.register("call", AudioChannel.PHONE)
        val duringCall = channels.size
        policy.onNavigationDuck(true)
        assertEquals(duringCall, channels.size)
        assertEquals(AudioChannel.PHONE, channels.last())
    }
}
