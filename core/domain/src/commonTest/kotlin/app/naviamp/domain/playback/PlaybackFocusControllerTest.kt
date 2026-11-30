package app.naviamp.domain.playback

import kotlin.test.*
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class PlaybackFocusControllerTest {
    @Test fun repeatedTransientLossStillResumesOnce() {
        val f = Fixture()
        f.start()
        f.change(PlaybackFocusChange.TransientLoss)
        f.change(PlaybackFocusChange.TransientLoss)
        assertEquals(1, f.pauses)
        assertFalse(f.wake.isHeld)
        f.change(PlaybackFocusChange.Gain)
        f.change(PlaybackFocusChange.Gain)
        assertEquals(1, f.resumes)
        assertTrue(f.wake.isHeld)
    }

    @Test fun explicitPauseAndTerminalStatesCancelAutomaticResume() {
        for (terminal in listOf(null, PlaybackState.Stopped, PlaybackState.Finished, PlaybackState.Error("offline"))) {
            val f = Fixture()
            f.start()
            f.change(PlaybackFocusChange.TransientLoss)
            if (terminal == null) f.controller.userPaused() else f.state(terminal)
            f.change(PlaybackFocusChange.Gain)
            assertEquals(0, f.resumes)
            assertFalse(f.wake.isHeld)
        }
    }

    @Test fun permanentLossDoesNotResumeAndDuckingRestoresGain() {
        val f = Fixture()
        f.start()
        f.change(PlaybackFocusChange.Duck)
        f.change(PlaybackFocusChange.Gain)
        assertEquals(listOf(0.25f, 1f), f.factors)
        assertEquals(0, f.pauses)
        f.change(PlaybackFocusChange.Duck)
        f.change(PlaybackFocusChange.Loss)
        f.change(PlaybackFocusChange.Gain)
        assertEquals(1, f.pauses)
        assertEquals(0, f.resumes)
        assertEquals(listOf(0.25f, 1f, 0.25f, 1f), f.factors)
        assertTrue(f.focus.abandoned > 0)
    }

    @Test fun deniedFocusAndAlreadyPausedPlaybackNeverAutoResume() {
        val f = Fixture()
        f.focus.granted = false
        assertFalse(f.request())
        assertFalse(f.wake.isHeld)
        f.state(PlaybackState.Paused)
        f.change(PlaybackFocusChange.TransientLoss)
        f.change(PlaybackFocusChange.Gain)
        assertEquals(0, f.resumes)
    }

    @Test fun renewsFiniteLeaseWhilePlaying() {
        val f = Fixture()
        f.start()
        f.wake.now = 299_999
        f.progress()
        assertEquals(1, f.wake.acquisitions)
        f.wake.now = 300_000
        f.progress()
        assertEquals(2, f.wake.acquisitions)
        assertEquals(900_000L, f.wake.timeout)
        f.controller.userPaused()
        f.wake.now = 900_000
        f.progress()
        assertEquals(2, f.wake.acquisitions)
    }

    @Test fun progressReacquiresExpiredLeaseWithoutAnotherPlayingState() {
        val f = Fixture()
        f.start()
        // Model native timeout after progress delivery was suspended past the lease deadline.
        f.wake.now = 900_001
        f.wake.isHeld = false
        f.progress()
        assertTrue(f.wake.isHeld)
        assertEquals(2, f.wake.acquisitions)
        f.wake.now += 299_999
        f.progress()
        assertEquals(2, f.wake.acquisitions)
        f.wake.now += 1
        f.progress()
        assertEquals(3, f.wake.acquisitions)
    }

    @Test fun progressRetriesAnUnsuccessfulNativeAcquisition() {
        val f = Fixture()
        f.wake.granted = false
        f.start()
        assertFalse(f.wake.isHeld)
        f.wake.granted = true
        f.progress()
        assertTrue(f.wake.isHeld)
        assertEquals(2, f.wake.acquisitions)
    }

    @Test fun lateProgressCannotReacquireAfterExplicitPauseOrStop() {
        for (stop in listOf(false, true)) {
            val f = Fixture()
            f.start()
            // The user action precedes the asynchronous engine state publication.
            if (stop) f.controller.userStopped() else f.controller.userPaused()
            f.progress()
            assertFalse(f.wake.isHeld)
            assertEquals(1, f.wake.acquisitions)
            f.change(PlaybackFocusChange.TransientLoss)
            f.change(PlaybackFocusChange.Gain)
            assertEquals(0, f.resumes)
        }
    }

    @Test fun nonPlayingProgressDoesNotAcquireOrRenewLease() {
        for (state in listOf(PlaybackState.Idle, PlaybackState.Loading, PlaybackState.Paused,
            PlaybackState.Stopped, PlaybackState.Finished, PlaybackState.Error("offline"))) {
            val f = Fixture()
            f.start()
            f.state(state)
            f.wake.now = 300_000
            f.progress()
            assertEquals(1, f.wake.acquisitions, "$state must not renew")
            f.wake.isHeld = false
            f.progress()
            assertFalse(f.wake.isHeld, "$state must not reacquire")
        }
    }

    @Test fun explicitPauseAndResumeKeepFocusAndDuckingUntilGain() {
        for (duckBeforePause in listOf(false, true)) {
            val f = Fixture()
            f.start()
            if (duckBeforePause) f.change(PlaybackFocusChange.Duck)
            f.controller.userPaused()
            f.state(PlaybackState.Paused)
            assertEquals(0, f.focus.abandoned)
            assertFalse(f.wake.isHeld)
            if (!duckBeforePause) f.change(PlaybackFocusChange.Duck)
            assertTrue(f.request())
            f.state(PlaybackState.Playing)
            assertEquals(1, f.focus.requests, "Retained focus must not be requested again on resume")
            assertEquals(listOf(0.25f), f.factors, "Resume must not override an ongoing navigation duck")
            assertTrue(f.wake.isHeld)
            f.change(PlaybackFocusChange.Gain)
            assertEquals(listOf(0.25f, 1f), f.factors)
            assertEquals(0, f.resumes, "An explicit resume must not also trigger an automatic one")
        }
    }

    @Test fun explicitStopAndTerminalStatesReleasePreviouslyPausedFocus() {
        for (terminal in listOf(null, PlaybackState.Stopped, PlaybackState.Finished, PlaybackState.Error("offline"))) {
            val f = Fixture()
            f.start()
            f.controller.userPaused()
            assertEquals(0, f.focus.abandoned)
            if (terminal == null) f.controller.userStopped() else f.state(terminal)
            assertEquals(1, f.focus.abandoned)
            assertFalse(f.wake.isHeld)
            f.change(PlaybackFocusChange.Gain)
            assertEquals(0, f.resumes)
        }
    }

    @Test fun explicitResumeAfterTransientLossRequiresANewGrant() {
        val f = Fixture()
        f.start()
        f.change(PlaybackFocusChange.TransientLoss)
        f.controller.userPaused()
        f.focus.granted = false
        assertFalse(f.request())
        assertEquals(2, f.focus.requests)
        assertFalse(f.wake.isHeld)
        f.focus.granted = true
        assertTrue(f.request())
        assertEquals(3, f.focus.requests)
        f.state(PlaybackState.Playing)
        f.change(PlaybackFocusChange.Gain)
        assertEquals(0, f.resumes)
        assertTrue(f.wake.isHeld)
    }

    @Test fun releasedFocusIgnoresLateCallbacksAndRequiresANewRequest() {
        for (permanentLoss in listOf(false, true)) {
            val f = Fixture()
            f.start()
            f.controller.userPaused()
            if (permanentLoss) f.change(PlaybackFocusChange.Loss) else f.controller.userStopped()
            assertTrue(f.focus.abandoned > 0)
            f.change(PlaybackFocusChange.TransientLoss)
            f.change(PlaybackFocusChange.Duck)
            f.change(PlaybackFocusChange.Gain)
            f.progress()
            assertEquals(0, f.resumes)
            assertFalse(f.wake.isHeld)
            assertTrue(f.factors.isEmpty())
            assertTrue(f.request())
            assertEquals(2, f.focus.requests, "Late callbacks must not resurrect abandoned focus")
        }
    }

    @Test fun callbacksDuringRequestAreHandledBeforePlaybackIsAdmitted() {
        for (change in listOf(PlaybackFocusChange.Loss, PlaybackFocusChange.TransientLoss)) {
            val events = mutableListOf<PlaybackFocusDiagnosticEvent>()
            val f = Fixture(PlaybackFocusDiagnosticSink(events::add))
            f.focus.duringRequest = { it(change) }
            assertFalse(f.request())
            assertFalse(f.wake.isHeld)
            assertTrue(events.any { it.kind == PlaybackFocusDiagnosticKind.Granted })
            assertFalse(events.any { it.kind == PlaybackFocusDiagnosticKind.Denied })
            assertTrue(events.any { it.kind == if (change == PlaybackFocusChange.Loss)
                PlaybackFocusDiagnosticKind.Loss else PlaybackFocusDiagnosticKind.TransientLoss })
            f.scheduler.runCurrent()
            assertEquals(0, f.resumes)
        }
    }

    @Test fun requestTimeDuckingAndExplicitResumeWaitForNativeGain() {
        val f = Fixture()
        f.focus.duringRequest = { it(PlaybackFocusChange.Duck) }
        f.start()
        assertEquals(listOf(0.25f), f.factors)
        f.controller.userPaused()
        assertTrue(f.request())
        f.state(PlaybackState.Playing)
        assertEquals(1, f.focus.requests)
        assertEquals(listOf(0.25f), f.factors)
        f.change(PlaybackFocusChange.Gain)
        assertEquals(listOf(0.25f, 1f), f.factors)
    }

    @Test fun oldListenerCannotChangeANewerFocusLease() {
        val events = mutableListOf<PlaybackFocusDiagnosticEvent>()
        val f = Fixture(PlaybackFocusDiagnosticSink(events::add))
        f.start()
        val oldListener = f.focus.listener
        f.controller.userStopped()
        f.start()
        oldListener(PlaybackFocusChange.Loss)
        oldListener(PlaybackFocusChange.Duck)
        oldListener(PlaybackFocusChange.Gain)
        f.scheduler.runCurrent()
        assertEquals(0, f.pauses)
        assertEquals(0, f.resumes)
        assertTrue(f.wake.isHeld)
        assertTrue(f.factors.isEmpty())
        assertTrue(events.takeLast(3).all { it.ignored && it.snapshot.ownership == PlaybackFocusOwnership.Held &&
            it.snapshot.playing && !it.snapshot.ducked })
    }

    @Test fun latePlayingCannotUndoExplicitPauseOrStop() {
        for (stop in listOf(false, true)) {
            val f = Fixture()
            f.start()
            if (stop) f.controller.userStopped() else f.controller.userPaused()
            f.state(PlaybackState.Playing)
            f.progress()
            assertFalse(f.wake.isHeld)
            f.change(PlaybackFocusChange.TransientLoss)
            f.change(PlaybackFocusChange.Gain)
            assertEquals(0, f.resumes)
        }
    }

    @Test fun callbacksAreDispatchedWithoutDependingOnAnotherTransportOrProgress() {
        val f = Fixture()
        f.start()
        f.focus.listener(PlaybackFocusChange.TransientLoss)
        assertEquals(0, f.pauses, "The callback stack must not execute native effects")
        f.scheduler.runCurrent()
        assertEquals(1, f.pauses)
        f.focus.listener(PlaybackFocusChange.Gain)
        assertEquals(0, f.resumes)
        f.scheduler.runCurrent()
        assertEquals(1, f.resumes, "Paused playback has no progress to pump a gain")
    }

    @Test fun diagnosticsDescribeDecisionsAndNeverRecordProgress() {
        val events = mutableListOf<PlaybackFocusDiagnosticEvent>()
        val f = Fixture(PlaybackFocusDiagnosticSink(events::add))
        f.start()
        f.change(PlaybackFocusChange.Duck)
        f.change(PlaybackFocusChange.TransientLoss)
        f.change(PlaybackFocusChange.Gain)
        assertEquals(listOf(PlaybackFocusDiagnosticKind.Request, PlaybackFocusDiagnosticKind.Granted,
            PlaybackFocusDiagnosticKind.PlaybackState, PlaybackFocusDiagnosticKind.Duck,
            PlaybackFocusDiagnosticKind.Volume, PlaybackFocusDiagnosticKind.TransientLoss,
            PlaybackFocusDiagnosticKind.Pause, PlaybackFocusDiagnosticKind.PlaybackState,
            PlaybackFocusDiagnosticKind.Gain, PlaybackFocusDiagnosticKind.Volume,
            PlaybackFocusDiagnosticKind.Resume, PlaybackFocusDiagnosticKind.PlaybackState), events.map { it.kind })
        assertEquals(listOf(0.25f, 1f), events.mapNotNull { it.volumeFactor })
        assertTrue(events.first { it.kind == PlaybackFocusDiagnosticKind.Pause }.snapshot.resumePending)
        assertTrue(events.last().snapshot.playing)
        val size = events.size
        f.progress()
        assertEquals(size, events.size)
        f.controller.userStopped()
        assertEquals(PlaybackFocusOwnership.Released, events.last().snapshot.ownership)
    }

    @Test fun diagnosticFailureDoesNotAffectPlaybackAndNativeFailureDoesNotStrandCommands() {
        val f = Fixture(PlaybackFocusDiagnosticSink { throw IllegalStateException("export unavailable") })
        f.start()
        f.change(PlaybackFocusChange.TransientLoss)
        f.change(PlaybackFocusChange.Gain)
        assertEquals(1, f.resumes)
        assertTrue(f.failures.isEmpty())
        var afterFailure = false
        val failure = IllegalStateException("native effect failed")
        assertSame(failure, assertFailsWith<IllegalStateException> {
            f.controller.control {
                f.controller.control { afterFailure = true }
                throw failure
            }
        })
        assertTrue(afterFailure)
        f.controller.post { throw failure }
        f.controller.control { afterFailure = false }
        f.scheduler.runCurrent()
        assertFalse(afterFailure)
        assertSame(failure, f.failures.single())
        f.controller.userStopped()
        assertFalse(f.wake.isHeld)
    }

    @Test fun failedRequestClosesItsCallbackInboxAndAllowsANewRequest() {
        val events = mutableListOf<PlaybackFocusDiagnosticEvent>()
        val f = Fixture(PlaybackFocusDiagnosticSink(events::add))
        f.focus.duringRequest = {
            it(PlaybackFocusChange.Duck)
            throw IllegalStateException("native request failed")
        }
        assertFailsWith<IllegalStateException> { f.request() }
        assertTrue(events.last().ignored)
        f.focus.listener(PlaybackFocusChange.Gain)
        f.scheduler.runCurrent()
        assertTrue(events.last().ignored)
        assertEquals(PlaybackFocusDiagnosticKind.Gain, events.last().kind)
        f.focus.duringRequest = null
        f.start()
        assertTrue(f.wake.isHeld)
        assertEquals(PlaybackFocusOwnership.Held, events.last().snapshot.ownership)
    }

    private class Fixture(diagnostics: PlaybackFocusDiagnosticSink? = null) {
        val scheduler = TestCoroutineScheduler()
        val failures = mutableListOf<Throwable>()
        val focus = Focus()
        val wake = Wake()
        var pauses = 0
        var resumes = 0
        val factors = mutableListOf<Float>()
        val controller: PlaybackFocusController = PlaybackFocusController(focus, wake,
            pause = { paused() }, resume = { resumed() }, outputVolumeFactor = factors::add,
            onFailure = failures::add, diagnostics = diagnostics, callbackDispatcher = StandardTestDispatcher(scheduler))
        private fun paused() { pauses++; controller.onPlaybackState(PlaybackState.Paused) }
        private fun resumed() { resumes++; controller.onPlaybackState(PlaybackState.Playing) }
        fun request(): Boolean {
            var granted = false
            controller.control { granted = requestPlayback() }
            return granted
        }
        fun state(state: PlaybackState) { controller.onPlaybackState(state); scheduler.runCurrent() }
        fun progress() { controller.onProgress(); scheduler.runCurrent() }
        fun start() { assertTrue(request()); state(PlaybackState.Playing) }
        fun change(change: PlaybackFocusChange) { focus.listener(change); scheduler.runCurrent() }
    }
    private class Focus : PlaybackFocusEffect {
        var granted = true
        var abandoned = 0
        var requests = 0
        lateinit var listener: (PlaybackFocusChange) -> Unit
        var duringRequest: (((PlaybackFocusChange) -> Unit) -> Unit)? = null
        override fun request(onChange: (PlaybackFocusChange) -> Unit): Boolean {
            requests++
            listener = onChange
            duringRequest?.invoke(onChange)
            return granted
        }
        override fun abandon() { abandoned++ }
    }
    private class Wake : PlaybackWakeLockEffect {
        override var isHeld = false
        var granted = true
        var now = 0L
        var timeout = 0L
        var acquisitions = 0
        override fun nowMillis() = now
        override fun acquire(timeoutMillis: Long) { isHeld = granted; timeout = timeoutMillis; acquisitions++ }
        override fun release() { isHeld = false }
    }
}
