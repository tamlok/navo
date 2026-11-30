package app.naviamp.domain.playback

import kotlin.coroutines.EmptyCoroutineContext
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Runnable

/** Native focus notifications, translated without playback policy by each host. */
enum class PlaybackFocusChange { Gain, TransientLoss, Duck, Loss }

interface PlaybackFocusEffect {
    fun request(onChange: (PlaybackFocusChange) -> Unit): Boolean
    fun abandon()
}

/** Timed OS execution lease and monotonic clock; renewal policy belongs to Core. */
interface PlaybackWakeLockEffect {
    val isHeld: Boolean
    fun nowMillis(): Long
    fun acquire(timeoutMillis: Long)
    fun release()
}

enum class PlaybackFocusOwnership { Released, Held, Interrupted }

enum class PlaybackFocusDiagnosticKind {
    Request, Granted, Denied, Abandon, Gain, Loss, TransientLoss, Duck, Pause, Resume, Volume, PlaybackState,
}

data class PlaybackFocusSnapshot(
    val ownership: PlaybackFocusOwnership,
    val playing: Boolean,
    val resumePending: Boolean,
    val ducked: Boolean,
)

/** A serialized handling decision, not a timestamp or thread from native callback receipt. */
data class PlaybackFocusDiagnosticEvent(
    val kind: PlaybackFocusDiagnosticKind,
    val snapshot: PlaybackFocusSnapshot,
    val ignored: Boolean = false,
    val volumeFactor: Float? = null,
)

fun interface PlaybackFocusDiagnosticSink {
    fun record(event: PlaybackFocusDiagnosticEvent)
}

internal class PlaybackFocusController(
    private val focus: PlaybackFocusEffect,
    private val wakeLock: PlaybackWakeLockEffect,
    private val pause: () -> Unit,
    private val resume: () -> Unit,
    private val outputVolumeFactor: (Float) -> Unit,
    /** Reports asynchronous effect failures; the host reporter must not throw. */
    private val onFailure: (Throwable) -> Unit,
    private val diagnostics: PlaybackFocusDiagnosticSink? = null,
    private val callbackDispatcher: CoroutineDispatcher = Dispatchers.Default,
) {
    private val lock = SynchronizedObject()
    private val commands = ArrayDeque<Actions.() -> Unit>()
    private var active = false
    private val actions = Actions()
    private val progressCommand: Actions.() -> Unit = { onProgress() }
    private val drainTask = Runnable {
        try {
            drain()
        } catch (failure: Throwable) {
            onFailure(failure)
        }
    }

    private var ownership = PlaybackFocusOwnership.Released
    private var generation = 0L
    private var playing = false
    private var playbackWanted = false
    private var resumePending = false
    private var ducked = false
    private var acquiredAtMillis = 0L

    /**
     * The receiver must not escape this internal scope. A whole transport operation, including its
     * native effect, belongs here. Contended/reentrant calls enqueue and return without waiting.
     */
    fun control(command: Actions.() -> Unit) {
        if (enqueue(command)) drain()
    }

    /** Native callbacks never run effects on their callback stack or wait for an active drainer. */
    fun post(command: Actions.() -> Unit) {
        if (!enqueue(command)) return
        try {
            callbackDispatcher.dispatch(EmptyCoroutineContext, drainTask)
        } catch (failure: Throwable) {
            // A rejected test/host dispatcher must not leave the retained queue marked active.
            // The production shared Default dispatcher cannot be closed by this controller.
            synchronized(lock) { active = false }
            throw failure
        }
    }

    fun userPaused() = control { userPaused() }
    fun userStopped() = control { userStopped() }
    fun onPlaybackState(state: PlaybackState) = post { onPlaybackState(state) }
    fun onProgress() = post(progressCommand)

    internal inner class Actions internal constructor() {
        fun requestPlayback(): Boolean = requestPlaybackNow()

        /** Retain the request and its duck, but cancel any automatic resume. */
        fun userPaused(effect: () -> Unit = pause) {
            playing = false
            playbackWanted = false
            resumePending = false
            wakeLock.release()
            emit(PlaybackFocusDiagnosticKind.Pause)
            effect()
        }

        fun userStopped(effect: () -> Unit = {}) {
            releaseFocus()
            effect()
        }

        fun resumePlayback(effect: () -> Unit = resume) {
            emit(PlaybackFocusDiagnosticKind.Resume)
            effect()
        }

        fun onPlaybackState(state: PlaybackState) = playbackStateNow(state)
        fun onProgress() = progressNow()
    }

    private fun enqueue(command: Actions.() -> Unit): Boolean = synchronized(lock) {
        commands.addLast(command)
        if (active) false else {
            active = true
            true
        }
    }

    private fun drain() {
        var failure: Throwable? = null
        while (true) {
            val command = synchronized(lock) {
                if (commands.isEmpty()) {
                    active = false
                    null
                } else commands.removeFirst()
            } ?: break
            try {
                command(actions)
            } catch (error: Throwable) {
                // Still honor queued Stop/Pause commands, then report to the owning caller/pump.
                if (failure == null) failure = error
                else if (failure !== error) failure.addSuppressed(error)
            }
        }
        failure?.let { throw it }
    }

    private fun requestPlaybackNow(): Boolean {
        resumePending = false
        if (ownership == PlaybackFocusOwnership.Held) {
            playbackWanted = true
            return true
        }
        val request = FocusRequest(++generation)
        try {
            emit(PlaybackFocusDiagnosticKind.Request)
            val granted = focus.request { change ->
                val captured = synchronized(lock) {
                    if (request.requesting) {
                        request.changes.addLast(change)
                        true
                    } else false
                }
                if (!captured) post { focusChanged(request.generation, change) }
            }
            playbackWanted = granted
            ownership = if (granted) PlaybackFocusOwnership.Held else PlaybackFocusOwnership.Released
            if (granted) restoreVolume() else {
                playing = false
                wakeLock.release()
            }
            emit(if (granted) PlaybackFocusDiagnosticKind.Granted else PlaybackFocusDiagnosticKind.Denied)
            // A listener can run before request() returns, even on another thread. Apply those facts
            // before admitting native playback, without ever holding the monitor across an effect.
            while (true) {
                val change = synchronized(lock) {
                    if (request.changes.isEmpty()) {
                        request.requesting = false
                        null
                    } else request.changes.removeFirst()
                } ?: break
                focusChanged(request.generation, change)
            }
            return granted && ownership == PlaybackFocusOwnership.Held
        } catch (failure: Throwable) {
            generation++
            ownership = PlaybackFocusOwnership.Released
            playing = false
            playbackWanted = false
            resumePending = false
            throw failure
        } finally {
            synchronized(lock) {
                request.requesting = false
                // Preserve pending notifications as stale diagnostic facts even if a native effect
                // failed. Future notifications must use the ordinary pump, never a closed inbox.
                while (request.changes.isNotEmpty()) {
                    val change = request.changes.removeFirst()
                    commands.addLast { focusChanged(request.generation, change) }
                }
            }
        }
    }

    private fun playbackStateNow(state: PlaybackState) {
        playing = state == PlaybackState.Playing && playbackWanted && ownership == PlaybackFocusOwnership.Held
        when (state) {
            PlaybackState.Playing -> if (playing) {
                if (!wakeLock.isHeld) acquireWakeLock()
            } else {
                // A native start already in flight must not undo an explicit pause or true loss.
                if (playbackWanted && ownership == PlaybackFocusOwnership.Interrupted) resumePending = true
                emit(PlaybackFocusDiagnosticKind.Pause)
                pause()
                wakeLock.release()
            }
            PlaybackState.Paused -> wakeLock.release()
            PlaybackState.Stopped, PlaybackState.Finished, is PlaybackState.Error -> releaseFocus()
            PlaybackState.Idle, PlaybackState.Loading -> Unit
        }
        emit(PlaybackFocusDiagnosticKind.PlaybackState)
    }

    private fun progressNow() {
        if (!playing) return
        if (!wakeLock.isHeld) {
            acquireWakeLock()
        } else if (wakeLock.nowMillis() - acquiredAtMillis >= WakeLockRenewalMillis) {
            wakeLock.release()
            acquireWakeLock()
        }
    }

    private fun focusChanged(callbackGeneration: Long, change: PlaybackFocusChange) {
        val kind = when (change) {
            PlaybackFocusChange.Gain -> PlaybackFocusDiagnosticKind.Gain
            PlaybackFocusChange.TransientLoss -> PlaybackFocusDiagnosticKind.TransientLoss
            PlaybackFocusChange.Duck -> PlaybackFocusDiagnosticKind.Duck
            PlaybackFocusChange.Loss -> PlaybackFocusDiagnosticKind.Loss
        }
        if (callbackGeneration != generation || ownership == PlaybackFocusOwnership.Released) {
            emit(kind, ignored = true)
            return
        }
        when (change) {
            PlaybackFocusChange.Gain -> {
                ownership = PlaybackFocusOwnership.Held
                val shouldResume = resumePending && playbackWanted
                resumePending = false
                emit(kind)
                restoreVolume()
                if (shouldResume) actions.resumePlayback()
            }
            PlaybackFocusChange.TransientLoss -> {
                ownership = PlaybackFocusOwnership.Interrupted
                val shouldPause = playing
                resumePending = resumePending || playing
                playing = false
                emit(kind)
                wakeLock.release()
                if (shouldPause) {
                    emit(PlaybackFocusDiagnosticKind.Pause)
                    pause()
                }
            }
            PlaybackFocusChange.Duck -> {
                val changed = !ducked
                ducked = true
                emit(kind)
                if (changed) changeVolume(0.25f)
            }
            PlaybackFocusChange.Loss -> {
                ownership = PlaybackFocusOwnership.Released
                generation++
                playing = false
                playbackWanted = false
                resumePending = false
                emit(kind)
                restoreVolume()
                emit(PlaybackFocusDiagnosticKind.Pause)
                pause()
                abandon()
                wakeLock.release()
            }
        }
    }

    private fun releaseFocus() {
        ownership = PlaybackFocusOwnership.Released
        generation++
        playing = false
        playbackWanted = false
        resumePending = false
        restoreVolume()
        abandon()
        wakeLock.release()
    }

    private fun abandon() {
        emit(PlaybackFocusDiagnosticKind.Abandon)
        focus.abandon()
    }

    private fun restoreVolume() {
        if (!ducked) return
        ducked = false
        changeVolume(1f)
    }

    private fun changeVolume(factor: Float) {
        emit(PlaybackFocusDiagnosticKind.Volume, volumeFactor = factor)
        outputVolumeFactor(factor)
    }

    private fun emit(kind: PlaybackFocusDiagnosticKind, ignored: Boolean = false, volumeFactor: Float = 1f) {
        val sink = diagnostics ?: return
        try {
            sink.record(PlaybackFocusDiagnosticEvent(kind,
                PlaybackFocusSnapshot(ownership, playing, resumePending, ducked), ignored,
                if (kind == PlaybackFocusDiagnosticKind.Volume) volumeFactor else null))
        } catch (failure: Exception) {
            if (failure is CancellationException) throw failure
            // An optional diagnostic export must never interrupt the audio control path.
        }
    }

    private fun acquireWakeLock() {
        wakeLock.acquire(WakeLockTimeoutMillis)
        acquiredAtMillis = wakeLock.nowMillis()
    }

    private class FocusRequest(val generation: Long) {
        var requesting = true
        val changes = ArrayDeque<PlaybackFocusChange>()
    }
}

private const val WakeLockTimeoutMillis = 15 * 60 * 1_000L
private const val WakeLockRenewalMillis = 5 * 60 * 1_000L
