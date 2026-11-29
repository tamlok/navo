package app.naviamp.domain.playback

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class BassFileCallbacksTest {
    @Test fun closingReleasesOwnedSourceOnceAndRejectsFurtherReads() {
        var closes = 0
        var reads = 0
        val callbacks = BassFileCallbacks(object : PlaybackRandomAccessSource {
            override val lengthBytes = 3L
            override suspend fun read(offset: Long, count: Int): ByteArray {
                reads++
                return byteArrayOf(1, 2, 3).copyOfRange(offset.toInt(), offset.toInt() + count)
            }
        }, onClose = { closes++ })
        assertTrue(callbacks.seek(1))
        assertContentEquals(byteArrayOf(2, 3), callbacks.read(2))
        callbacks.close()
        callbacks.close()
        assertEquals(1, closes)
        assertFalse(callbacks.seek(0))
        assertContentEquals(byteArrayOf(), callbacks.read(1))
        assertEquals(1, reads)
    }
}
