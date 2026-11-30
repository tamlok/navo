package app.naviamp.android

import app.naviamp.android.AudioDirectoryTestDocumentsProvider.AUTHORITY as AudioDirectoryFixtureAuthority
import app.naviamp.android.AudioDirectoryTestDocumentsProvider.GRANT_FLAGS as AudioDirectoryGrantFlags
import android.net.Uri
import android.os.Bundle
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.cash.sqldelight.driver.android.AndroidSqliteDriver
import app.naviamp.android.playback.AndroidBassAudioBackend
import app.naviamp.android.playback.AndroidBassJni
import app.naviamp.android.playback.AndroidAudioFileByteSources
import app.naviamp.domain.audio.AudioTag
import app.naviamp.domain.audio.LocalAudioFileTagReader
import app.naviamp.domain.playback.PlaybackLocalAudio
import app.naviamp.domain.cache.AudioStorageFileCollision
import app.naviamp.domain.cache.AudioStorageKind
import app.naviamp.storage.NaviampStorageDatabase
import app.naviamp.storage.NaviampStorageSchema
import app.naviamp.storage.StorageAudioLocations
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import kotlin.math.PI
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AndroidAudioDirectoryInstrumentedTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val resolver = context.contentResolver
    private val effects = AndroidAudioDirectoryEffects(resolver)
    private val trees = mutableListOf<Uri>()
    private val raw = File(context.cacheDir, "audio-directory-${UUID.randomUUID()}").apply { mkdirs() }

    @After
    fun cleanup() {
        fixtureCall("failQueries", extras = Bundle().apply { putBoolean("enabled", false) })
        fixtureCall("pipeReads", extras = Bundle().apply { putBoolean("enabled", false) })
        trees.forEach { tree ->
            resolver.persistedUriPermissions.firstOrNull { it.uri == tree }?.let {
                resolver.releasePersistableUriPermission(tree, AudioDirectoryGrantFlags)
            }
            fixtureCall("removeTree", DocumentsContract.getTreeDocumentId(tree))
        }
        raw.deleteRecursively()
    }

    @Test
    fun safMigrationCacheCleanupAndRestartPreserveRecordedMetadata(): Unit = runBlocking {
        val tree = newTree()
        val downloads = File(raw, "downloads").apply { mkdirs() }
        val cache = File(raw, "cache").apply { mkdirs() }
        val bytes = tinyWav()
        val downloaded = File(downloads, effects.newFileName(".wav")).apply { writeBytes(bytes) }
        val cached = File(cache, effects.newFileName(".wav")).apply { writeBytes(bytes) }
        val unrelated = File(cache, "family-recording.wav").apply { writeBytes(byteArrayOf(7)) }
        val userDocument = DocumentsContract.createDocument(resolver, rootDocument(tree), "audio/wav", "personal.wav")!!
        resolver.openOutputStream(userDocument)!!.use { it.write(byteArrayOf(8)) }
        val databaseName = "audio-locations-${UUID.randomUUID()}.db"
        var driver = AndroidSqliteDriver(NaviampStorageSchema, context, databaseName)
        try {
            var queries = NaviampStorageDatabase(driver).naviampStorageQueries
            queries.upsertDownloadedAudio(
                source_id = "fixture", remote_track_id = "song", quality_key = "original",
                file_path = downloaded.absolutePath, size_bytes = bytes.size.toLong(), content_type = "audio/wav",
                title = "Preserved title", artist_id = "artist", artist_name = "Artist", album_id = "album", album_title = "Album",
                album_release_year = 2024, original_release_year = 2023, duration_seconds = 1,
                cover_art_id = "art", audio_codec = "pcm", audio_bitrate_kbps = 128, audio_content_type = "audio/wav",
                audio_bit_depth = 16, audio_sampling_rate_hz = 8000, favorited_at_iso8601 = "2026-01-01T00:00:00Z", user_rating = 5,
                downloaded_at_epoch_millis = 42, disc_number = 1, track_number = 2, disc_title = "Disc", disc_cover_art_id = "disc-art",
            )
            queries.insertManualDownloadRetention("fixture", "song")
            queries.upsertCachedAudio("fixture", "cached", "original", cached.absolutePath, bytes.size.toLong(), "audio/wav", 40, 41)
            val before = queries.selectAllDownloadedAudio().executeAsOne()
            var locations = StorageAudioLocations(queries, effects, downloads.absolutePath, cache.absolutePath, { 100L })
            val migrated = locations.changeDirectory(AudioStorageKind.Downloads, tree.toString(), useSubfolder = true)
            val cleared = locations.changeDirectory(AudioStorageKind.Cache, tree.toString(), useSubfolder = true)
            assertEquals(0, migrated.pendingCleanupCount)
            assertEquals(0, cleared.pendingCleanupCount)
            assertNotEquals(migrated.directory, cleared.directory)
            assertNotEquals(DocumentsContract.getTreeDocumentId(tree), DocumentsContract.getDocumentId(Uri.parse(migrated.directory)))
            val after = queries.selectAllDownloadedAudio().executeAsOne()
            assertEquals(before.copy(file_path = after.file_path), after)
            assertEquals(listOf("song"), queries.selectManualDownloadRetentionTrackIds("fixture").executeAsList())
            assertContentEquals(bytes, effects.openInputStream(after.file_path).use { it.readBytes() })
            assertEquals(after.file_path, androidAudioFileUri(after.file_path))
            assertFalse(downloaded.exists())
            assertFalse(cached.exists())
            assertTrue(unrelated.exists())
            assertContentEquals(byteArrayOf(8), resolver.openInputStream(userDocument)!!.use { it.readBytes() })
            assertEquals(0L, queries.audioCacheCount().executeAsOne())
            assertTrue(queries.selectPendingAudioFiles().executeAsList().isEmpty())
            driver.close()
            driver = AndroidSqliteDriver(NaviampStorageSchema, context, databaseName)
            queries = NaviampStorageDatabase(driver).naviampStorageQueries
            locations = StorageAudioLocations(queries, AndroidAudioDirectoryEffects(resolver), downloads.absolutePath, cache.absolutePath, { 101L })
            assertEquals(migrated.directory, locations.currentDirectory(AudioStorageKind.Downloads))
            assertEquals(cleared.directory, locations.currentDirectory(AudioStorageKind.Cache))
            assertTrue(locations.exists(queries.selectAllDownloadedAudio().executeAsOne().file_path))
            // An inactive revoked root is retained for recovery, never mistaken for missing data.
            val cacheStore = locations.byteStore(AudioStorageKind.Cache)
            val cacheName = effects.newFileName(".wav")
            val safCache = cacheStore.writeAudioBytes(effects.newFileName(".part"), "failed") { writer ->
                writer.write(bytes, bytes.size)
                cacheName
            }
            queries.upsertCachedAudio("fixture", "cached", "original", safCache.filePath, safCache.sizeBytes, "audio/wav", 40, 41)
            resolver.releasePersistableUriPermission(tree, AudioDirectoryGrantFlags)
            val switched = locations.changeDirectory(AudioStorageKind.Cache, cache.absolutePath, useSubfolder = false)
            assertEquals(1, switched.pendingCleanupCount)
            assertEquals(0L, queries.audioCacheCount().executeAsOne())
            assertEquals(safCache.filePath, queries.selectPendingAudioFiles().executeAsOne().file_path)
            assertEquals(1, locations.reconcilePendingFiles())
        } finally {
            driver.close()
            context.deleteDatabase(databaseName)
        }
    }

    @Test
    fun safNamesAreExactAndCollisionCleanupDeletesOnlyTheCreatedDocument(): Unit = runBlocking {
        val directory = effects.prepareDirectory(newTree().toString(), listOf("Naviamp Downloads"))
        val root = Uri.parse(directory)
        val name = effects.newFileName(".wav")
        val path = effects.filePath(directory, name)
        val one = DocumentsContract.createDocument(resolver, root, "audio/wav", name)!!
        val two = DocumentsContract.createDocument(resolver, root, "audio/wav", name)!!
        assertFailsWith<IllegalStateException> { effects.exists(path) }
        assertFailsWith<IllegalStateException> { effects.delete(path) }
        assertEquals(2, children(root).count { it.second == name })
        DocumentsContract.deleteDocument(resolver, one)
        DocumentsContract.deleteDocument(resolver, two)
        val source = File(raw, effects.newFileName(".wav")).apply { writeBytes(tinyWav()) }
        fixtureCall("duplicateCreate")
        val createCollision = assertFailsWith<AudioStorageFileCollision> { effects.copy(source.absolutePath, path) }
        assertEquals(path, createCollision.path)
        assertEquals(1, children(root).count { it.second == name })
        assertContentEquals(byteArrayOf(9, 8, 7), effects.openInputStream(path).use { it.readBytes() })
        assertFailsWith<AudioStorageFileCollision> { effects.copy(source.absolutePath, path) }
        assertContentEquals(byteArrayOf(9, 8, 7), effects.openInputStream(path).use { it.readBytes() })
        effects.delete(path)
        val store = effects.byteStore(directory)
        val temporaryName = effects.newFileName(".part")
        val beforeCreation = store.audioFilePath(name)
        val saved = store.writeAudioBytes(temporaryName, "failed") { writer -> writer.write(byteArrayOf(1, 2, 3), 3); name }
        assertEquals(beforeCreation, saved.filePath)
        assertFalse(effects.exists(effects.filePath(directory, temporaryName)))
        assertContentEquals(byteArrayOf(1, 2, 3), effects.openInputStream(saved.filePath).use { it.readBytes() })
        effects.delete(saved.filePath)
        fixtureCall("duplicateRename")
        val renameCollision = assertFailsWith<AudioStorageFileCollision> {
            store.writeAudioBytes(temporaryName, "failed") { writer -> writer.write(byteArrayOf(4, 5, 6), 3); name }
        }
        assertEquals(path, renameCollision.path)
        assertEquals(listOf(name), children(root).map { it.second })
        assertContentEquals(byteArrayOf(9, 8, 7), effects.openInputStream(path).use { it.readBytes() })
    }

    @Test
    fun revokedGrantsAndFailedQueriesDoNotReportFilesMissing(): Unit = runBlocking {
        val tree = newTree()
        val directory = effects.prepareDirectory(tree.toString(), listOf("Naviamp Downloads"))
        val path = saveWav(directory)
        val missing = effects.filePath(directory, effects.newFileName(".wav"))
        assertFalse(effects.exists(missing))
        fixtureCall("failQueries", extras = Bundle().apply { putBoolean("enabled", true) })
        assertFailsWith<IllegalStateException> { effects.exists(path) }
        assertFailsWith<IllegalStateException> { effects.delete(path) }
        fixtureCall("failQueries", extras = Bundle().apply { putBoolean("enabled", false) })
        assertTrue(effects.exists(path))
        resolver.releasePersistableUriPermission(tree, AudioDirectoryGrantFlags)
        assertFailsWith<IllegalStateException> { effects.exists(path) }
        assertFailsWith<IllegalStateException> { effects.delete(path) }
        assertFailsWith<IllegalStateException> { effects.prepareDirectory(tree.toString(), listOf("Naviamp Cache")) }
    }

    @Test
    fun nestedNonDirectoriesAndNonSeekableProvidersAreRejected(): Unit = runBlocking {
        val tree = newTree()
        DocumentsContract.createDocument(resolver, rootDocument(tree), "audio/wav", "Naviamp Downloads")!!
        assertFailsWith<IllegalStateException> { effects.prepareDirectory(tree.toString(), listOf("Naviamp Downloads")) }
        val seekTree = newTree()
        fixtureCall("pipeReads", extras = Bundle().apply { putBoolean("enabled", true) })
        assertFailsWith<Exception> { effects.prepareDirectory(seekTree.toString(), listOf("Naviamp Cache")) }
        fixtureCall("pipeReads", extras = Bundle().apply { putBoolean("enabled", false) })
        val directory = effects.prepareDirectory(seekTree.toString(), listOf("Naviamp Cache"))
        assertTrue(children(Uri.parse(directory)).isEmpty(), "Failed probes must remove their own document")
    }

    @Test
    fun bassOpensAllManagedUrlVariantsAndReleasesDescriptorsAfterDecodeAndSeek(): Unit = runBlocking {
        val directory = effects.prepareDirectory(newTree().toString(), listOf("Naviamp Downloads"))
        val path = saveWav(directory)
        val bass = AndroidBassJni.load().getOrThrow()
        val backend = AndroidBassAudioBackend(bass, resolver)
        backend.init().getOrThrow()
        try {
            val openers = listOf(backend::createUrlStream, backend::createUrlDecodeStream, backend::createBoundedUrlDecodeStream)
            for ((index, open) in openers.withIndex()) {
                val handle = open(androidAudioFileUri(path)).getOrThrow()
                try {
                    assertTrue((backend.durationSeconds(handle) ?: 0.0) >= 0.99)
                    backend.seek(handle, 0.25).getOrThrow()
                    if (index > 0) {
                        val samples = FloatArray(128)
                        assertTrue(backend.readFloatData(handle, samples).getOrThrow() > 0)
                        assertTrue(samples.any { it != 0f })
                    }
                } finally { backend.freeStream(handle).getOrThrow() }
                awaitClosedDescriptors()
            }
            val invalidName = effects.newFileName(".wav")
            val invalid = effects.byteStore(directory).writeAudioBytes(effects.newFileName(".part"), "failed") { writer ->
                writer.write(ByteArray(64), 64)
                invalidName
            }
            assertTrue(backend.createBoundedUrlDecodeStream(invalid.filePath).isFailure)
            awaitClosedDescriptors()
        } finally { backend.free().getOrThrow() }
    }

    @Test
    fun descriptorCloseIsIdempotentWhileReadersAreActive(): Unit = runBlocking {
        val directory = effects.prepareDirectory(newTree().toString(), listOf("Naviamp Downloads"))
        val path = saveWav(directory)
        val source = effects.openRandomAccessSource(path)
        val expected = tinyWav()
        assertEquals(expected.size.toLong(), source.lengthBytes)
        assertContentEquals(expected.copyOfRange(44, 76), source.read(44, 32))
        try {
            coroutineScope {
                val start = CompletableDeferred<Unit>()
                val firstRead = CompletableDeferred<Unit>()
                val readers = List(8) {
                    async(Dispatchers.IO) {
                        start.await()
                        repeat(100) {
                            try {
                                assertContentEquals(expected, source.read(0, expected.size))
                                firstRead.complete(Unit)
                            } catch (_: IllegalStateException) {
                                // A read starting after close is rejected, not attempted on a reused FD.
                                return@async
                            }
                        }
                    }
                }
                val closer = async(Dispatchers.IO) {
                    firstRead.await()
                    source.close()
                    source.close()
                }
                start.complete(Unit)
                readers.awaitAll()
                closer.await()
            }
            assertFailsWith<IllegalStateException> { source.read(0, 1) }
        } finally { source.close() }
        awaitClosedDescriptors()
    }

    @Test
    fun sharedTagReaderReadsFileAndSafTailsAndToleratesLostAccess(): Unit = runBlocking {
        val tree = newTree()
        val safDirectory = effects.prepareDirectory(tree.toString(), emptyList())
        val reader = LocalAudioFileTagReader(AndroidAudioFileByteSources(resolver))
        val bytes = ByteArray(64 * 1024 + 128).apply {
            // Two MPEG-1 Layer III frames distinguish audio from arbitrary bytes with a tag tail.
            val header = byteArrayOf(0xff.toByte(), 0xfb.toByte(), 0x90.toByte(), 0x64)
            header.copyInto(this)
            header.copyInto(this, 417)
            "TAG".encodeToByteArray().copyInto(this, size - 128)
            "Stored title".encodeToByteArray().copyInto(this, size - 125)
            "Stored artist".encodeToByteArray().copyInto(this, size - 95)
        }
        for (directory in listOf(raw.path, safDirectory)) {
            val name = effects.newFileName(".mp3")
            val stored = effects.byteStore(directory).writeAudioBytes(effects.newFileName(".part"), "failed") { writer ->
                writer.write(bytes, bytes.size)
                name
            }
            val localAudio = PlaybackLocalAudio(stored.filePath, androidAudioFileUri(stored.filePath), stored.sizeBytes)
            val tags = reader.read(localAudio)
            assertTrue(AudioTag("Title", "Stored title") in tags)
            assertTrue(AudioTag("Artist", "Stored artist") in tags)
            awaitClosedDescriptors()
            if (directory == safDirectory) {
                resolver.releasePersistableUriPermission(tree, AudioDirectoryGrantFlags)
                assertEquals(emptyList(), reader.read(localAudio))
            } else {
                effects.delete(stored.filePath)
                assertEquals(emptyList(), reader.read(localAudio))
            }
        }
        awaitClosedDescriptors()
    }

    private fun newTree(): Uri {
        val tree = Uri.parse(requireNotNull(fixtureCall("newTree", context.packageName).getString("tree")))
        trees += tree
        resolver.takePersistableUriPermission(tree, AudioDirectoryGrantFlags)
        return tree
    }

    private fun fixtureCall(method: String, argument: String? = null, extras: Bundle? = null): Bundle =
        requireNotNull(resolver.call(Uri.parse("content://$AudioDirectoryFixtureAuthority-control"), method, argument, extras))

    private fun rootDocument(tree: Uri): Uri = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))

    private fun children(root: Uri): List<Pair<Uri, String>> {
        val uri = DocumentsContract.buildChildDocumentsUriUsingTree(root, DocumentsContract.getDocumentId(root))
        return resolver.query(uri, arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME), null, null, null)!!.use { cursor ->
            buildList {
                while (cursor.moveToNext()) add(DocumentsContract.buildDocumentUriUsingTree(root, cursor.getString(0)) to cursor.getString(1))
            }
        }
    }

    private suspend fun saveWav(directory: String): String {
        val bytes = tinyWav()
        val name = effects.newFileName(".wav")
        return effects.byteStore(directory).writeAudioBytes(effects.newFileName(".part"), "failed") { writer ->
            writer.write(bytes, bytes.size)
            name
        }.filePath
    }

    private suspend fun awaitClosedDescriptors() {
        withTimeout(2_000) {
            while (fixtureCall("stats").getInt("openDescriptors") != 0) delay(10)
        }
    }
}

private fun tinyWav(): ByteArray {
    val frames = 8_000
    val dataBytes = frames * 2
    return ByteBuffer.allocate(44 + dataBytes).order(ByteOrder.LITTLE_ENDIAN).apply {
        put("RIFF".toByteArray()); putInt(36 + dataBytes); put("WAVEfmt ".toByteArray()); putInt(16)
        putShort(1.toShort()); putShort(1.toShort()); putInt(frames); putInt(frames * 2)
        putShort(2.toShort()); putShort(16.toShort()); put("data".toByteArray()); putInt(dataBytes)
        repeat(frames) { putShort((sin(2.0 * PI * 440.0 * it / frames) * 8_000).toInt().toShort()) }
    }.array()
}
