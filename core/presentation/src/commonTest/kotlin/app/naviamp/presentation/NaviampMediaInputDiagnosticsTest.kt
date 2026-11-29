package app.naviamp.presentation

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
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class NaviampMediaInputDiagnosticsTest {
    private fun log(capacity: Int = 128): NaviampMediaInputDiagnosticLog {
        var time = 1_000L
        return NaviampMediaInputDiagnosticLog(
            NaviampMediaInputEnvironment("app.test", "test-diagnostic", "Test OS", "1", 1,
                "manufacturer", "brand", "model", "device", "product", listOf("test")),
            capacity,
        ) { time++ }
    }

    private fun key(action: Int) = NaviampMediaInputKey(85, action, 0, 164, 3, 8, 50, 50L + action)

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
        }
        val report = log.snapshot()
        assertEquals(2L, report.recorded)
        assertEquals(0L, report.dropped)
        assertEquals(key(0), report.events.last().key)
        assertFalse(report.json().contains("private-"))
        log.published(playing.copy(state = NaviampExternalPlaybackState.Paused), native.copy(sessionState = 2))
        assertEquals(3L, log.snapshot().recorded)
        assertEquals(NaviampExternalPlaybackState.Paused, log.snapshot().current.coreState)
    }

    @Test
    fun exportFreezesAtTheClickAndSamplesCurrentFactsWithoutBlockingNewEvents() = runTest {
        val log = log()
        log.record(NaviampMediaInputSource.Session, NaviampMediaInputCommand.Key, key(0))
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
        controller.save()
        runCurrent()
        assertEquals(1, writes)
        assertEquals(NaviampMediaInputSaveState.Saving, controller.state.value)
        val exported = Json.parseToJsonElement(content).jsonObject
        assertEquals(1, exported.getValue("events").jsonArray.size)
        assertEquals("true", exported.getValue("current").jsonObject.getValue("musicActive").jsonPrimitive.content)
        assertEquals(2, log.snapshot().events.size)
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
