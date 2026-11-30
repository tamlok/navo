package app.naviamp.domain.playback

import app.naviamp.domain.bass.BassAudioBackend
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers

/** Complete shared focus/lifetime behavior around the shared native audio engine. */
open class FocusedBassPlaybackEngine(
    bass: BassAudioBackend,
    runtime: BassPlaybackEngineRuntime,
    focus: PlaybackFocusEffect,
    wakeLock: PlaybackWakeLockEffect,
    onFocusFailure: (Throwable) -> Unit,
    diagnostics: PlaybackFocusDiagnosticSink? = null,
    callbackDispatcher: CoroutineDispatcher = Dispatchers.Default,
) : CoreBassPlaybackEngine(Result.success(bass), runtime) {
    // These fields, like focus policy, are accessed only by the controller's single drainer.
    private var mainGeneration = 0L
    private var previewGeneration = 0L
    private var previewOwnsFocus = false
    private val focusController = PlaybackFocusController(
        focus, wakeLock,
        pause = { if (previewOwnsFocus) super.pausePreview() else super.pause() },
        resume = { if (previewOwnsFocus) super.resumePreview() else super.resume() },
        outputVolumeFactor = ::setTransientOutputVolumeFactor,
        onFailure = onFocusFailure,
        diagnostics = diagnostics,
        callbackDispatcher = callbackDispatcher,
    )

    override fun play(
        scope: CoroutineScope,
        request: PlaybackRequest,
        onStateChanged: (PlaybackState) -> Unit,
        onProgressChanged: (PlaybackProgress) -> Unit,
        onMetadataChanged: (PlaybackStreamMetadata) -> Unit,
    ) = focusController.control {
        retirePreview(this)
        val generation = ++mainGeneration
        if (!requestPlayback()) {
            onStateChanged(PlaybackState.Error("Audio focus is currently held by another app."))
            return@control
        }
        // Reuse this command on every progress sample; no per-tick lambda or diagnostic allocation.
        val progress: PlaybackFocusController.Actions.() -> Unit = {
            if (generation == mainGeneration && !previewOwnsFocus) onProgress()
        }
        super.play(scope, request, { state ->
            focusController.post {
                if (generation == mainGeneration && !previewOwnsFocus) onPlaybackState(state)
                onStateChanged(state)
            }
        }, { value ->
            focusController.post(progress)
            onProgressChanged(value)
        }, onMetadataChanged)
    }

    override fun pause() = focusController.control {
        userPaused { super.pause() }
    }

    override fun resume() = focusController.control {
        retirePreview(this)
        if (requestPlayback()) resumePlayback { super.resume() }
    }

    override fun playPreview(scope: CoroutineScope, request: PlaybackRequest, verifyNetworkCertificates: Boolean,
        volumePercent: Int, onStateChanged: (PlaybackState) -> Unit) = focusController.control {
        retirePreview(this)
        val generation = ++previewGeneration
        if (!requestPlayback()) {
            onStateChanged(PlaybackState.Error("Audio focus is currently held by another app."))
            return@control
        }
        previewOwnsFocus = true
        super.playPreview(scope, request, verifyNetworkCertificates, volumePercent) { state ->
            focusController.post {
                if (generation == previewGeneration && previewOwnsFocus) {
                    onPlaybackState(state)
                    when (state) {
                        PlaybackState.Stopped, PlaybackState.Finished, is PlaybackState.Error -> previewOwnsFocus = false
                        else -> Unit
                    }
                }
                onStateChanged(state)
            }
        }
    }

    override fun pausePreview() = focusController.control {
        if (previewOwnsFocus) userPaused { super.pausePreview() } else super.pausePreview()
    }

    override fun resumePreview() = focusController.control {
        if (previewOwnsFocus && requestPlayback()) resumePlayback { super.resumePreview() }
    }

    override fun stopPreview() = focusController.control { retirePreview(this) }

    private fun retirePreview(actions: PlaybackFocusController.Actions) {
        previewGeneration++
        if (previewOwnsFocus) {
            previewOwnsFocus = false
            actions.userStopped()
        }
        // Never enqueue the virtual override from inside another transport operation.
        super.stopPreview()
    }

    override fun stopForTransition() = focusController.control {
        mainGeneration++
        if (!previewOwnsFocus) onPlaybackState(PlaybackState.Loading)
        super.stopForTransition()
    }

    override fun stop() = focusController.control {
        mainGeneration++
        previewGeneration++
        previewOwnsFocus = false
        userStopped { super.stop() }
    }

    override fun release() = focusController.control {
        mainGeneration++
        previewGeneration++
        previewOwnsFocus = false
        userStopped { super.release() }
    }
}
