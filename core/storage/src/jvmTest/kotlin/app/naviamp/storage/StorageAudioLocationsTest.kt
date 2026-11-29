package app.naviamp.storage

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import app.naviamp.domain.cache.*
import app.naviamp.domain.TrackId
import app.naviamp.domain.StreamQuality
import app.naviamp.domain.network.SharedHttpClient
import app.naviamp.domain.network.SharedHttpResponse
import kotlinx.coroutines.Dispatchers
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import java.io.ByteArrayOutputStream
import kotlin.test.*

class StorageAudioLocationsTest {
    @Test fun staleDownloadLookupCannotDeleteTheRelocatedRowOrFile() = runBlocking {
        for (specificQuality in listOf(false, true)) fixture { f ->
            val original = f.download("one")
            val observed = CountDownLatch(1)
            val committed = CountDownLatch(1)
            val intercept = AtomicBoolean(true)
            f.files.onExists = { path ->
                if (path == original && intercept.compareAndSet(true, false)) {
                    observed.countDown()
                    check(committed.await(5, TimeUnit.SECONDS))
                }
            }
            val store = f.audioStore()
            val lookup = async(Dispatchers.IO) {
                if (specificQuality) store.downloadedAudioFile("source", TrackId("one"), StreamQuality.Original)
                else store.downloadedAudioFile("source", TrackId("one"))
            }
            try {
                assertTrue(observed.await(5, TimeUnit.SECONDS))
                f.locations.changeDirectory(AudioStorageKind.Downloads, "/new", false)
            } finally { committed.countDown() }
            val result = assertNotNull(lookup.await())
            val row = f.queries.selectAllDownloadedAudio().executeAsOne()
            assertEquals(row.file_path, result.filePath)
            assertTrue(row.file_path.startsWith("/new/"))
            assertContentEquals(byteArrayOf(1, 2, 3), f.files.files[row.file_path])
        }
    }

    @Test fun staleCacheLookupCannotDeleteANewCacheEntryAfterSwitch() = runBlocking {
        fixture { f ->
            val original = "/cache/${f.files.newFileName("flac")}"
            f.files.files[original] = byteArrayOf(1)
            f.queries.upsertCachedAudio("source", "one", "original", original, 1, "audio/flac", 1, 1)
            val observed = CountDownLatch(1)
            val committed = CountDownLatch(1)
            val intercept = AtomicBoolean(true)
            f.files.onExists = { path ->
                if (path == original && intercept.compareAndSet(true, false)) {
                    observed.countDown()
                    check(committed.await(5, TimeUnit.SECONDS))
                }
            }
            val lookup = async(Dispatchers.IO) { f.audioStore().cachedAudioFile("source", TrackId("one")) }
            val replacement = "/new/${f.files.newFileName("flac")}"
            try {
                assertTrue(observed.await(5, TimeUnit.SECONDS))
                f.locations.changeDirectory(AudioStorageKind.Cache, "/new", false)
                f.files.files[replacement] = byteArrayOf(4, 5)
                f.queries.upsertCachedAudio("source", "one", "original", replacement, 2, "audio/flac", 2, 2)
            } finally { committed.countDown() }
            assertEquals(replacement, assertNotNull(lookup.await()).filePath)
            assertEquals(replacement, f.queries.selectAllCachedAudio().executeAsOne().file_path)
            assertContentEquals(byteArrayOf(4, 5), f.files.files[replacement])
        }
    }

    @Test fun pruningIsSourceScopedAndDoesNotTreatAccessFailureAsDeletion() = runBlocking {
        fixture { f ->
            val missing = f.download("missing")
            val valid = f.download("valid")
            val other = f.download("other", "other-source")
            f.files.files.remove(missing)
            val store = f.audioStore()
            assertEquals(1, store.pruneMissingDownloadedAudio("source"))
            assertEquals(setOf(valid, other), f.queries.selectAllDownloadedAudio().executeAsList().map { it.file_path }.toSet())
            f.files.denied += "/downloads"
            assertFails { store.pruneMissingDownloadedAudio("source") }
            assertEquals(setOf(valid, other), f.queries.selectAllDownloadedAudio().executeAsList().map { it.file_path }.toSet())
        }
    }

    @Test fun migratesEverySourceWithoutOverwritingMetadataOrUnrelatedFiles() = runBlocking {
        fixture { f ->
            val first = f.download("one", "source-a")
            val second = f.download("two", "source-b")
            f.files.files["/new/keep.flac"] = byteArrayOf(9)
            f.files.onCopy = { _, _ -> f.driver.execute(null, "UPDATE downloaded_audio SET user_rating = 5 WHERE remote_track_id = 'one'", 0) }
            val result = f.locations.changeDirectory(AudioStorageKind.Downloads, "/new", false)
            val rows = f.queries.selectAllDownloadedAudio().executeAsList()
            assertEquals("/new", result.directory)
            assertEquals(0, result.pendingCleanupCount)
            assertEquals(setOf("source-a", "source-b"), rows.map { it.source_id }.toSet())
            assertEquals(5L, rows.first { it.remote_track_id == "one" }.user_rating)
            rows.forEach { assertContentEquals(byteArrayOf(1, 2, 3), f.files.files[it.file_path]) }
            assertFalse(f.files.exists(first))
            assertFalse(f.files.exists(second))
            assertContentEquals(byteArrayOf(9), f.files.files["/new/keep.flac"])
            val reopened = f.reopen()
            assertEquals("/new", reopened.currentDirectory(AudioStorageKind.Downloads))
        }
    }

    @Test fun failedOrCancelledCopyKeepsOriginalFilesRowsAndDirectory() = runBlocking {
        for (cancel in listOf(false, true)) fixture { f ->
            val paths = setOf(f.download("one"), f.download("two"))
            val before = f.queries.selectAllDownloadedAudio().executeAsList()
            var count = 0
            f.files.onCopy = { _, _ -> if (++count == 2) { if (cancel) throw CancellationException("cancelled") else error("full disk") } }
            assertFails { f.locations.changeDirectory(AudioStorageKind.Downloads, "/new", false) }
            assertEquals(before, f.queries.selectAllDownloadedAudio().executeAsList())
            assertEquals("/downloads", f.locations.currentDirectory(AudioStorageKind.Downloads))
            assertEquals(paths, f.files.files.keys)
            assertTrue(f.queries.selectPendingAudioFiles().executeAsList().isEmpty())
        }
    }

    @Test fun removalDuringCopyIsNotResurrected() = runBlocking {
        fixture { f ->
            f.download("one")
            f.files.onCopy = { _, _ -> f.queries.deleteDownloadedAudio("source", "one", "original") }
            f.locations.changeDirectory(AudioStorageKind.Downloads, "/new", false)
            assertTrue(f.queries.selectAllDownloadedAudio().executeAsList().isEmpty())
            assertTrue(f.files.files.isEmpty())
        }
    }

    @Test fun cacheSwitchDiscardsOnlyCacheAndRetriesLockedOldFiles() = runBlocking {
        fixture { f ->
            val download = f.download("one")
            val cached = "/cache/${"a".repeat(32)}.flac"
            f.files.files[cached] = byteArrayOf(4, 5)
            f.files.files["/cache/keep.txt"] = byteArrayOf(8)
            f.queries.upsertCachedAudio("source", "cached", "original", cached, 2, "audio/flac", 1, 1)
            f.files.locked += cached
            val result = f.locations.changeDirectory(AudioStorageKind.Cache, "/new", true)
            assertEquals("/new/Naviamp Cache", result.directory)
            assertEquals(1, result.pendingCleanupCount)
            assertTrue(f.queries.selectAllCachedAudio().executeAsList().isEmpty())
            assertEquals(0, f.files.copyCount)
            assertTrue(f.files.exists(download))
            f.files.locked.clear()
            assertEquals(0, f.reopen().reconcilePendingFiles())
            assertFalse(f.files.exists(cached))
            assertContentEquals(byteArrayOf(8), f.files.files["/cache/keep.txt"])
        }
    }

    @Test fun lostPermissionPreservesCatalogAndDoesNotBlockOtherJournalCleanup() = runBlocking {
        fixture { f ->
            val original = f.download("one")
            val old = "/cache/${"b".repeat(32)}.flac"
            f.files.files[old] = byteArrayOf(3)
            f.queries.insertPendingAudioFile(old, "cache", 1)
            f.queries.insertPendingAudioFile(original, "download", 1)
            f.files.denied += "/cache"
            assertEquals(1, f.locations.reconcilePendingFiles())
            assertEquals(original, f.queries.selectAllDownloadedAudio().executeAsOne().file_path)
            f.files.denied += "/downloads"
            assertFails { f.locations.changeDirectory(AudioStorageKind.Downloads, "/new", false) }
            assertEquals(original, f.queries.selectAllDownloadedAudio().executeAsOne().file_path)
            assertEquals("/downloads", f.locations.currentDirectory(AudioStorageKind.Downloads))
        }
    }

    @Test fun restartRemovesUncommittedCopyButKeepsCommittedAudio() = runBlocking {
        fixture { f ->
            val original = f.download("one")
            val abandoned = "/new/${"c".repeat(32)}.flac"
            f.files.roots += "/new"
            f.files.files[abandoned] = byteArrayOf(1, 2, 3)
            f.queries.insertAudioStorageDirectory("download", "/new")
            f.queries.insertPendingAudioFile(abandoned, "download", 1)
            assertEquals(0, f.reopen().reconcilePendingFiles())
            assertTrue(f.files.exists(original))
            assertFalse(f.files.exists(abandoned))
            assertEquals("/downloads", f.locations.currentDirectory(AudioStorageKind.Downloads))
        }
    }

    @Test fun collisionDoesNotDeleteUnownedDestination() = runBlocking {
        fixture { f ->
            val original = f.download("one")
            var collidingPath: String? = null
            f.files.onCopy = { _, target ->
                collidingPath = target
                f.files.files[target] = byteArrayOf(9)
                throw AudioStorageFileCollision(target)
            }
            assertFailsWith<AudioStorageFileCollision> { f.locations.changeDirectory(AudioStorageKind.Downloads, "/new", false) }
            assertTrue(f.files.exists(original))
            assertContentEquals(byteArrayOf(9), f.files.files[collidingPath])
            assertTrue(f.queries.selectPendingAudioFiles().executeAsList().isEmpty())
        }
    }

    @Test fun relocationWaitsForWriterPublicationBeforeTakingSnapshot() = runBlocking {
        fixture { f ->
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val writer = async { f.locations.withMutation { entered.complete(Unit); release.await(); f.download("late") } }
            entered.await()
            val relocation = async { f.locations.changeDirectory(AudioStorageKind.Downloads, "/new", false) }
            release.complete(Unit)
            val old = writer.await()
            relocation.await()
            val saved = f.queries.selectAllDownloadedAudio().executeAsOne()
            assertTrue(saved.file_path.startsWith("/new/"))
            assertFalse(f.files.exists(old))
            assertContentEquals(byteArrayOf(1, 2, 3), f.files.files[saved.file_path])
        }
    }

    @Test fun sameRootDoesNotCopyAndOtherStoreRootIsRejected() = runBlocking {
        fixture { f ->
            val original = f.download("one")
            f.locations.changeDirectory(AudioStorageKind.Downloads, "/downloads", false)
            assertFails { f.locations.changeDirectory(AudioStorageKind.Downloads, "/cache", false) }
            assertEquals(0, f.files.copyCount)
            assertEquals(original, f.queries.selectAllDownloadedAudio().executeAsOne().file_path)
        }
    }

    private suspend fun fixture(block: suspend (Fixture) -> Unit) {
        val f = Fixture()
        try { block(f) } finally { f.driver.close() }
    }

    private class Fixture {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).also(NaviampStorageDatabase.Schema::create)
        val queries = NaviampStorageDatabase(driver).naviampStorageQueries
        val files = Files()
        val locations = reopen()
        fun reopen() = StorageAudioLocations(queries, files, "/downloads", "/cache") { 1L }
        fun audioStore() = StorageAudioStore(
            queries, AudioByteStoreService(locations.byteStore(AudioStorageKind.Cache), LocationTestNoNetwork),
            AudioByteStoreService(locations.byteStore(AudioStorageKind.Downloads), LocationTestNoNetwork), { 1L },
            files::exists, files::exists,
            { locations.deleteKnownFile(AudioStorageKind.Cache, it) },
            { locations.deleteKnownFile(AudioStorageKind.Downloads, it) },
            maxAudioCacheBytes = Long.MAX_VALUE, audioLocations = locations,
        )
        fun download(id: String, source: String = "source"): String {
            val path = "/downloads/${files.newFileName("flac")}"
            files.files[path] = byteArrayOf(1, 2, 3)
            driver.execute(null, "INSERT INTO downloaded_audio(source_id, remote_track_id, quality_key, file_path, size_bytes, title, artist_name, downloaded_at_epoch_millis) VALUES ('$source', '$id', 'original', '$path', 3, '$id', 'Artist', 1)", 0)
            return path
        }
    }

    private class Files : AudioStorageDirectoryEffects {
        val files = linkedMapOf<String, ByteArray>()
        val roots = mutableSetOf("/downloads", "/cache")
        val denied = mutableSetOf<String>()
        val locked = mutableSetOf<String>()
        var onCopy: (String, String) -> Unit = { _, _ -> }
        var onExists: (String) -> Unit = {}
        var copyCount = 0
        private var serial = 0
        override suspend fun prepareDirectory(parent: String, childNames: List<String>): String =
            (listOf(parent) + childNames).joinToString("/").also { roots += it }
        override fun parentDirectory(path: String) = path.substringBeforeLast('/')
        override fun filePath(directory: String, fileName: String) = "$directory/$fileName"
        override fun fileName(path: String) = path.substringAfterLast('/')
        override fun contains(directory: String, path: String) = parentDirectory(path) == directory
        override fun exists(path: String): Boolean {
            onExists(path)
            check(parentDirectory(path) !in denied) { "Permission lost" }
            return path in files
        }
        override suspend fun copy(source: String, destination: String): Long {
            copyCount++
            if (exists(destination)) throw AudioStorageFileCollision(destination)
            files[destination] = files.getValue(source).copyOf()
            onCopy(source, destination)
            return files.getValue(destination).size.toLong()
        }
        override fun delete(path: String): Boolean = if (path in locked) false else { files.remove(path); true }
        override fun newFileName(extension: String) = (++serial).toString(16).padStart(32, '0') + ".$extension"
        override fun byteStore(directory: String): AudioByteStore = object : AudioByteStore {
            override fun audioFilePath(fileName: String) = filePath(directory, fileName)
            override suspend fun writeAudioBytes(temporaryFileName: String, errorMessage: String, writeBytes: suspend (AudioByteWriter) -> String): StoredAudioBytes {
                val bytes = ByteArrayOutputStream()
                val name = writeBytes(AudioByteWriter { value, count -> bytes.write(value, 0, count) })
                val path = filePath(directory, name)
                files[path] = bytes.toByteArray()
                return StoredAudioBytes(path, bytes.size().toLong())
            }
            override fun deleteAudioBytes(filePath: String) { delete(filePath) }
        }
    }
}

private object LocationTestNoNetwork : SharedHttpClient {
    override suspend fun get(url: String, headers: Map<String, String>): String? = error("Unexpected network")
    override suspend fun getBytes(url: String, headers: Map<String, String>): ByteArray? = error("Unexpected network")
    override suspend fun getResponse(url: String, headers: Map<String, String>): SharedHttpResponse? = error("Unexpected network")
    override suspend fun download(url: String, headers: Map<String, String>, writeChunk: suspend (ByteArray, Int) -> Unit): Boolean = error("Unexpected network")
}
