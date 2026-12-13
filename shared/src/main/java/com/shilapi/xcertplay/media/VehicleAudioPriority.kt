package com.shilapi.xcertplay.media

import com.shilapi.xcertplay.hud.CarPlayCallState
import com.shilapi.xcertplay.iap2.body.Iap2BodyReader
import com.shilapi.xcertplay.iap2.wire.Iap2Frame

/** App-local priority only. It never changes the driver's stream volumes or sends play commands. */
internal class VehicleAudioPriority<T>(
    private val schedule: (Long, () -> Unit) -> (() -> Unit),
    private val apply: (T, State) -> Unit,
    private val report: (String) -> Unit = {},
    private val onChannelChanged: (AudioChannel?) -> Unit = {},
    private val pendingNavigationMillis: (T) -> Long = { 0L },
    private val nowMillis: () -> Long = { System.nanoTime() / 1_000_000L },
) {
    data class State(val pausedForCall: Boolean, val gain: Float)
    private val tracks = LinkedHashMap<T, AudioChannel>()
    private val calls = mutableSetOf<String>()
    private var callActive = false
    private var navigationDucked = false
    private var navigationEpoch = 0L
    private var cancelNavigation: (() -> Unit)? = null
    private var closed = false
    private var publishedChannel: AudioChannel? = null
    private var navigationMusicGain = DUCK_GAIN
    private var tailStarted: Long? = null
    private var recoveryGain = 1f

    @Synchronized fun setNavigationMusicPercent(percent: Int) {
        if (closed) return
        navigationMusicGain = percent.coerceIn(0, 100) / 100f
        publish()
    }

    @Synchronized fun register(track: T, channel: AudioChannel) {
        if (closed) return
        tracks[track] = channel
        publish()
    }

    @Synchronized fun remove(track: T) { tracks.remove(track); publish() }

    @Synchronized fun voiceBusy() = closed || callActive || tracks.containsValue(AudioChannel.PHONE) ||
        tracks.containsValue(AudioChannel.ASSISTANT)

    @Synchronized fun onCallFrame(frame: Iap2Frame) {
        if (closed || frame.messageId != CarPlayCallState.CALL_STATE_UPDATE) return
        val body = runCatching { Iap2BodyReader.of(frame) }.getOrNull() ?: return
        val status = runCatching { body.optionalU8(2) }.getOrNull() ?: return
        val id = runCatching {
            body.optionalString(4)?.takeIf { it.isNotBlank() }
                ?: body.optionalString(0).orEmpty()
        }.getOrNull() ?: return
        when (status) {
            0 -> calls.remove(id)
            in 1..6 -> calls.add(id) // Disconnecting is still a call until confirmed disconnected.
            else -> return
        }
        val active = calls.isNotEmpty()
        if (active == callActive) return
        callActive = active
        report("Audio: AION call priority active=$active source=iap2")
        publish()
    }

    @Synchronized fun onNavigationDuck(ducked: Boolean) {
        if (closed) return
        // A duplicate unduck must neither extend the tail nor cancel an ongoing fade.
        if (!ducked && (!navigationDucked || tailStarted != null)) return
        cancelNavigation?.invoke()
        cancelNavigation = null
        val epoch = ++navigationEpoch
        if (ducked) {
            tailStarted = null
            recoveryGain = 1f
            if (!navigationDucked) {
                navigationDucked = true
                report("Audio: AION navigation duck active=true")
                publish()
            } else {
                // Back-to-back prompts can keep NAV selected longer than one watchdog window.
                // Refresh only for a real duck event, never while PHONE/ASSISTANT owns the route.
                publishChannel(navigationHeartbeat = true)
            }
            cancelNavigation = schedule(NAVIGATION_TIMEOUT_MILLIS) { releaseNavigation(epoch) }
        } else if (navigationDucked) {
            tailStarted = nowMillis()
            cancelNavigation = schedule(NAVIGATION_TAIL_MILLIS) { releaseNavigation(epoch) }
        }
    }

    @Synchronized private fun releaseNavigation(epoch: Long) {
        if (closed || epoch != navigationEpoch || !navigationDucked) return
        val elapsed = tailStarted?.let { nowMillis() - it }
        val pending = tracks.entries.maxOfOrNull { (track, channel) ->
            if (channel == AudioChannel.NAVIGATION) pendingNavigationMillis(track) else 0L
        } ?: 0L
        val inCall = callActive || tracks.containsValue(AudioChannel.PHONE)
        if (!inCall && elapsed != null && elapsed < MAX_TAIL_MS && pending > 0L) {
            val delay = minOf(pending.coerceIn(20L, 80L), MAX_TAIL_MS - elapsed)
            cancelNavigation = schedule(delay) { releaseNavigation(epoch) }
            return
        }
        cancelNavigation = null
        tailStarted = null
        navigationDucked = false
        val reason = if (elapsed == null) "timeout" else "unduck"
        recoveryGain = if (!inCall && tracks.containsValue(AudioChannel.MEDIA)) navigationMusicGain else 1f
        report("Audio: AION navigation duck active=false reason=$reason tailMs=$elapsed pendingMs=$pending gain=$recoveryGain")
        // Queue the focus handoff first. Keep the old level until the first fade tick.
        publish()
        if (recoveryGain < 1f) scheduleRecovery(epoch, recoveryGain, 1)
    }

    private fun scheduleRecovery(epoch: Long, start: Float, step: Int) {
        cancelNavigation = schedule(FADE_STEP_MS) {
            synchronized(this) {
                if (closed || epoch != navigationEpoch) return@synchronized
                val t = step.toFloat() / FADE_STEPS
                recoveryGain = if (step == FADE_STEPS) 1f else start + (1f - start) * t * t * (3f - 2f * t)
                tracks.forEach { (track, channel) ->
                    if (channel == AudioChannel.MEDIA) apply(track, state(channel))
                }
                cancelNavigation = null
                if (step < FADE_STEPS) scheduleRecovery(epoch, start, step + 1)
            }
        }
    }

    @Synchronized fun close() {
        closed = true
        navigationEpoch++
        cancelNavigation?.invoke()
        cancelNavigation = null
        tracks.clear()
        calls.clear()
        publishChannel()
    }

    private fun state(channel: AudioChannel): State = when {
        (callActive || tracks.containsValue(AudioChannel.PHONE)) &&
            channel in setOf(AudioChannel.MEDIA, AudioChannel.NAVIGATION) -> State(true, 0f)
        navigationDucked && channel == AudioChannel.MEDIA -> State(false, navigationMusicGain)
        channel == AudioChannel.MEDIA -> State(false, recoveryGain)
        else -> State(false, 1f)
    }

    private fun publish() {
        tracks.forEach { (track, channel) -> apply(track, state(channel)) }
        publishChannel()
    }

    private fun publishChannel(navigationHeartbeat: Boolean = false) {
        val channel = when {
            closed -> null
            tracks.containsValue(AudioChannel.PHONE) -> AudioChannel.PHONE
            // Native HFP owns its own call focus. Do not compete with it just because iAP2 reports a call.
            callActive -> null
            tracks.containsValue(AudioChannel.ASSISTANT) -> AudioChannel.ASSISTANT
            navigationDucked -> AudioChannel.NAVIGATION
            tracks.containsValue(AudioChannel.MEDIA) -> AudioChannel.MEDIA
            else -> null
        }
        if (channel == publishedChannel) {
            if (navigationHeartbeat && channel == AudioChannel.NAVIGATION) onChannelChanged(channel)
            return
        }
        publishedChannel = channel
        onChannelChanged(channel)
    }

    companion object {
        const val DUCK_GAIN = 0.2f
        const val NAVIGATION_TAIL_MILLIS = 1_000L
        const val MAX_TAIL_MS = 2_400L
        const val FADE_STEP_MS = 20L
        const val FADE_STEPS = 20
        const val NAVIGATION_TIMEOUT_MILLIS = 30_000L
        // Focus and navigation can describe the same duck. Do not attenuate it twice.
        fun combinedGain(focus: Float, priority: Float): Float = minOf(focus, priority).coerceIn(0f, 1f)
    }
}
