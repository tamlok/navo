package app.naviamp.android

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.support.v4.media.session.MediaSessionCompat
import android.view.KeyEvent
import android.view.Window
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.IntentCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.media.session.MediaButtonReceiver
import app.naviamp.domain.playback.PlaybackFocusDiagnosticSink
import app.naviamp.presentation.NaviampExternalPlaybackSnapshot
import app.naviamp.presentation.NaviampMediaInputCommand
import app.naviamp.presentation.NaviampMediaInputDiagnosticExporter
import app.naviamp.presentation.NaviampMediaInputDiagnosticLog
import app.naviamp.presentation.NaviampMediaInputEnvironment
import app.naviamp.presentation.NaviampMediaInputExportController
import app.naviamp.presentation.NaviampMediaInputFacts
import app.naviamp.presentation.NaviampMediaInputKey
import app.naviamp.presentation.NaviampMediaInputSaveOutcome
import app.naviamp.presentation.NaviampMediaInputSource
import kotlin.coroutines.resume
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext

/** Android event extraction only. Core owns retention, deduplication, export and presentation. */
internal object AndroidNaviampMediaInputDiagnostics {
    val log = if (BuildConfig.MEDIA_INPUT_DIAGNOSTICS) NaviampMediaInputDiagnosticLog(
        NaviampMediaInputEnvironment(
            BuildConfig.APPLICATION_ID, BuildConfig.VERSION_NAME, "Android", Build.VERSION.RELEASE,
            Build.VERSION.SDK_INT, Build.MANUFACTURER, Build.BRAND, Build.MODEL, Build.DEVICE, Build.PRODUCT,
            Build.SUPPORTED_ABIS.toList(),
        ),
        nowMonotonicMillis = SystemClock::elapsedRealtime,
        currentThreadId = { Thread.currentThread().id },
    ) else null
    // Audio callbacks use only the shared log's cached facts, never the main-thread session probe.
    val focusSink: PlaybackFocusDiagnosticSink? = log?.let {
        PlaybackFocusDiagnosticSink { event -> capture { recordFocus(event) } }
    }
    private var session: MediaSessionCompat? = null
    private var exports: NaviampMediaInputExportController? = null

    fun exportController(context: Context): NaviampMediaInputExportController {
        val appContext = context.applicationContext
        return exports ?: NaviampMediaInputExportController(
            requireNotNull(log), AndroidMediaInputDocumentExporter(appContext), { sample(appContext) },
        ).also { exports = it }
    }

    fun activityCreated(activity: ComponentActivity) {
        if (log == null) return
        val original = requireNotNull(activity.window.callback)
        activity.window.callback = object : Window.Callback by original {
            override fun dispatchKeyEvent(event: KeyEvent): Boolean {
                key(activity, NaviampMediaInputSource.Activity, event)
                return original.dispatchKeyEvent(event)
            }
        }
        record(activity, NaviampMediaInputSource.Activity, NaviampMediaInputCommand.Create)
        activity.lifecycle.addObserver(LifecycleEventObserver { _, event ->
            val command = when (event) {
                Lifecycle.Event.ON_START -> NaviampMediaInputCommand.Foreground
                Lifecycle.Event.ON_STOP -> NaviampMediaInputCommand.Background
                Lifecycle.Event.ON_DESTROY -> NaviampMediaInputCommand.Destroy
                else -> null
            }
            command?.let { record(activity, NaviampMediaInputSource.Activity, it) }
        })
    }

    fun created(context: Context, value: MediaSessionCompat) {
        if (log == null) return
        session = value
        record(context, NaviampMediaInputSource.Lifecycle, NaviampMediaInputCommand.Create)
    }

    fun destroyed(context: Context, value: MediaSessionCompat) {
        if (log == null) return
        record(context, NaviampMediaInputSource.Lifecycle, NaviampMediaInputCommand.Destroy)
        if (session === value) session = null
    }

    fun published(context: Context, playback: NaviampExternalPlaybackSnapshot) = capture {
        published(playback, sample(context))
    }

    fun record(context: Context, source: NaviampMediaInputSource, command: NaviampMediaInputCommand) = capture {
        record(source, command, facts = sample(context))
    }

    fun key(context: Context, source: NaviampMediaInputSource, event: KeyEvent) = capture {
        if (shouldRecordKey(event)) record(source, NaviampMediaInputCommand.Key, event.diagnosticKey(), sample(context))
    }

    fun intent(context: Context, source: NaviampMediaInputSource, intent: Intent?) = capture {
        if (intent?.action != Intent.ACTION_MEDIA_BUTTON) return@capture
        val event = IntentCompat.getParcelableExtra(intent, Intent.EXTRA_KEY_EVENT, KeyEvent::class.java)
        if (event == null || shouldRecordKey(event)) {
            record(source, NaviampMediaInputCommand.Key, event?.diagnosticKey(), sample(context))
        }
    }

    private inline fun capture(block: NaviampMediaInputDiagnosticLog.() -> Unit) {
        val enabled = log ?: return
        try { enabled.block() } catch (_: Exception) {
            // Diagnostic sampling must never prevent the existing Android or Core handler from running.
            enabled.captureFailed()
        }
    }

    private fun sample(context: Context): NaviampMediaInputFacts {
        val current = AndroidNaviampPlaybackRuntime.bridge()?.snapshot()
        val native = session?.controller?.playbackState
        val musicActive = try {
            context.getSystemService(AudioManager::class.java)?.isMusicActive
        } catch (_: Exception) { log?.captureFailed(); null }
        return NaviampMediaInputFacts(
            sessionActive = session?.isActive, sessionState = native?.state, sessionActions = native?.actions,
            coreState = current?.state, canPlayPause = current?.canPlayPause, hasCurrent = current?.let { it.current != null },
            localPlayback = current?.localPlayback, musicActive = musicActive,
        )
    }

    private fun KeyEvent.diagnosticKey() = NaviampMediaInputKey(
        keyCode, action, repeatCount, scanCode, deviceId, flags, downTime, eventTime,
    )

    /** Keep OEM/system/function codes, but never capture a user's text or editing/navigation keys. */
    private fun shouldRecordKey(event: KeyEvent): Boolean {
        if (event.isPrintingKey || KeyEvent.isModifierKey(event.keyCode)) return false
        return when (event.keyCode) {
            KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_ESCAPE, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER,
            KeyEvent.KEYCODE_TAB, KeyEvent.KEYCODE_DEL, KeyEvent.KEYCODE_FORWARD_DEL, KeyEvent.KEYCODE_CLEAR,
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_DPAD_LEFT,
            KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_DPAD_UP_LEFT,
            KeyEvent.KEYCODE_DPAD_UP_RIGHT, KeyEvent.KEYCODE_DPAD_DOWN_LEFT, KeyEvent.KEYCODE_DPAD_DOWN_RIGHT,
            KeyEvent.KEYCODE_MOVE_HOME, KeyEvent.KEYCODE_MOVE_END, KeyEvent.KEYCODE_PAGE_UP, KeyEvent.KEYCODE_PAGE_DOWN,
            KeyEvent.KEYCODE_INSERT, KeyEvent.KEYCODE_COPY, KeyEvent.KEYCODE_CUT, KeyEvent.KEYCODE_PASTE,
            KeyEvent.KEYCODE_LANGUAGE_SWITCH, KeyEvent.KEYCODE_SYM, KeyEvent.KEYCODE_NUM,
            KeyEvent.KEYCODE_KATAKANA_HIRAGANA, KeyEvent.KEYCODE_ZENKAKU_HANKAKU,
            KeyEvent.KEYCODE_HENKAN, KeyEvent.KEYCODE_MUHENKAN -> false
            else -> true
        }
    }
}

/** Preserve AndroidX delivery and its async browser connection; this receiver never consumes a key. */
class AndroidNaviampMediaButtonReceiver : MediaButtonReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        AndroidNaviampMediaInputDiagnostics.intent(context, NaviampMediaInputSource.Receiver, intent)
        super.onReceive(context, intent)
    }
}

/** The ActivityResult continuation survives Activity recreation, but not permanent host closure. */
private object AndroidMediaInputDocumentResult {
    var launch: ((String) -> Unit)? = null
    var pending: CancellableContinuation<Uri?>? = null

    fun complete(uri: Uri?) {
        val request = pending
        pending = null
        if (request?.isActive == true) request.resume(uri)
    }

    suspend fun pick(name: String): Uri? = suspendCancellableCoroutine { request ->
        check(pending == null)
        val launcher = checkNotNull(launch)
        pending = request
        request.invokeOnCancellation { if (pending === request) pending = null }
        try { launcher(name) } catch (error: Exception) { pending = null; throw error }
    }
}

private class AndroidMediaInputDocumentExporter(context: Context) : NaviampMediaInputDiagnosticExporter {
    private val resolver = context.applicationContext.contentResolver
    override suspend fun save(name: String, content: String): NaviampMediaInputSaveOutcome {
        val uri = AndroidMediaInputDocumentResult.pick(name) ?: return NaviampMediaInputSaveOutcome.Cancelled
        withContext(Dispatchers.IO) {
            checkNotNull(resolver.openOutputStream(uri, "wt")).bufferedWriter().use { it.write(content) }
        }
        return NaviampMediaInputSaveOutcome.Saved
    }
}

/** Register at the Activity root, never inside the disposable Stats dialog. */
@Composable
internal fun rememberAndroidMediaInputDiagnosticsExporter(): NaviampMediaInputExportController {
    val context = LocalContext.current
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) {
        AndroidMediaInputDocumentResult.complete(it)
    }
    val launch = remember(launcher) { { name: String -> launcher.launch(name) } }
    DisposableEffect(launch) {
        AndroidMediaInputDocumentResult.launch = launch
        onDispose {
            if (AndroidMediaInputDocumentResult.launch === launch) AndroidMediaInputDocumentResult.launch = null
            if ((context as? Activity)?.isChangingConfigurations != true) {
                AndroidMediaInputDocumentResult.pending?.cancel()
            }
        }
    }
    return remember(context.applicationContext) { AndroidNaviampMediaInputDiagnostics.exportController(context) }
}
