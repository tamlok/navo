package app.naviamp.presentation

import app.naviamp.audiotags.CloseableAudioByteSource
import app.naviamp.domain.TrackId
import app.naviamp.domain.audio.AudioTag
import app.naviamp.domain.queue.PlaybackQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class NaviampCoreLocalTagPrefetchConcurrencyTest {
    @Test
    fun blockedPrefetchFileReadDoesNotBlockForegroundLyricsAndTags() = runBlocking {
        val fixture = LyricsPrefetchCatalogFixture(this)
        val current = fixture.provider.track
        val next = current.copy(id = TrackId("next"))
        val started = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        val bytes = ByteArray(2 * 417 + 128).apply {
            val header = byteArrayOf(0xff.toByte(), 0xfb.toByte(), 0x90.toByte(), 0x64)
            header.copyInto(this)
            header.copyInto(this, 417)
            "TAG".encodeToByteArray().copyInto(this, size - 128)
            "Current title".encodeToByteArray().copyInto(this, size - 125)
        }
        fixture.localAudioEnabled = true
        fixture.repository.load = { _, id -> if (id == next.id) null else fixture.lyrics(id) }
        fixture.openAudio = { path ->
            object : CloseableAudioByteSource {
                override val lengthBytes = bytes.size.toLong()

                override fun read(position: Long, buffer: ByteArray, offset: Int, count: Int): Int {
                    if (path == next.id.value) {
                        started.complete(Unit)
                        check(release.await(10, TimeUnit.SECONDS)) { "Prefetch reader was not released" }
                        return 0
                    }
                    if (position >= bytes.size) return 0
                    val copied = minOf(count, bytes.size - position.toInt())
                    bytes.copyInto(buffer, offset, position.toInt(), position.toInt() + copied)
                    return copied
                }

                override fun close() = Unit
            }
        }
        try {
            fixture.services.effects.playQueueSelection(PlaybackQueue(listOf(current, next), 0), 0)
            withTimeout(5_000) { started.await() }
            // Native pread is blocking, not a suspend callback. Its request-local metadata mutex
            // must not prevent the foreground reader from publishing current-track content.
            withTimeout(5_000) {
                fixture.services.sidecars.loadForTrack(current)
                fixture.services.sidecars.loadLyrics(current)
            }
            val foreground = fixture.services.sidecars.snapshot()
            assertEquals(current.id.value, foreground.lyrics?.lines?.single()?.text)
            assertTrue(AudioTag("Title", "Current title") in foreground.audioTags.orEmpty())
        } finally {
            release.countDown()
            fixture.services.effects.stop()
        }
    }
}
