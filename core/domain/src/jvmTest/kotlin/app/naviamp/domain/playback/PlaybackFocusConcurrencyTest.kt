package app.naviamp.domain.playback

import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

class PlaybackFocusConcurrencyTest {
    @Test fun nativePauseCanJoinAStateCallbackWithoutHoldingTheQueueMonitor() {
        val f = Fixture()
        f.start()
        val nativeCaller = AtomicLong()
        val effectThread = AtomicLong()
        f.beforePause = {
            effectThread.set(Thread.currentThread().id)
            val callbackReturned = CountDownLatch(1)
            val callback = thread(name = "focus-native-state") {
                f.controller.onPlaybackState(PlaybackState.Paused)
                callbackReturned.countDown()
            }
            await(callbackReturned)
            join(callback)
        }
        val caller = thread(name = "focus-native-notification") {
            nativeCaller.set(Thread.currentThread().id)
            f.focus.listener(PlaybackFocusChange.TransientLoss)
        }
        join(caller)
        f.settle()
        assertEquals(listOf("pause"), f.effects.toList())
        assertTrue(effectThread.get() != nativeCaller.get(), "Native notification must not run effects inline")
        assertFalse(f.wake.isHeld)
        f.focus.listener(PlaybackFocusChange.Gain)
        f.settle()
        assertEquals(listOf("pause", "resume"), f.effects.toList())
        assertTrue(f.wake.isHeld)
        assertTrue(f.failures.isEmpty(), f.failures.toString())
    }

    @Test fun contendedUserPauseReturnsAndCancelsAGainQueuedBehindIt() {
        val f = Fixture()
        f.start()
        val pauseEntered = CountDownLatch(1)
        val releasePause = CountDownLatch(1)
        val firstPause = AtomicBoolean(true)
        f.beforePause = {
            if (firstPause.getAndSet(false)) {
                pauseEntered.countDown()
                await(releasePause)
            }
        }
        f.focus.listener(PlaybackFocusChange.TransientLoss)
        await(pauseEntered)
        try {
            enqueueWithoutWaiting { f.controller.userPaused() }
            f.focus.listener(PlaybackFocusChange.Gain)
            f.controller.onProgress()
            assertEquals(listOf("pause"), f.effects.toList())
        } finally {
            releasePause.countDown()
        }
        f.settle()
        assertEquals(listOf("pause", "pause"), f.effects.toList())
        assertFalse(f.wake.isHeld)
        assertTrue(f.failures.isEmpty(), f.failures.toString())
    }

    @Test fun anInFlightGainCannotRunAfterALaterUserPauseOrStop() {
        for (stop in listOf(false, true)) {
            val f = Fixture()
            f.start()
            f.focus.listener(PlaybackFocusChange.TransientLoss)
            f.settle()
            val resumeEntered = CountDownLatch(1)
            val releaseResume = CountDownLatch(1)
            f.beforeResume = {
                resumeEntered.countDown()
                await(releaseResume)
            }
            f.focus.listener(PlaybackFocusChange.Gain)
            await(resumeEntered)
            try {
                enqueueWithoutWaiting {
                    f.controller.control {
                        if (stop) userStopped { f.effects += "stop" } else userPaused()
                    }
                }
            } finally {
                releaseResume.countDown()
            }
            f.settle()
            assertEquals(listOf("pause", "resume", if (stop) "stop" else "pause"), f.effects.take(3))
            assertTrue(f.effects.drop(3).all { it == "pause" }, "Late Playing may only be silenced, never resumed")
            assertFalse(f.wake.isHeld)
            f.focus.listener(PlaybackFocusChange.Gain)
            f.controller.onProgress()
            f.settle()
            assertEquals(1, f.effects.count { it == "resume" })
            assertFalse(f.wake.isHeld)
            assertTrue(f.failures.isEmpty(), f.failures.toString())
        }
    }

    @Test fun crossThreadLossInsideRequestPreventsTheGrantedPlaybackAction() {
        val f = Fixture()
        f.focus.duringRequest = { listener ->
            val callbackReturned = CountDownLatch(1)
            val callback = thread(name = "focus-request-notification") {
                listener(PlaybackFocusChange.Loss)
                callbackReturned.countDown()
            }
            await(callbackReturned)
            join(callback)
        }
        var starts = 0
        f.controller.control { if (requestPlayback()) starts++ }
        f.settle()
        assertEquals(0, starts)
        assertFalse(f.wake.isHeld)
        assertEquals(1, f.focus.abandoned)
        assertTrue(f.failures.isEmpty(), f.failures.toString())
    }

    @Test fun asynchronousNativeFailureIsReportedAndDoesNotStrandStop() {
        val f = Fixture()
        f.start()
        val failure = IllegalStateException("native pause failed")
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val reported = CountDownLatch(1)
        f.onFailure = { reported.countDown() }
        f.beforePause = {
            entered.countDown()
            await(release)
            throw failure
        }
        f.focus.listener(PlaybackFocusChange.TransientLoss)
        await(entered)
        try {
            enqueueWithoutWaiting { f.controller.userStopped() }
        } finally {
            release.countDown()
        }
        await(reported)
        f.settle()
        assertSame(failure, f.failures.single())
        assertFalse(f.wake.isHeld)
        assertEquals(1, f.focus.abandoned)
    }

    private class Fixture {
        val focus = Focus()
        val wake = Wake()
        val effects = Collections.synchronizedList(mutableListOf<String>())
        val failures = Collections.synchronizedList(mutableListOf<Throwable>())
        var beforePause: (() -> Unit)? = null
        var beforeResume: (() -> Unit)? = null
        var onFailure: (() -> Unit)? = null
        val controller: PlaybackFocusController = PlaybackFocusController(focus, wake,
            pause = { paused() },
            resume = { resumed() },
            outputVolumeFactor = { effects += "volume:$it" },
            onFailure = { failures += it; onFailure?.invoke() })

        private fun paused() {
            effects += "pause"
            beforePause?.invoke()
            controller.onPlaybackState(PlaybackState.Paused)
        }

        private fun resumed() {
            effects += "resume"
            beforeResume?.invoke()
            controller.onPlaybackState(PlaybackState.Playing)
        }

        fun start() = controller.control {
            assertTrue(requestPlayback())
            onPlaybackState(PlaybackState.Playing)
        }

        fun settle() {
            val settled = CountDownLatch(1)
            // The second barrier follows any state callback posted by the preceding native effect.
            controller.control { controller.control { settled.countDown() } }
            await(settled)
        }
    }

    private class Focus : PlaybackFocusEffect {
        lateinit var listener: (PlaybackFocusChange) -> Unit
        var duringRequest: (((PlaybackFocusChange) -> Unit) -> Unit)? = null
        var abandoned = 0
        override fun request(onChange: (PlaybackFocusChange) -> Unit): Boolean {
            listener = onChange
            duringRequest?.invoke(onChange)
            return true
        }
        override fun abandon() { abandoned++ }
    }

    private class Wake : PlaybackWakeLockEffect {
        @Volatile override var isHeld = false
        override fun nowMillis() = 0L
        override fun acquire(timeoutMillis: Long) { isHeld = true }
        override fun release() { isHeld = false }
    }

    private companion object {
        fun await(latch: CountDownLatch) = assertTrue(latch.await(2, TimeUnit.SECONDS), "Focus operation timed out")
        fun join(worker: Thread) {
            worker.join(2_000)
            assertFalse(worker.isAlive, "Focus worker did not finish")
        }
        fun enqueueWithoutWaiting(action: () -> Unit) {
            val returned = CountDownLatch(1)
            val worker = thread(name = "focus-user-transport") { action(); returned.countDown() }
            await(returned)
            join(worker)
        }
    }
}
