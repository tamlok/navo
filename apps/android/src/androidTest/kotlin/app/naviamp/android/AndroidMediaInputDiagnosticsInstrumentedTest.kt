package app.naviamp.android

import android.app.PendingIntent
import android.content.Intent
import android.os.SystemClock
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import app.naviamp.android.playback.AndroidBassAudioBackend
import app.naviamp.android.playback.AndroidBassJni
import app.naviamp.android.playback.AndroidFocusedBassPlaybackEngine
import app.naviamp.domain.playback.PlaybackFocusDiagnosticKind
import app.naviamp.domain.playback.PlaybackRequest
import app.naviamp.domain.playback.PlaybackState
import app.naviamp.presentation.NaviampExternalPlaybackState
import app.naviamp.testkit.naviampDiscoveryPreviewFixtureWave
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import android.view.KeyEvent
import android.accessibilityservice.AccessibilityServiceInfo
import android.graphics.Bitmap
import android.os.Bundle
import android.view.accessibility.AccessibilityNodeInfo
import app.naviamp.presentation.NaviampCoreCommand
import app.naviamp.presentation.NaviampMediaInputSaveState
import java.io.File
import java.io.FileInputStream
import org.json.JSONObject
import kotlin.test.assertEquals
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import app.naviamp.presentation.NaviampMediaInputCommand
import app.naviamp.presentation.NaviampMediaInputSource
import org.junit.Assume.assumeTrue
import org.junit.Test
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** Native capture/export checks; the opt-in focus fixture owns only a temporary, muted audio stream. */
class AndroidMediaInputDiagnosticsInstrumentedTest {
    @Test
    fun nativeEntryPointsExportNonTransportKeysButNotTextOrIntentExtras() {
        assumeTrue(BuildConfig.MEDIA_INPUT_DIAGNOSTICS)
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val log = assertNotNull(AndroidNaviampMediaInputDiagnostics.log)
        val start = log.snapshot().recorded
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                val callback = requireNotNull(activity.window.callback)
                for (action in listOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP)) {
                    callback.dispatchKeyEvent(KeyEvent(action, KeyEvent.KEYCODE_F1))
                    // Exercise the filter without inserting text into the user's current screen.
                    AndroidNaviampMediaInputDiagnostics.key(activity, NaviampMediaInputSource.Activity,
                        KeyEvent(action, KeyEvent.KEYCODE_A))
                    activity.startService(Intent(activity, AndroidNaviampPlaybackService::class.java)
                        .setAction(Intent.ACTION_MEDIA_BUTTON)
                        .putExtra(Intent.EXTRA_KEY_EVENT, KeyEvent(action, KeyEvent.KEYCODE_F2))
                        .putExtra("secret", "must-not-export-intent-extras"))
                    val pending = PendingIntent.getBroadcast(context, 800 + action,
                        Intent(context, AndroidNaviampMediaButtonReceiver::class.java)
                            .setAction(Intent.ACTION_MEDIA_BUTTON)
                            .putExtra(Intent.EXTRA_KEY_EVENT, KeyEvent(action, KeyEvent.KEYCODE_F3))
                            .putExtra("secret", "must-not-export-intent-extras"),
                        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
                    try { pending.send() } finally { pending.cancel() }
                }
            }
            val deadline = SystemClock.uptimeMillis() + 10_000
            fun captured() = log.snapshot().events.filter { it.sequence > start && it.command == NaviampMediaInputCommand.Key }
            while (SystemClock.uptimeMillis() < deadline &&
                !listOf(NaviampMediaInputSource.Activity, NaviampMediaInputSource.Service, NaviampMediaInputSource.Receiver)
                    .all { source -> captured().any { it.source == source && it.key?.action == KeyEvent.ACTION_UP } }) {
                Thread.sleep(50)
            }
            val events = captured()
            for ((source, code) in listOf(NaviampMediaInputSource.Activity to KeyEvent.KEYCODE_F1,
                NaviampMediaInputSource.Service to KeyEvent.KEYCODE_F2, NaviampMediaInputSource.Receiver to KeyEvent.KEYCODE_F3)) {
                for (action in listOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP)) {
                    assertTrue(events.any { it.source == source && it.key?.code == code && it.key?.action == action }, "$source $action")
                }
            }
            assertFalse(events.any { it.key?.code == KeyEvent.KEYCODE_A })
            assertFalse(log.snapshot().json().contains("must-not-export-intent-extras"))
        }
    }

    @Test
    fun nativeFocusAndForegroundRestoreExportDecisionsWithoutRestartingPlayback() = runBlocking {
        assumeTrue(BuildConfig.MEDIA_INPUT_DIAGNOSTICS)
        assumeTrue(InstrumentationRegistry.getArguments().getString("focusDiagnosticFixture") == "true")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val log = assertNotNull(AndroidNaviampMediaInputDiagnostics.log)
        val manager = context.getSystemService(AudioManager::class.java)
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            val runtime = AndroidNaviampApplicationRuntime.get(context)
            check(runtime.externalPlayback.snapshot().state !in setOf(
                NaviampExternalPlaybackState.Playing, NaviampExternalPlaybackState.Loading,
            )) { "The isolated focus fixture requires idle or paused Core playback" }
            val binding = AndroidBassJni.load().getOrThrow()
            val registrations = binding.endSyncRegistrationCount
            val engine = AndroidFocusedBassPlaybackEngine(context, AndroidBassAudioBackend(binding),
                diagnostics = assertNotNull(AndroidNaviampMediaInputDiagnostics.focusSink))
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
            val state = MutableStateFlow<PlaybackState>(PlaybackState.Idle)
            val position = MutableStateFlow(0.0)
            val wave = File.createTempFile("navo-focus-", ".wav", context.cacheDir)
            var competitor: AudioFocusRequest? = null
            val start = log.snapshot().recorded
            fun events() = log.snapshot().events.filter { it.sequence > start }
            fun focusKinds() = events().mapNotNull { it.focus?.kind }
            suspend fun awaitState(expected: PlaybackState) {
                withTimeout(10_000) { state.first { it == expected || it is PlaybackState.Error } }
                assertEquals(expected, state.value)
            }
            try {
                wave.writeBytes(naviampDiscoveryPreviewFixtureWave(30))
                withContext(Dispatchers.Main) {
                    engine.setVolume(0)
                    engine.play(scope, PlaybackRequest(wave.toURI().toString()), { state.value = it },
                        { progress -> progress.positionSeconds?.let { position.value = it } })
                }
                awaitState(PlaybackState.Playing)
                withTimeout(10_000) { position.first { it > 0.1 } }
                assertTrue(PlaybackFocusDiagnosticKind.Request in focusKinds())
                assertTrue(PlaybackFocusDiagnosticKind.Granted in focusKinds())

                competitor = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
                    .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
                    .setOnAudioFocusChangeListener { }.build()
                withContext(Dispatchers.Main) {
                    assertEquals(AudioManager.AUDIOFOCUS_REQUEST_GRANTED, manager.requestAudioFocus(competitor!!))
                }
                awaitState(PlaybackState.Paused)
                assertTrue(PlaybackFocusDiagnosticKind.TransientLoss in focusKinds())
                assertTrue(PlaybackFocusDiagnosticKind.Pause in focusKinds())
                withContext(Dispatchers.Main) { manager.abandonAudioFocusRequest(competitor!!) }
                competitor = null
                awaitState(PlaybackState.Playing)
                assertTrue(PlaybackFocusDiagnosticKind.Gain in focusKinds())
                assertTrue(PlaybackFocusDiagnosticKind.Resume in focusKinds())

                val requestsBeforeRestore = focusKinds().count { it == PlaybackFocusDiagnosticKind.Request }
                scenario.moveToState(Lifecycle.State.CREATED)
                val backgroundPosition = position.value
                withTimeout(10_000) { position.first { it > backgroundPosition + 0.1 } }
                assertEquals(PlaybackState.Playing, state.value)
                scenario.moveToState(Lifecycle.State.RESUMED)
                val restoredPosition = position.value
                withTimeout(10_000) { position.first { it > restoredPosition + 0.1 } }
                assertEquals(PlaybackState.Playing, state.value)
                assertEquals(requestsBeforeRestore, focusKinds().count { it == PlaybackFocusDiagnosticKind.Request })
                val background = events().last { it.command == NaviampMediaInputCommand.Background }
                val foreground = events().last { it.command == NaviampMediaInputCommand.Foreground }
                assertTrue(foreground.sequence > background.sequence)
                assertTrue(assertNotNull(foreground.elapsedRealtimeMillis) >= assertNotNull(background.elapsedRealtimeMillis))
                val focusEvents = events().filter { it.focus != null }
                assertTrue(focusEvents.all { it.elapsedRealtimeMillis != null && it.threadId != null })
                assertEquals(true, log.snapshot().currentFocus?.playing)
                val json = JSONObject(log.snapshot().json())
                assertEquals(2, json.getInt("schema"))
                assertTrue(json.getJSONObject("currentFocus").getBoolean("playing"))
                assertFalse(json.toString().contains(wave.name))
                File(context.externalCacheDir, "audio-focus-export.json").writeText(json.toString())
                withContext(Dispatchers.Main) { runtime.core.dispatch(NaviampCoreCommand.Settings.OpenStats) }
                val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
                fun hasFocusState(node: AccessibilityNodeInfo?): Boolean {
                    if (node == null) return false
                    val text = node.text?.toString().orEmpty()
                    if (node.isVisibleToUser && text.contains("\"currentFocus\"") && text.contains("\"playing\":true")) return true
                    return (0 until node.childCount).any { hasFocusState(node.getChild(it)) }
                }
                withTimeout(10_000) {
                    while (!hasFocusState(automation.rootInActiveWindow)) delay(50)
                }
                automation.waitForIdle(100, 3_000)
                val screenshot = assertNotNull(automation.takeScreenshot())
                try {
                    File(context.externalCacheDir, "audio-focus-stats.png").outputStream().use {
                        assertTrue(screenshot.compress(Bitmap.CompressFormat.PNG, 100, it))
                    }
                } finally { screenshot.recycle() }
            } finally {
                try {
                    withContext(Dispatchers.Main) {
                        competitor?.let(manager::abandonAudioFocusRequest)
                        engine.stop()
                    }
                    awaitState(PlaybackState.Stopped)
                    withTimeout(10_000) {
                        while (binding.endSyncRegistrationCount != registrations) delay(10)
                    }
                    assertTrue(PlaybackFocusDiagnosticKind.Abandon in focusKinds())
                } finally {
                    scope.cancel()
                    wave.delete()
                    // The process runtime owns BASS. Never release/free its device from this fixture.
                }
            }
        }
    }

    @Test
    fun saveWritesTheFrozenTraceThroughDocumentsUiAcrossActivityRecreation() {
        assumeTrue(BuildConfig.MEDIA_INPUT_DIAGNOSTICS)
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val automation = instrumentation.uiAutomation
        automation.serviceInfo = automation.serviceInfo.apply {
            flags = flags or AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS
        }
        fun screenshot(name: String) {
            val bitmap = assertNotNull(automation.takeScreenshot())
            try {
                File(context.externalCacheDir, name).outputStream().use {
                    assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
                }
            } finally { bitmap.recycle() }
        }
        fun findNode(node: AccessibilityNodeInfo?, matches: (AccessibilityNodeInfo) -> Boolean): AccessibilityNodeInfo? {
            if (node == null) return null
            if (node.isVisibleToUser && matches(node)) return node
            for (index in 0 until node.childCount) findNode(node.getChild(index), matches)?.let { return it }
            return null
        }
        fun awaitNode(find: (AccessibilityNodeInfo) -> AccessibilityNodeInfo?): AccessibilityNodeInfo {
            val deadline = SystemClock.uptimeMillis() + 15_000
            do {
                automation.rootInActiveWindow?.let(find)?.let { return it }
                Thread.sleep(50)
            } while (SystemClock.uptimeMillis() < deadline)
            screenshot("media-input-timeout.png")
            error("Expected diagnostic document control was not visible")
        }
        fun byId(id: String) = awaitNode { root -> findNode(root) { it.viewIdResourceName == id } }
        fun byText(text: String) = awaitNode { root -> findNode(root) { it.text?.toString() == text } }
        fun click(node: AccessibilityNodeInfo) {
            var target: AccessibilityNodeInfo? = node
            while (target != null && !target.isClickable) target = target.parent
            assertTrue(target?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true)
        }
        val filename = "navo-media-input-test-${SystemClock.uptimeMillis()}.json"
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                lateinit var originalActivity: MainActivity
                val destroyed = CountDownLatch(1)
                scenario.onActivity { activity ->
                    originalActivity = activity
                    activity.lifecycle.addObserver(LifecycleEventObserver { _, event ->
                        if (event == Lifecycle.Event.ON_DESTROY) destroyed.countDown()
                    })
                    AndroidNaviampApplicationRuntime.get(activity).core.dispatch(NaviampCoreCommand.Settings.OpenStats)
                }
                val save = byText("Save")
                screenshot("media-input-stats.png")
                val before = assertNotNull(AndroidNaviampMediaInputDiagnostics.log).snapshot().recorded
                click(save)
                byId("android:id/button1")
                click(awaitNode { root -> findNode(root) { it.contentDescription?.toString() == "Show roots" } })
                click(byText("Downloads"))
                screenshot("media-input-picker.png")
                val name = awaitNode { root -> findNode(root) { it.viewIdResourceName == "android:id/title" && it.isEditable } }
                assertTrue(name.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply {
                    putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, filename)
                }))
                // ActivityScenario.recreate tries to resume the host, but DocumentsUI must stay on top.
                instrumentation.runOnMainSync { originalActivity.recreate() }
                assertTrue(destroyed.await(10, TimeUnit.SECONDS), "The background host must actually be recreated")
                click(byId("android:id/button1"))
                byText("Saved")
                assertEquals(NaviampMediaInputSaveState.Saved,
                    AndroidNaviampMediaInputDiagnostics.exportController(context).state.value)
                screenshot("media-input-saved.png")
                val text = automation.executeShellCommand("cat /sdcard/Download/$filename").use { descriptor ->
                    FileInputStream(descriptor.fileDescriptor).bufferedReader().use { it.readText() }
                }
                val report = JSONObject(text)
                assertEquals(2, report.getInt("schema"))
                assertEquals(context.packageName, report.getJSONObject("environment").getString("applicationId"))
                assertEquals(before, report.getLong("recorded"), "Activity recreation must not change the click-time export")
                File(context.externalCacheDir, "media-input-export.json").writeText(text)
            }
        } finally {
            automation.executeShellCommand("rm -f /sdcard/Download/$filename").use { descriptor ->
                FileInputStream(descriptor.fileDescriptor).use { it.readBytes() }
            }
        }
    }
}
