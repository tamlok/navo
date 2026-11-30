package app.naviamp.domain.playback

import app.naviamp.domain.bass.*
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.test.*

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class CoreBassPreviewPlaybackTest {
    @Test fun localPreviewUsesTheFileEffectInsteadOfTheNetworkApi() = runTest {
        val bass = PreviewBackend()
        val engine = CoreBassPlaybackEngine(Result.success(bass), PreviewRuntime)
        val states = mutableListOf<PlaybackState>()
        try {
            engine.playPreview(backgroundScope, PlaybackRequest("file://sample.wav"), true, 0, states::add)
            runCurrent()
            assertEquals(PlaybackState.Playing, states.last())
            assertEquals(listOf("sample.wav"), bass.files)
            assertTrue(bass.urls.isEmpty())
        } finally { engine.release() }
        assertEquals(listOf(1), bass.freed)
    }

    @Test fun failedFilePreviewReportsTheNativeErrorWithoutTryingTheUrlApi() = runTest {
        val bass = PreviewBackend(fileFailure = IllegalStateException("file unavailable"))
        val engine = CoreBassPlaybackEngine(Result.success(bass), PreviewRuntime)
        val states = mutableListOf<PlaybackState>()
        try {
            engine.playPreview(backgroundScope, PlaybackRequest("file://sample.wav"), true, 0, states::add)
            runCurrent()
            assertEquals(PlaybackState.Error("file unavailable"), states.last())
            assertEquals(listOf("sample.wav"), bass.files)
            assertTrue(bass.urls.isEmpty())
            assertTrue(bass.freed.isEmpty())
        } finally { engine.release() }
    }

    @Test fun authenticatedRandomAccessTakesPriorityOverTheFileUrlAndRemoteUrlsStayRemote() = runTest {
        val bass = PreviewBackend()
        val engine = CoreBassPlaybackEngine(Result.success(bass), PreviewRuntime)
        val source = object : PlaybackRandomAccessSource {
            override val lengthBytes = 100L
            override suspend fun read(offset: Long, count: Int) = ByteArray(0)
        }
        try {
            engine.playPreview(backgroundScope, PlaybackRequest("file://sample.wav", randomAccess = source), true, 0, {})
            runCurrent()
            assertSame(source, bass.randomAccess.single())
            assertTrue(bass.files.isEmpty())
            assertTrue(bass.urls.isEmpty())
            engine.playPreview(backgroundScope, PlaybackRequest("https://sample.test/preview.opus"), true, 0, {})
            runCurrent()
            assertEquals(listOf("https://sample.test/preview.opus"), bass.urls)
        } finally { engine.release() }
    }

    @Test fun independentPreviewNeverFreesOrReplacesThePausedMainChannel() = runTest {
        val bass = PreviewBackend()
        val engine = CoreBassPlaybackEngine(Result.success(bass), PreviewRuntime)
        val main = mutableListOf<PlaybackState>()
        val preview = mutableListOf<PlaybackState>()
        engine.play(backgroundScope, PlaybackRequest("file://owned"), main::add, {})
        runCurrent()
        engine.pause()
        val original = main.toList()
        engine.playPreview(backgroundScope, PlaybackRequest("https://sample.test/42.mp3"), true, 40, preview::add)
        runCurrent()
        assertEquals(PlaybackState.Playing, preview.last())
        assertEquals(BassActiveState.Paused, bass.states[1])
        assertEquals(BassActiveState.Playing, bass.states[2])
        assertEquals(0.4f, bass.volumes[2])
        engine.pausePreview()
        assertEquals(PlaybackState.Paused, preview.last())
        engine.resumePreview()
        bass.ends.getValue(2)(BassStreamHandle(2)); runCurrent()
        assertEquals(PlaybackState.Finished, preview.last())
        assertEquals(original, main)
        assertEquals(listOf(2), bass.freed)
        assertEquals(0, bass.deviceFrees)
        engine.playPreview(backgroundScope, PlaybackRequest("https://sample.test/43.mp3"), true, 40, preview::add)
        runCurrent()
        engine.resume()
        assertEquals(BassActiveState.Playing, bass.states[1])
        assertTrue(3 in bass.freed)
        engine.release()
        assertEquals(1, bass.deviceFrees)
    }

    @Test fun replacingStoppingAndReleasingPreviewsIgnoreOldEndCallbacks() = runTest {
        val bass = PreviewBackend()
        val engine = CoreBassPlaybackEngine(Result.success(bass), PreviewRuntime)
        val first = mutableListOf<PlaybackState>()
        val second = mutableListOf<PlaybackState>()
        engine.playPreview(backgroundScope, PlaybackRequest("https://sample.test/1.mp3"), true, 50, first::add)
        runCurrent()
        val old = bass.ends.getValue(1)
        engine.playPreview(backgroundScope, PlaybackRequest("https://sample.test/2.mp3"), true, 50, second::add)
        runCurrent()
        old(BassStreamHandle(1)); runCurrent()
        assertEquals(PlaybackState.Playing, second.last())
        engine.release()
        assertEquals(PlaybackState.Stopped, second.last())
        bass.ends.getValue(2)(BassStreamHandle(2)); runCurrent()
        assertEquals(PlaybackState.Stopped, second.last())
        assertEquals(listOf(1, 2), bass.freed)
        assertEquals(1, bass.deviceFrees)
    }

    @Test fun focusInterruptionAndDuckingApplyToThePreviewInsteadOfMainAudio() = runTest {
        val bass = PreviewBackend()
        val focus = PreviewFocus()
        val wake = PreviewWakeLock()
        val engine = FocusedBassPlaybackEngine(bass, PreviewRuntime, focus, wake,
            onFocusFailure = { throw it }, callbackDispatcher = StandardTestDispatcher(testScheduler))
        val states = mutableListOf<PlaybackState>()
        engine.play(backgroundScope, PlaybackRequest("file://owned"), {}, {})
        runCurrent()
        engine.pause()
        engine.playPreview(backgroundScope, PlaybackRequest("https://sample.test/1.mp3"), true, 80, states::add)
        runCurrent()
        testScheduler.advanceTimeBy(1_100)
        runCurrent()
        assertTrue(wake.isHeld)
        assertEquals(BassActiveState.Paused, bass.states[1])
        focus.callback!!(PlaybackFocusChange.TransientLoss)
        runCurrent()
        assertEquals(PlaybackState.Paused, states.last())
        focus.callback!!(PlaybackFocusChange.Gain)
        runCurrent()
        assertEquals(PlaybackState.Playing, states.last())
        focus.callback!!(PlaybackFocusChange.Duck)
        runCurrent()
        assertEquals(0.2f, bass.volumes[2])
        engine.stopPreview()
        assertFalse(wake.isHeld)
        assertEquals(0, bass.deviceFrees)
        engine.release()
    }

    @Test fun focusedEnginePausesRetainFocusButPreviewStopMainStopAndReleaseYieldIt() = runTest {
        val bass = PreviewBackend()
        val focus = PreviewFocus()
        val wake = PreviewWakeLock()
        val engine = FocusedBassPlaybackEngine(bass, PreviewRuntime, focus, wake,
            onFocusFailure = { throw it }, callbackDispatcher = StandardTestDispatcher(testScheduler))
        val main = mutableListOf<PlaybackState>()
        val preview = mutableListOf<PlaybackState>()
        engine.play(backgroundScope, PlaybackRequest("file://owned"), main::add, {})
        runCurrent()
        assertEquals(PlaybackState.Playing, main.last())
        assertTrue(wake.isHeld)
        engine.pause()
        assertEquals(PlaybackState.Paused, main.last())
        assertEquals(BassActiveState.Paused, bass.states[1])
        assertFalse(wake.isHeld)
        assertEquals(0, focus.abandoned)
        engine.stopPreview()
        assertEquals(0, focus.abandoned, "An absent preview must not release the paused main player's focus")
        engine.resume()
        assertEquals(PlaybackState.Playing, main.last())
        assertEquals(BassActiveState.Playing, bass.states[1])
        assertEquals(1, focus.requests)
        engine.pause()

        engine.playPreview(backgroundScope, PlaybackRequest("https://sample.test/1.mp3"), true, 80, preview::add)
        runCurrent()
        engine.pausePreview()
        assertEquals(PlaybackState.Paused, preview.last())
        assertEquals(BassActiveState.Paused, bass.states[2])
        assertFalse(wake.isHeld)
        assertEquals(0, focus.abandoned)
        engine.resumePreview()
        assertEquals(PlaybackState.Playing, preview.last())
        assertTrue(wake.isHeld)
        assertEquals(1, focus.requests)
        engine.stopPreview()
        assertEquals(PlaybackState.Stopped, preview.last())
        assertEquals(BassActiveState.Paused, bass.states[1])
        assertTrue(focus.abandoned > 0)
        assertFalse(wake.isHeld)

        engine.resume()
        assertEquals(2, focus.requests)
        assertEquals(PlaybackState.Playing, main.last())
        val beforeStop = focus.abandoned
        engine.stop()
        assertEquals(PlaybackState.Stopped, main.last())
        assertTrue(focus.abandoned > beforeStop)
        assertFalse(wake.isHeld)
        engine.play(backgroundScope, PlaybackRequest("file://owned"), main::add, {})
        runCurrent()
        assertEquals(PlaybackState.Playing, main.last())
        val beforeRelease = focus.abandoned
        engine.release()
        assertTrue(focus.abandoned > beforeRelease)
        assertFalse(wake.isHeld)
    }

    @Test fun mainTrackTransitionRetiresAudioWithoutStopOrFocusHandoff() = runTest {
        for (finishReplacement in listOf(false, true)) {
            val bass = PreviewBackend()
            val focus = PreviewFocus()
            val wake = PreviewWakeLock()
            val engine = FocusedBassPlaybackEngine(bass, PreviewRuntime, focus, wake,
                onFocusFailure = { throw it }, callbackDispatcher = StandardTestDispatcher(testScheduler))
            val states = mutableListOf<PlaybackState>()
            val progress = mutableListOf<PlaybackProgress>()
            engine.play(backgroundScope, PlaybackRequest("file://first"), states::add, progress::add)
            runCurrent()
            assertEquals(PlaybackState.Playing, states.last())
            val oldEnd = bass.ends.getValue(1)
            states.clear()

            engine.stopForTransition()

            assertEquals(listOf<PlaybackState>(PlaybackState.Loading), states)
            assertEquals(PlaybackProgress.Unknown, progress.last())
            assertTrue(1 in bass.freed, "Outgoing audio must be retired before resolving another track")
            assertEquals(0, focus.abandoned)
            assertTrue(wake.isHeld)
            oldEnd(BassStreamHandle(1))
            runCurrent()
            assertEquals(listOf<PlaybackState>(PlaybackState.Loading), states)
            assertEquals(0, focus.abandoned, "An obsolete end callback must not yield the retained focus")

            if (finishReplacement) {
                engine.play(backgroundScope, PlaybackRequest("file://second"), states::add, progress::add)
                runCurrent()
                assertEquals(PlaybackState.Playing, states.last())
                assertEquals(BassActiveState.Playing, bass.states[2])
                assertFalse(PlaybackState.Stopped in states)
                assertEquals(1, focus.requests)
                assertEquals(0, focus.abandoned)
            }
            engine.stop()
            assertEquals(PlaybackState.Stopped, states.last(), "A real Stop must still end a pending transition")
            assertTrue(focus.abandoned > 0)
            assertFalse(wake.isHeld)
            engine.release()
        }
    }
    @Test fun focusedPreviewReplacementAndMainHandoffIgnoreQueuedRetirement() = runTest {
        val bass = PreviewBackend()
        val focus = PreviewFocus()
        val wake = PreviewWakeLock()
        val engine = FocusedBassPlaybackEngine(bass, PreviewRuntime, focus, wake,
            onFocusFailure = { throw it }, callbackDispatcher = StandardTestDispatcher(testScheduler))
        val first = mutableListOf<PlaybackState>()
        val second = mutableListOf<PlaybackState>()
        val main = mutableListOf<PlaybackState>()
        engine.playPreview(backgroundScope, PlaybackRequest("file://first"), true, 80, first::add)
        runCurrent()
        val oldEnd = bass.ends.getValue(1)
        engine.playPreview(backgroundScope, PlaybackRequest("file://second"), true, 80, second::add)
        runCurrent()
        assertEquals(PlaybackState.Stopped, first.last())
        assertEquals(PlaybackState.Playing, second.last())
        assertEquals(1, focus.abandoned, "Only retirement may abandon, not its queued Stopped state")
        assertTrue(wake.isHeld)
        oldEnd(BassStreamHandle(1))
        runCurrent()
        assertEquals(1, focus.abandoned)
        engine.play(backgroundScope, PlaybackRequest("file://main"), main::add, {})
        runCurrent()
        assertEquals(PlaybackState.Stopped, second.last())
        assertEquals(PlaybackState.Playing, main.last())
        assertEquals(2, focus.abandoned)
        assertEquals(BassActiveState.Playing, bass.states[3])
        assertFalse(3 in bass.freed, "A deferred virtual preview stop must not retire replacement audio")
        engine.release()
        assertTrue(bass.freedBeforeDeviceFree)
    }

    @Test fun newPreviewKeepsDuckingFromRetainedAndRequestTimeFocus() = runTest {
        for (duringRequest in listOf(false, true)) {
            val bass = PreviewBackend()
            val focus = PreviewFocus()
            val wake = PreviewWakeLock()
            val engine = FocusedBassPlaybackEngine(bass, PreviewRuntime, focus, wake,
                onFocusFailure = { throw it }, callbackDispatcher = StandardTestDispatcher(testScheduler))
            if (duringRequest) {
                focus.duringRequest = { it(PlaybackFocusChange.Duck) }
            } else {
                engine.play(backgroundScope, PlaybackRequest("file://main"), {}, {})
                runCurrent()
                engine.pause()
                focus.callback!!(PlaybackFocusChange.Duck)
                runCurrent()
            }
            engine.playPreview(backgroundScope, PlaybackRequest("file://preview"), true, 80, {})
            runCurrent()
            val previewHandle = if (duringRequest) 1 else 2
            assertEquals(0.2f, bass.initialVolumes.getValue(previewHandle))
            assertEquals(0.2f, bass.volumes[previewHandle])
            // Let preview's finite startup polling finish: focus still needs its own callback pump.
            testScheduler.advanceTimeBy(1_100)
            runCurrent()
            focus.callback!!(PlaybackFocusChange.TransientLoss)
            runCurrent()
            assertEquals(BassActiveState.Paused, bass.states[previewHandle])
            focus.callback!!(PlaybackFocusChange.Gain)
            runCurrent()
            assertEquals(BassActiveState.Playing, bass.states[previewHandle])
            assertEquals(0.8f, bass.volumes[previewHandle])
            engine.release()
        }
    }

    @Test fun focusedResumeFailureKeepsTheRegisteredStateAndProgressObservers() = runTest {
        val bass = PreviewBackend()
        val focus = PreviewFocus()
        val wake = PreviewWakeLock()
        val engine = FocusedBassPlaybackEngine(bass, PreviewRuntime, focus, wake,
            onFocusFailure = { throw it }, callbackDispatcher = StandardTestDispatcher(testScheduler))
        val states = mutableListOf<PlaybackState>()
        engine.play(backgroundScope, PlaybackRequest("file://main"), states::add, {})
        runCurrent()
        engine.pause()
        bass.failNextPlay = true
        engine.resume()
        runCurrent()
        assertEquals(PlaybackState.Playing, states.last())
        assertEquals(BassActiveState.Playing, bass.states[2])
        assertTrue(wake.isHeld)
        assertEquals(1, focus.requests)
        focus.callback!!(PlaybackFocusChange.TransientLoss)
        runCurrent()
        assertEquals(PlaybackState.Paused, states.last())
        focus.callback!!(PlaybackFocusChange.Gain)
        runCurrent()
        assertEquals(PlaybackState.Playing, states.last())
        engine.release()
        assertTrue(bass.freedBeforeDeviceFree)
    }

}

private object PreviewRuntime : BassPlaybackEngineRuntime {
    override val workContext = EmptyCoroutineContext
    override fun localFilePath(url: String) = url.removePrefix("file://").takeIf { url.startsWith("file://") }
    override fun nowEpochMillis() = 1_000L
    override fun <T> withPreparedPlaybackLock(block: () -> T) = block()
}

private class PreviewBackend(private val fileFailure: Throwable? = null) : BassAudioBackend {
    private var next = 0
    val states = mutableMapOf<Int, Int>()
    val ends = mutableMapOf<Int, (BassStreamHandle) -> Unit>()
    val volumes = mutableMapOf<Int, Float>()
    val initialVolumes = mutableMapOf<Int, Float>()
    val freed = mutableListOf<Int>()
    var deviceFrees = 0
    var freedBeforeDeviceFree = true
    var failNextPlay = false
    val files = mutableListOf<String>()
    val urls = mutableListOf<String>()
    val randomAccess = mutableListOf<PlaybackRandomAccessSource>()
    override fun init() = Result.success(Unit)
    override fun free(): Result<Unit> {
        freedBeforeDeviceFree = freedBeforeDeviceFree && states.keys.all { it in freed }
        deviceFrees++
        return Result.success(Unit)
    }
    override fun setSampleRateConverterQuality(quality: Int) = Result.success(Unit)
    private fun create() = Result.success(BassStreamHandle(++next))
    override fun createFileStream(path: String): Result<BassStreamHandle> {
        files += path
        return fileFailure?.let { Result.failure(it) } ?: create()
    }
    override fun createUrlStream(url: String): Result<BassStreamHandle> { urls += url; return create() }
    override fun createRandomAccessStream(source: PlaybackRandomAccessSource, decode: Boolean): Result<BassStreamHandle> {
        randomAccess += source
        return create()
    }
    override fun createFileDecodeStream(path: String) = create()
    override fun createUrlDecodeStream(url: String) = create()
    override fun lengthBytes(stream: BassStreamHandle): Long? = null
    override fun readFloatData(stream: BassStreamHandle, buffer: FloatArray) = Result.success(0)
    override fun activeState(stream: BassStreamHandle) = states[stream.value]
    override fun play(stream: BassStreamHandle): Result<Unit> {
        if (failNextPlay) {
            failNextPlay = false
            return Result.failure(IllegalStateException("native resume failed"))
        }
        if (stream.value !in initialVolumes) initialVolumes[stream.value] = volumes[stream.value] ?: 1f
        states[stream.value] = BassActiveState.Playing
        return Result.success(Unit)
    }
    override fun pause(stream: BassStreamHandle): Result<Unit> { states[stream.value] = BassActiveState.Paused; return Result.success(Unit) }
    override fun stop(stream: BassStreamHandle): Result<Unit> { states[stream.value] = BassActiveState.Stopped; return Result.success(Unit) }
    override fun setEndSync(stream: BassStreamHandle, callback: (BassStreamHandle) -> Unit): Result<Int> {
        ends[stream.value] = callback; return Result.success(1)
    }
    override fun setVolume(stream: BassStreamHandle, volume: Float): Result<Unit> { volumes[stream.value] = volume; return Result.success(Unit) }
    override fun freeStream(stream: BassStreamHandle): Result<Unit> { freed += stream.value; return Result.success(Unit) }
}

private class PreviewFocus : PlaybackFocusEffect {
    var callback: ((PlaybackFocusChange) -> Unit)? = null
    var requests = 0
    var abandoned = 0
    var duringRequest: (((PlaybackFocusChange) -> Unit) -> Unit)? = null
    override fun request(onChange: (PlaybackFocusChange) -> Unit): Boolean {
        requests++
        callback = onChange
        duringRequest?.invoke(onChange)
        return true
    }
    override fun abandon() { abandoned++ }
}
private class PreviewWakeLock : PlaybackWakeLockEffect {
    override var isHeld = false
    override fun nowMillis() = 0L
    override fun acquire(timeoutMillis: Long) { isHeld = true }
    override fun release() { isHeld = false }
}
