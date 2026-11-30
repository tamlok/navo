package app.naviamp.presentation

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import app.naviamp.domain.playback.PlaybackFocusDiagnosticEvent
import app.naviamp.domain.playback.PlaybackFocusSnapshot
import app.naviamp.ui.NaviampDiagnosticsSectionUi
import app.naviamp.ui.NaviampDiagnosticsUi
import app.naviamp.ui.NaviampStatsForNerdsDialog
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Diagnostic values, not playback commands. No arbitrary intent, metadata or error text is accepted. */
enum class NaviampMediaInputSource { Activity, Receiver, Service, Session, Publication, Lifecycle, Focus }
enum class NaviampMediaInputCommand { Key, Play, Pause, PlayPause, Previous, Next, Stop, Create, Destroy, Publish, Foreground, Background, Focus }

data class NaviampMediaInputKey(
    val code: Int, val action: Int, val repeat: Int, val scanCode: Int, val deviceId: Int,
    val flags: Int, val downTimeMillis: Long, val eventTimeMillis: Long,
)

data class NaviampMediaInputFacts(
    val sessionActive: Boolean? = null,
    val sessionState: Int? = null,
    val sessionActions: Long? = null,
    val coreState: NaviampExternalPlaybackState? = null,
    val canPlayPause: Boolean? = null,
    val hasCurrent: Boolean? = null,
    val localPlayback: Boolean? = null,
    val musicActive: Boolean? = null,
) {
    internal fun sameSession(other: NaviampMediaInputFacts?): Boolean = other != null &&
        sessionActive == other.sessionActive && sessionState == other.sessionState &&
        sessionActions == other.sessionActions && coreState == other.coreState &&
        canPlayPause == other.canPlayPause && hasCurrent == other.hasCurrent && localPlayback == other.localPlayback

    internal fun json(): JsonObject = buildJsonObject {
        put("sessionActive", sessionActive); put("sessionState", sessionState); put("sessionActions", sessionActions)
        put("coreState", coreState?.name); put("canPlayPause", canPlayPause); put("hasCurrent", hasCurrent)
        put("localPlayback", localPlayback); put("musicActive", musicActive)
    }
}

data class NaviampMediaInputRecord(
    val sequence: Long, val atEpochMillis: Long,
    val source: NaviampMediaInputSource, val command: NaviampMediaInputCommand,
    val key: NaviampMediaInputKey?, val facts: NaviampMediaInputFacts,
    val focus: PlaybackFocusDiagnosticEvent? = null,
    /** Native monotonic time and numeric thread identity at recording, not native callback receipt. */
    val elapsedRealtimeMillis: Long? = null,
    val threadId: Long? = null,
) {
    internal fun json(): JsonObject = buildJsonObject {
        put("sequence", sequence); put("atEpochMillis", atEpochMillis)
        put("source", source.name); put("command", command.name)
        put("elapsedRealtimeMillis", elapsedRealtimeMillis); put("threadId", threadId)
        focus?.let { put("focus", it.json()) }
        key?.let { key ->
            put("key", buildJsonObject {
                put("code", key.code); put("action", key.action); put("repeat", key.repeat)
                put("scanCode", key.scanCode); put("deviceId", key.deviceId); put("flags", key.flags)
                put("downTimeMillis", key.downTimeMillis); put("eventTimeMillis", key.eventTimeMillis)
            })
        }
        put("facts", facts.json())
    }
}

private fun PlaybackFocusSnapshot.json(): JsonObject = buildJsonObject {
    put("ownership", ownership.name); put("playing", playing)
    put("resumePending", resumePending); put("ducked", ducked)
}

private fun PlaybackFocusDiagnosticEvent.json(): JsonObject = buildJsonObject {
    put("kind", kind.name); put("snapshot", snapshot.json())
    put("ignored", ignored); put("volumeFactor", volumeFactor)
}

/** Fixed OS/build facts supplied by the native adapter; never a general diagnostics dump. */
data class NaviampMediaInputEnvironment(
    val applicationId: String, val applicationVersion: String, val platform: String,
    val platformRelease: String, val platformApi: Int,
    val manufacturer: String, val brand: String, val model: String, val device: String, val product: String,
    val architectures: List<String>,
) {
    internal fun json(): JsonObject = buildJsonObject {
        put("applicationId", applicationId); put("applicationVersion", applicationVersion)
        put("platform", platform); put("platformRelease", platformRelease); put("platformApi", platformApi)
        put("manufacturer", manufacturer); put("brand", brand); put("model", model)
        put("device", device); put("product", product)
        put("architectures", buildJsonArray { architectures.forEach { add(kotlinx.serialization.json.JsonPrimitive(it)) } })
    }
}

data class NaviampMediaInputReport(
    val environment: NaviampMediaInputEnvironment,
    val startedAtEpochMillis: Long, val capturedAtEpochMillis: Long,
    val recorded: Long, val dropped: Long, val captureFailures: Long,
    val current: NaviampMediaInputFacts,
    val events: List<NaviampMediaInputRecord>,
    val currentFocus: PlaybackFocusSnapshot? = null,
) {
    fun json(): String = buildJsonObject {
        put("schema", 2); put("environment", environment.json())
        put("startedAtEpochMillis", startedAtEpochMillis); put("capturedAtEpochMillis", capturedAtEpochMillis)
        put("recorded", recorded); put("dropped", dropped); put("captureFailures", captureFailures)
        put("current", current.json())
        put("currentFocus", currentFocus?.json() ?: JsonNull)
        put("events", buildJsonArray { events.forEach { add(it.json()) } })
    }.toString()

    internal fun ui(): NaviampDiagnosticsUi = NaviampDiagnosticsUi(listOf(
        NaviampDiagnosticsSectionUi("Application", listOf(
            "Version" to environment.applicationVersion,
            "Build" to environment.applicationId,
            "OS" to "${environment.platform} ${environment.platformRelease} (API ${environment.platformApi})",
            "Device" to "${environment.manufacturer} ${environment.model}",
            "Architecture" to environment.architectures.joinToString(),
            "State" to "recorded=$recorded dropped=$dropped captureFailures=$captureFailures",
        )),
        NaviampDiagnosticsSectionUi("Playback engine", listOf("State" to buildJsonObject {
            current.json().forEach { (key, value) -> put(key, value) }
            put("currentFocus", currentFocus?.json() ?: JsonNull)
        }.toString()) +
            events.asReversed().map { "#${it.sequence} ${it.atEpochMillis}" to it.json().toString() }),
    ))
}

/** Process-lifetime, bounded history. Position-only session publications never consume its capacity. */
class NaviampMediaInputDiagnosticLog(
    private val environment: NaviampMediaInputEnvironment,
    private val capacity: Int = 128,
    private val nowMonotonicMillis: (() -> Long)? = null,
    private val currentThreadId: (() -> Long)? = null,
    private val nowEpochMillis: () -> Long = ::naviampNowEpochMillis,
) {
    init { require(capacity > 0) }
    private val lock = SynchronizedObject()
    private val events = ArrayDeque<NaviampMediaInputRecord>(capacity)
    private val startedAt = nowEpochMillis()
    private var recorded = 0L
    private var dropped = 0L
    private var failures = 0L
    private var lastPublication: NaviampMediaInputFacts? = null
    private var latest = NaviampMediaInputFacts()
    private var latestFocus: PlaybackFocusSnapshot? = null
    private val mutableRevision = MutableStateFlow(0L)
    val revision = mutableRevision.asStateFlow()

    fun record(source: NaviampMediaInputSource, command: NaviampMediaInputCommand,
        key: NaviampMediaInputKey? = null, facts: NaviampMediaInputFacts = NaviampMediaInputFacts()) = synchronized(lock) {
        if (command == NaviampMediaInputCommand.Create || command == NaviampMediaInputCommand.Destroy) lastPublication = null
        append(source, command, key, facts)
    }

    fun published(playback: NaviampExternalPlaybackSnapshot, native: NaviampMediaInputFacts) = synchronized(lock) {
        val facts = native.copy(coreState = playback.state, canPlayPause = playback.canPlayPause,
            hasCurrent = playback.current != null, localPlayback = playback.localPlayback)
        latest = facts
        if (!facts.sameSession(lastPublication)) {
            lastPublication = facts
            append(NaviampMediaInputSource.Publication, NaviampMediaInputCommand.Publish, null, facts)
        }
    }

    /** Focus callbacks use cached facts; recording must never synchronously query the playback engine. */
    fun recordFocus(event: PlaybackFocusDiagnosticEvent) = synchronized(lock) {
        append(NaviampMediaInputSource.Focus, NaviampMediaInputCommand.Focus, null, latest, event)
    }

    fun captureFailed() = synchronized(lock) { failures++; mutableRevision.value++ }

    fun snapshot(current: NaviampMediaInputFacts? = null): NaviampMediaInputReport = synchronized(lock) {
        NaviampMediaInputReport(environment, startedAt, nowEpochMillis(), recorded, dropped, failures,
            current ?: latest, events.toList(), latestFocus)
    }

    private fun append(source: NaviampMediaInputSource, command: NaviampMediaInputCommand,
        key: NaviampMediaInputKey?, facts: NaviampMediaInputFacts, focus: PlaybackFocusDiagnosticEvent? = null) {
        // A failed native clock/thread probe must not evict an event or partially advance the history.
        val record = NaviampMediaInputRecord(recorded + 1, nowEpochMillis(), source, command, key, facts,
            focus, nowMonotonicMillis?.invoke(), currentThreadId?.invoke())
        if (events.size == capacity) { events.removeFirst(); dropped++ }
        events.addLast(record)
        recorded++
        latest = facts
        if (focus != null) latestFocus = focus.snapshot
        mutableRevision.value++
    }
}

enum class NaviampMediaInputSaveOutcome { Saved, Cancelled, Failed }
enum class NaviampMediaInputSaveState { Idle, Saving, Saved, Failed }

fun interface NaviampMediaInputDiagnosticExporter {
    /** A native document picker and writer. Cancellation is not a successful write. */
    suspend fun save(name: String, content: String): NaviampMediaInputSaveOutcome
}

/** The operation belongs to the diagnostic session, not the dialog or the host's window instance. */
class NaviampMediaInputExportController(
    private val log: NaviampMediaInputDiagnosticLog,
    private val exporter: NaviampMediaInputDiagnosticExporter,
    private val probe: () -> NaviampMediaInputFacts,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
) {
    private val mutableState = MutableStateFlow(NaviampMediaInputSaveState.Idle)
    val state = mutableState.asStateFlow()

    fun save() {
        val previous = mutableState.value
        if (previous == NaviampMediaInputSaveState.Saving ||
            !mutableState.compareAndSet(previous, NaviampMediaInputSaveState.Saving)) return
        val content = try {
            log.snapshot(probe()).json()
        } catch (cancelled: CancellationException) {
            mutableState.value = NaviampMediaInputSaveState.Idle
            throw cancelled
        } catch (_: Exception) {
            mutableState.value = NaviampMediaInputSaveState.Failed
            return
        }
        scope.launch {
            try {
                mutableState.value = when (exporter.save("navo-media-input.json", content)) {
                    NaviampMediaInputSaveOutcome.Saved -> NaviampMediaInputSaveState.Saved
                    NaviampMediaInputSaveOutcome.Cancelled -> NaviampMediaInputSaveState.Idle
                    NaviampMediaInputSaveOutcome.Failed -> NaviampMediaInputSaveState.Failed
                }
            } catch (cancelled: CancellationException) {
                mutableState.value = NaviampMediaInputSaveState.Idle
                throw cancelled
            } catch (_: Exception) {
                // Provider messages can contain private document paths. Do not display or export them.
                mutableState.value = NaviampMediaInputSaveState.Failed
            }
        }
    }
}

@Composable
fun NaviampMediaInputDiagnosticsDialog(
    log: NaviampMediaInputDiagnosticLog,
    exports: NaviampMediaInputExportController,
    onClose: () -> Unit,
) {
    val revision by log.revision.collectAsState()
    val saveState by exports.state.collectAsState()
    val diagnostics = remember(log, revision) { log.snapshot().ui() }
    NaviampStatsForNerdsDialog(
        diagnostics, onClose, onSave = exports::save,
        saving = saveState == NaviampMediaInputSaveState.Saving,
        saveResult = when (saveState) {
            NaviampMediaInputSaveState.Saved -> true
            NaviampMediaInputSaveState.Failed -> false
            else -> null
        },
    )
}
