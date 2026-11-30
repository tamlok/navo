package app.naviamp.presentation

import app.naviamp.domain.playback.PlaybackFocusDiagnosticEvent
import app.naviamp.domain.playback.PlaybackFocusDiagnosticKind
import app.naviamp.domain.playback.PlaybackFocusOwnership
import app.naviamp.domain.playback.PlaybackFocusSnapshot
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class NaviampMediaInputDiagnosticsTest {
    private fun log(capacity: Int = 128, nowMonotonicMillis: (() -> Long)? = null,
        currentThreadId: (() -> Long)? = null): NaviampMediaInputDiagnosticLog {
        var time = 1_000L
        return NaviampMediaInputDiagnosticLog(
            NaviampMediaInputEnvironment("app.test", "test-diagnostic", "Test OS", "1", 1,
                "manufacturer", "brand", "model", "device", "product", listOf("test")),
            capacity, nowMonotonicMillis, currentThreadId,
        ) { time++ }
    }

    private fun key(action: Int) = NaviampMediaInputKey(85, action, 0, 164, 3, 8, 50, 50L + action)

    private val held = PlaybackFocusSnapshot(PlaybackFocusOwnership.Held, playing = true,
        resumePending = false, ducked = false)

    @Test
    fun focusAndLifecycleShareBoundedOrderingAndRecordingContextWithoutChangingOldSnapshots() {
        var monotonic = 50L
        var thread = 7L
        val log = log(3, { monotonic++ }, { thread })
        log.record(NaviampMediaInputSource.Activity, NaviampMediaInputCommand.Background)
        val interrupted = PlaybackFocusDiagnosticEvent(PlaybackFocusDiagnosticKind.TransientLoss,
            held.copy(ownership = PlaybackFocusOwnership.Interrupted, playing = false, resumePending = true))
        log.recordFocus(interrupted)
        val old = log.snapshot()
        thread = 9L
        log.record(NaviampMediaInputSource.Session, NaviampMediaInputCommand.Key, key(0))
        log.recordFocus(PlaybackFocusDiagnosticEvent(PlaybackFocusDiagnosticKind.Gain, held))
        log.record(NaviampMediaInputSource.Activity, NaviampMediaInputCommand.Foreground)

        val report = log.snapshot()
        assertEquals(5L, report.recorded)
        assertEquals(2L, report.dropped)
        assertEquals(listOf(3L, 4L, 5L), report.events.map { it.sequence })
        assertEquals(listOf(NaviampMediaInputCommand.Key, NaviampMediaInputCommand.Focus,
            NaviampMediaInputCommand.Foreground), report.events.map { it.command })
        assertEquals(listOf(52L, 53L, 54L), report.events.map { it.elapsedRealtimeMillis })
        assertEquals(listOf(9L, 9L, 9L), report.events.map { it.threadId })
        assertEquals(held, report.currentFocus)
        assertEquals(listOf(1L, 2L), old.events.map { it.sequence })
        assertEquals(interrupted.snapshot, old.currentFocus)
        assertEquals(listOf(50L, 51L), old.events.map { it.elapsedRealtimeMillis })
        assertEquals(listOf(7L, 7L), old.events.map { it.threadId })
    }

    @Test
    fun latestFocusSurvivesPublicationDeduplicationUnrelatedRecordsAndHistoryEviction() {
        val log = log(2)
        val playback = NaviampExternalPlaybackSnapshot(state = NaviampExternalPlaybackState.Playing)
        val native = NaviampMediaInputFacts(sessionActive = true, sessionState = 3, musicActive = true)
        log.published(playback, native)
        val cachedFacts = log.snapshot().current
        val duck = PlaybackFocusDiagnosticEvent(PlaybackFocusDiagnosticKind.Duck, held.copy(ducked = true))
        log.recordFocus(duck)
        assertEquals(cachedFacts, log.snapshot().events.last().facts)
        repeat(300) { log.published(playback.copy(positionMillis = it * 3_000L), native) }
        assertEquals(2L, log.snapshot().recorded)
        log.record(NaviampMediaInputSource.Session, NaviampMediaInputCommand.Key, key(0), native)
        log.record(NaviampMediaInputSource.Activity, NaviampMediaInputCommand.Foreground)

        val report = log.snapshot(NaviampMediaInputFacts(sessionActive = false))
        assertEquals(duck.snapshot, report.currentFocus)
        assertTrue(report.events.none { it.focus != null })
        assertEquals(false, report.current.sessionActive)
        val exported = Json.parseToJsonElement(report.json()).jsonObject
        assertEquals("true", exported.getValue("currentFocus").jsonObject.getValue("ducked").jsonPrimitive.content)
        log.recordFocus(PlaybackFocusDiagnosticEvent(PlaybackFocusDiagnosticKind.PlaybackState,
            held.copy(playing = false)))
        assertEquals(false, log.snapshot().currentFocus?.playing)
        assertEquals(duck.snapshot, report.currentFocus)
    }

    @Test
    fun focusExportIsStructuredAndKeepsExistingSessionAndKeyFields() {
        val log = log(nowMonotonicMillis = { 123L }, currentThreadId = { 17L })
        val facts = NaviampMediaInputFacts(sessionActive = true, sessionState = 3, sessionActions = 518)
        log.record(NaviampMediaInputSource.Session, NaviampMediaInputCommand.Key, key(1), facts)
        log.recordFocus(PlaybackFocusDiagnosticEvent(PlaybackFocusDiagnosticKind.Volume,
            held.copy(ducked = true), volumeFactor = 0.2f))
        log.recordFocus(PlaybackFocusDiagnosticEvent(PlaybackFocusDiagnosticKind.Gain,
            held.copy(ducked = true), ignored = true))

        val exported = Json.parseToJsonElement(log.snapshot().json()).jsonObject
        assertEquals("2", exported.getValue("schema").jsonPrimitive.content)
        val events = exported.getValue("events").jsonArray.map { it.jsonObject }
        assertEquals("1", events.first().getValue("key").jsonObject.getValue("action").jsonPrimitive.content)
        assertEquals("518", events[1].getValue("facts").jsonObject.getValue("sessionActions").jsonPrimitive.content)
        assertEquals("123", events[1].getValue("elapsedRealtimeMillis").jsonPrimitive.content)
        assertEquals("17", events[1].getValue("threadId").jsonPrimitive.content)
        assertFalse(events[1].getValue("threadId").jsonPrimitive.isString)
        val focus = events[1].getValue("focus").jsonObject
        assertEquals("Volume", focus.getValue("kind").jsonPrimitive.content)
        assertEquals("0.2", focus.getValue("volumeFactor").jsonPrimitive.content)
        assertEquals("Held", focus.getValue("snapshot").jsonObject.getValue("ownership").jsonPrimitive.content)
        assertEquals("true", events[2].getValue("focus").jsonObject.getValue("ignored").jsonPrimitive.content)
        assertEquals(focus.getValue("snapshot"), exported.getValue("currentFocus"))
    }

    @Test
    fun failedRecordingMetadataDoesNotEvictOrPartiallyAdvanceFocusHistory() {
        var fail = false
        val log = log(1, { 10L }, {
            if (fail) throw IllegalStateException("private capture details")
            7L
        })
        log.recordFocus(PlaybackFocusDiagnosticEvent(PlaybackFocusDiagnosticKind.Gain, held))
        val before = log.snapshot()
        val loss = PlaybackFocusDiagnosticEvent(PlaybackFocusDiagnosticKind.Loss,
            held.copy(ownership = PlaybackFocusOwnership.Released, playing = false))
        fail = true
        assertFailsWith<IllegalStateException> { log.recordFocus(loss) }
        log.captureFailed()
        val failed = log.snapshot()
        assertEquals(before.events, failed.events)
        assertEquals(before.recorded, failed.recorded)
        assertEquals(before.dropped, failed.dropped)
        assertEquals(before.currentFocus, failed.currentFocus)
        assertEquals(1L, failed.captureFailures)
        assertFalse(failed.json().contains("private capture details"))

        fail = false
        log.recordFocus(loss)
        val recovered = log.snapshot()
        assertEquals(2L, recovered.recorded)
        assertEquals(1L, recovered.dropped)
        assertEquals(2L, recovered.events.single().sequence)
        assertEquals(loss.snapshot, recovered.currentFocus)
    }

    @Test
    fun boundedExportKeepsOrderedKeyEdgesAndReportsEvictionWithoutChangingOlderSnapshots() {
        val log = log(2)
        log.record(NaviampMediaInputSource.Lifecycle, NaviampMediaInputCommand.Create)
        val old = log.snapshot()
        log.record(NaviampMediaInputSource.Session, NaviampMediaInputCommand.Key, key(0))
        log.record(NaviampMediaInputSource.Session, NaviampMediaInputCommand.Key, key(1))
        val report = log.snapshot()
        assertEquals(1, old.events.size)
        assertEquals(NaviampMediaInputCommand.Create, old.events.single().command)
        assertEquals(3L, report.recorded)
        assertEquals(1L, report.dropped)
        assertEquals(listOf(2L, 3L), report.events.map { it.sequence })
        val exported = Json.parseToJsonElement(report.json()).jsonObject.getValue("events").jsonArray
        assertEquals(listOf("0", "1"), exported.map { it.jsonObject.getValue("key").jsonObject.getValue("action").jsonPrimitive.content })
        assertEquals(listOf("50", "51"), exported.map { it.jsonObject.getValue("key").jsonObject.getValue("eventTimeMillis").jsonPrimitive.content })
    }

    @Test
    fun realPositionOnlyPublicationsDoNotEvictAButtonOrRetainPrivateTrackData() {
        val log = log(3)
        val planner = NaviampExternalPlaybackPublicationPlanner()
        val playing = NaviampExternalPlaybackSnapshot(
            state = NaviampExternalPlaybackState.Playing, canPlayPause = true, positionMillis = 0,
            current = NaviampExternalMediaItem("private-track", "private-title", "private-artist",
                artworkUrl = "https://private.invalid/art?token=private-token"),
        )
        val native = NaviampMediaInputFacts(sessionActive = true, sessionState = 3, sessionActions = 518, musicActive = true)
        assertTrue(planner.plan(playing).playbackState)
        log.published(playing, native)
        log.record(NaviampMediaInputSource.Session, NaviampMediaInputCommand.Key, key(0), native)
        repeat(300) { index ->
            // These cross the actual planner's 2500-ms threshold, not just identical snapshots.
            val tick = playing.copy(positionMillis = (index + 1) * 3_000L)
            assertTrue(planner.plan(tick).playbackState)
            log.published(tick, native)
            if (index == 0) log.recordFocus(PlaybackFocusDiagnosticEvent(PlaybackFocusDiagnosticKind.Gain, held))
        }
        val report = log.snapshot()
        assertEquals(3L, report.recorded)
        assertEquals(0L, report.dropped)
        assertEquals(key(0), report.events.single { it.key != null }.key)
        assertFalse(report.json().contains("private-"))
        log.published(playing.copy(state = NaviampExternalPlaybackState.Paused), native.copy(sessionState = 2))
        assertEquals(4L, log.snapshot().recorded)
        assertEquals(NaviampExternalPlaybackState.Paused, log.snapshot().current.coreState)
    }

    @Test
    fun exportFreezesAtTheClickAndSamplesCurrentFactsWithoutBlockingNewEvents() = runTest {
        val log = log()
        log.record(NaviampMediaInputSource.Session, NaviampMediaInputCommand.Key, key(0))
        log.recordFocus(PlaybackFocusDiagnosticEvent(PlaybackFocusDiagnosticKind.Duck, held.copy(ducked = true)))
        val finish = CompletableDeferred<NaviampMediaInputSaveOutcome>()
        var writes = 0
        var content = ""
        val controller = NaviampMediaInputExportController(log, { name, text ->
            assertEquals("navo-media-input.json", name)
            writes++
            content = text
            finish.await()
        }, { NaviampMediaInputFacts(musicActive = true) }, backgroundScope)
        controller.save()
        log.record(NaviampMediaInputSource.Session, NaviampMediaInputCommand.Key, key(1))
        log.recordFocus(PlaybackFocusDiagnosticEvent(PlaybackFocusDiagnosticKind.Gain, held))
        controller.save()
        runCurrent()
        assertEquals(1, writes)
        assertEquals(NaviampMediaInputSaveState.Saving, controller.state.value)
        val exported = Json.parseToJsonElement(content).jsonObject
        assertEquals(2, exported.getValue("events").jsonArray.size)
        assertEquals("true", exported.getValue("currentFocus").jsonObject.getValue("ducked").jsonPrimitive.content)
        assertEquals("true", exported.getValue("current").jsonObject.getValue("musicActive").jsonPrimitive.content)
        assertEquals(4, log.snapshot().events.size)
        assertEquals(false, log.snapshot().currentFocus?.ducked)
        finish.complete(NaviampMediaInputSaveOutcome.Saved)
        runCurrent()
        assertEquals(NaviampMediaInputSaveState.Saved, controller.state.value)
    }

    @Test
    fun cancellationAndWriteFailureNeverReportSuccessAndCanBeRetried() = runTest {
        var attempt = 0
        val log = log()
        val controller = NaviampMediaInputExportController(log, { _, _ ->
            when (attempt++) {
                0 -> NaviampMediaInputSaveOutcome.Cancelled
                1 -> throw IllegalStateException("private document path")
                2 -> throw CancellationException("host closed")
                else -> NaviampMediaInputSaveOutcome.Saved
            }
        }, { NaviampMediaInputFacts() }, backgroundScope)
        for (expected in listOf(NaviampMediaInputSaveState.Idle, NaviampMediaInputSaveState.Failed,
            NaviampMediaInputSaveState.Idle, NaviampMediaInputSaveState.Saved)) {
            controller.save()
            runCurrent()
            assertEquals(expected, controller.state.value)
        }
        assertFalse(log.snapshot().json().contains("private document path"))
    }

    @Test
    fun captureFailuresAreDistinctFromMissingEventsAndFifoEviction() {
        val log = log()
        log.captureFailed()
        val report = log.snapshot(NaviampMediaInputFacts(sessionActive = true, musicActive = null))
        assertEquals(1L, report.captureFailures)
        assertEquals(0L, report.recorded)
        assertEquals(0L, report.dropped)
        assertEquals(true, report.current.sessionActive)
        assertEquals(null, report.current.musicActive)
    }
}
