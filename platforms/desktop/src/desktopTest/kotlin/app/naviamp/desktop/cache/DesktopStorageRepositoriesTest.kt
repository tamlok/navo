package app.naviamp.desktop

import app.naviamp.storage.PassthroughStorageCredentialProtector
import app.naviamp.storage.StorageDatabaseLocation
import app.naviamp.domain.Track
import app.naviamp.domain.TrackId
import app.naviamp.domain.cache.AudioStorageFileCollision
import app.naviamp.domain.cache.AudioStorageKind
import app.naviamp.domain.cache.isNaviampOwnedAudioFileName
import app.naviamp.domain.settings.PlaybackSessionSettings
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import kotlin.io.path.exists
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

class DesktopStorageRepositoriesTest {
    @Test
    fun composesFocusedRepositoriesAndMaintenanceOverOneSharedDatabase() {
        val root = Files.createTempDirectory("naviamp-desktop-storage-repositories")
        val audio = Files.createDirectories(root.resolve("audio"))
        val downloads = Files.createDirectories(root.resolve("downloads"))
        val trackedEviction = Files.write(audio.resolve("00000000000000000000000000000001.audio"), byteArrayOf(1, 2, 3))
        val trackedConvertedEviction = Files.write(audio.resolve("00000000000000000000000000000002.opus"), byteArrayOf(1, 2, 3))
        val trackedCache = Files.write(audio.resolve("00000000000000000000000000000003.audio"), byteArrayOf(1, 2, 3))
        val trackedConvertedCache = Files.write(audio.resolve("00000000000000000000000000000004.opus"), byteArrayOf(1, 2, 3))
        val databasePathThatIsNotAFile = Files.createDirectories(audio.resolve("not-a-file"))
        val unrelatedCache = Files.write(audio.resolve("music-library-track.flac"), byteArrayOf(4, 5, 6))
        val unrelatedCacheNested = Files.write(
            Files.createDirectories(audio.resolve("album")).resolve("track.flac"),
            byteArrayOf(7, 8, 9),
        )
        val trackedDownload = Files.write(downloads.resolve("00000000000000000000000000000005.audio"), byteArrayOf(10, 11, 12))
        val trackedConvertedDownload = Files.write(downloads.resolve("00000000000000000000000000000006.opus"), byteArrayOf(10, 11, 12))
        Files.write(downloads.resolve("orphaned-download.bin"), byteArrayOf(4, 5, 6))
        val unrelatedConvertedDownload = Files.write(downloads.resolve("personal-conversion.opus"), byteArrayOf(4, 5, 6))
        val unrelatedDownloadNested = Files.write(
            Files.createDirectories(downloads.resolve("artist")).resolve("song.mp3"),
            byteArrayOf(13, 14, 15),
        )
        val legacyCache = Files.write(root.resolve("cache.db"), byteArrayOf(16, 17, 18))
        val legacyStorage = Files.write(root.resolve("legacy-storage.db"), byteArrayOf(19, 20, 21))

        DesktopStorageRepositories.open(
            location = StorageDatabaseLocation(root.toString(), "storage.db"),
            audioCacheDirectory = audio,
            downloadDirectory = downloads,
            nowEpochMillis = { 7L },
            credentialProtector = PassthroughStorageCredentialProtector,
            legacyDatabaseFilesOnReset = listOf(legacyCache, legacyStorage),
        ).use { repositories ->
            val queries = repositories.database.naviampStorageQueries
            queries.upsertCachedAudio(
                source_id = "source",
                remote_track_id = "eviction-track",
                quality_key = "original",
                file_path = trackedEviction.toString(),
                size_bytes = Files.size(trackedEviction),
                content_type = "audio/mpeg",
                created_at_epoch_millis = 6L,
                last_accessed_epoch_millis = 6L,
            )
            queries.upsertCachedAudio(
                source_id = "source",
                remote_track_id = "cached-track",
                quality_key = "original",
                file_path = trackedCache.toString(),
                size_bytes = Files.size(trackedCache),
                content_type = "audio/mpeg",
                created_at_epoch_millis = 7L,
                last_accessed_epoch_millis = 7L,
            )
            queries.upsertCachedAudio(
                source_id = "source",
                remote_track_id = "converted-eviction-track",
                quality_key = "transcoded:opus:128",
                file_path = trackedConvertedEviction.toString(),
                size_bytes = Files.size(trackedConvertedEviction),
                content_type = "audio/ogg",
                created_at_epoch_millis = 6L,
                last_accessed_epoch_millis = 6L,
            )
            queries.upsertCachedAudio(
                source_id = "source",
                remote_track_id = "converted-cached-track",
                quality_key = "transcoded:opus:128",
                file_path = trackedConvertedCache.toString(),
                size_bytes = Files.size(trackedConvertedCache),
                content_type = "audio/ogg",
                created_at_epoch_millis = 8L,
                last_accessed_epoch_millis = 8L,
            )
            queries.upsertCachedAudio(
                source_id = "source",
                remote_track_id = "invalid-directory-track",
                quality_key = "original",
                file_path = databasePathThatIsNotAFile.toString(),
                size_bytes = 0L,
                content_type = "audio/mpeg",
                created_at_epoch_millis = 9L,
                last_accessed_epoch_millis = 9L,
            )
            queries.upsertDownloadedAudio(
                source_id = "source",
                remote_track_id = "downloaded-track",
                quality_key = "original",
                file_path = trackedDownload.toString(),
                size_bytes = Files.size(trackedDownload),
                content_type = "audio/mpeg",
                title = "Track",
                artist_id = null,
                artist_name = "Artist",
                album_id = null,
                album_title = null,
                album_release_year = null,
                original_release_year = null,
                duration_seconds = null,
                cover_art_id = null,
                audio_codec = null,
                audio_bitrate_kbps = null,
                audio_content_type = null,
                audio_bit_depth = null,
                audio_sampling_rate_hz = null,
                favorited_at_iso8601 = null,
                user_rating = null,
                downloaded_at_epoch_millis = 7L,
                disc_number = null, track_number = null, disc_title = null, disc_cover_art_id = null,
            )
            queries.upsertDownloadedAudio(
                source_id = "source",
                remote_track_id = "converted-downloaded-track",
                quality_key = "transcoded:opus:128",
                file_path = trackedConvertedDownload.toString(),
                size_bytes = Files.size(trackedConvertedDownload),
                content_type = "audio/ogg",
                title = "Converted Track",
                artist_id = null,
                artist_name = "Artist",
                album_id = null,
                album_title = null,
                album_release_year = null,
                original_release_year = null,
                duration_seconds = null,
                cover_art_id = null,
                audio_codec = "opus",
                audio_bitrate_kbps = 128L,
                audio_content_type = "audio/ogg",
                audio_bit_depth = null,
                audio_sampling_rate_hz = null,
                favorited_at_iso8601 = null,
                user_rating = null,
                downloaded_at_epoch_millis = 8L,
                disc_number = null, track_number = null, disc_title = null, disc_cover_art_id = null,
            )
            repositories.providerResponseRows.upsertResponse(
                cacheKey = "response",
                providerId = "provider",
                resourceType = "album",
                resourceId = "1",
                payload = "{}",
                createdAtEpochMillis = 7L,
                lastAccessedEpochMillis = 7L,
            )

            assertEquals(1L, repositories.maintenance.stats().responseCount)
            assertEquals(audio.toAbsolutePath().toString(), repositories.maintenance.stats().audioCacheDirectory)
            repositories.updateAudioCacheLimit(6L)
            assertEquals(6L, repositories.maintenance.stats().maxAudioBytes)
            assertFalse(trackedEviction.exists())
            assertFalse(trackedConvertedEviction.exists())
            assertTrue(trackedCache.exists())
            assertTrue(trackedConvertedCache.exists())
            assertTrue(unrelatedCache.exists())
            assertTrue(unrelatedCacheNested.exists())
            repositories.playbackSessions.savePlaybackSession(
                PlaybackSessionSettings.fromTracks(
                    listOf(
                        Track(
                            id = TrackId("track"),
                            title = "Track",
                            artistName = "Artist",
                            albumTitle = null,
                            durationSeconds = null,
                            coverArtId = null,
                            audioInfo = null,
                            replayGain = null,
                        ),
                    ),
                    currentIndex = 0,
                ),
                "source",
            )
            assertEquals(
                "track",
                repositories.playbackSessions.loadPlaybackSession("source")?.currentTrack()?.id?.value,
            )

            repositories.maintenance.clearCacheData()

            assertEquals(0L, repositories.maintenance.stats().responseCount)
            assertFalse(trackedCache.exists())
            assertFalse(trackedConvertedCache.exists())
            assertTrue(databasePathThatIsNotAFile.exists())
            assertTrue(unrelatedCache.exists())
            assertTrue(unrelatedCacheNested.exists())

            repositories.maintenance.clearAll()

            assertFalse(trackedDownload.exists())
            assertFalse(trackedConvertedDownload.exists())
            assertTrue(downloads.resolve("orphaned-download.bin").exists())
            assertTrue(unrelatedConvertedDownload.exists())
            assertTrue(unrelatedDownloadNested.exists())
            assertFalse(legacyCache.exists())
            assertFalse(legacyStorage.exists())
            assertEquals(0L, repositories.maintenance.stats().downloadBytes)
        }

        root.toFile().deleteRecursively()
    }

    @Test
    fun nativeDirectoryCopyIsExclusiveAndPreservesSource(): Unit = runBlocking {
        val root = Files.createTempDirectory("naviamp-desktop-directory-effects")
        try {
            val effects = DesktopAudioDirectoryEffects()
            val directory = effects.prepareDirectory(root.resolve(".").toString(), listOf("audio"))
            assertEquals(root.resolve("audio").toRealPath().toString(), directory)
            Files.list(Path.of(directory)).use { assertEquals(0L, it.count()) }
            val source = Files.write(root.resolve("source.opus"), byteArrayOf(1, 3, 5, 7))
            val name = effects.newFileName("opus")
            assertTrue(isNaviampOwnedAudioFileName(name))
            assertEquals(32, name.substringBefore('.').length)
            val destination = effects.filePath(directory, name)

            assertEquals(4L, effects.copy(source.toString(), destination))
            assertContentEquals(byteArrayOf(1, 3, 5, 7), Files.readAllBytes(Path.of(destination)))
            assertContentEquals(byteArrayOf(1, 3, 5, 7), Files.readAllBytes(source))
            assertFailsWith<AudioStorageFileCollision> { effects.copy(source.toString(), destination) }
            assertContentEquals(byteArrayOf(1, 3, 5, 7), Files.readAllBytes(Path.of(destination)))
            assertTrue(effects.contains(directory, destination))
            assertFalse(effects.contains(directory, source.toString()))
            assertFalse(effects.contains(directory, Path.of(directory).resolve("nested").resolve(name).toString()))
            assertTrue(effects.delete(destination))
            assertFalse(effects.exists(destination))
            assertTrue(source.exists())

            Files.delete(Path.of(directory))
            assertFailsWith<NoSuchFileException> { effects.exists(destination) }
            assertFailsWith<NoSuchFileException> { effects.delete(destination) }
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Test
    fun changingDirectoriesMigratesDownloadsDiscardsCacheAndRestoresCommittedRoots() = runBlocking {
        val root = Files.createTempDirectory("naviamp-desktop-relocation")
        try {
            val cache = Files.createDirectories(root.resolve("cache"))
            val downloads = Files.createDirectories(root.resolve("downloads"))
            val newParent = Files.createDirectories(root.resolve("custom"))
            val payload = byteArrayOf(2, 4, 6, 8)
            val oldDownload = Files.write(downloads.resolve("00000000000000000000000000000011.opus"), payload)
            val oldCache = Files.write(cache.resolve("00000000000000000000000000000012.audio"), byteArrayOf(9))
            val personalDownload = Files.write(downloads.resolve("personal.opus"), byteArrayOf(10))
            val personalCache = Files.write(cache.resolve("personal.flac"), byteArrayOf(11))
            val unrecordedOwnedName = Files.write(cache.resolve("00000000000000000000000000000013.audio"), byteArrayOf(12))
            val targetUnrelated = Files.write(newParent.resolve("notes.txt"), byteArrayOf(13))
            val location = StorageDatabaseLocation(root.toString(), "storage.db")
            var migratedPath = ""
            var activeDownloads = ""
            var activeCache = ""

            DesktopStorageRepositories.open(
                location = location,
                audioCacheDirectory = cache,
                downloadDirectory = downloads,
                credentialProtector = PassthroughStorageCredentialProtector,
            ).use { repositories ->
                val queries = repositories.database.naviampStorageQueries
                queries.upsertDownloadedAudio(
                    source_id = "source", remote_track_id = "track", quality_key = "transcoded:opus:128",
                    file_path = oldDownload.toString(), size_bytes = payload.size.toLong(), content_type = "audio/ogg",
                    title = "Preserved title", artist_id = "artist", artist_name = "Artist", album_id = "album",
                    album_title = "Album", album_release_year = 2001L, original_release_year = 2000L,
                    duration_seconds = 2L, cover_art_id = "cover", audio_codec = "opus", audio_bitrate_kbps = 128L,
                    audio_content_type = "audio/ogg", audio_bit_depth = null, audio_sampling_rate_hz = 48000L,
                    favorited_at_iso8601 = "2026-01-01T00:00:00Z", user_rating = 4L, downloaded_at_epoch_millis = 7L,
                    disc_number = 1L, track_number = 2L, disc_title = "Disc", disc_cover_art_id = "disc-cover",
                )
                queries.upsertCachedAudio(
                    source_id = "source", remote_track_id = "cached", quality_key = "original",
                    file_path = oldCache.toString(), size_bytes = 1L, content_type = "audio/mpeg",
                    created_at_epoch_millis = 7L, last_accessed_epoch_millis = 7L,
                )
                val original = queries.selectAllDownloadedAudio().executeAsOne()
                val downloadChange = repositories.audioLocations.changeDirectory(AudioStorageKind.Downloads, newParent.toString(), true)
                activeDownloads = downloadChange.directory
                assertEquals(0, downloadChange.pendingCleanupCount)
                val migrated = queries.selectAllDownloadedAudio().executeAsOne()
                migratedPath = migrated.file_path
                assertEquals(original.copy(file_path = migratedPath), migrated)
                assertContentEquals(payload, Files.readAllBytes(Path.of(migratedPath)))
                assertFalse(oldDownload.exists())
                assertEquals(activeDownloads, Path.of(migratedPath).parent.toString())
                assertEquals(activeDownloads, repositories.maintenance.stats().downloadDirectory)
                assertEquals(activeDownloads, Path.of(repositories.downloadBytes.audioFilePath("next.audio")).parent.toString())

                val cacheChange = repositories.audioLocations.changeDirectory(AudioStorageKind.Cache, newParent.toString(), true)
                activeCache = cacheChange.directory
                assertEquals(0, cacheChange.pendingCleanupCount)
                assertTrue(queries.selectAllCachedAudio().executeAsList().isEmpty())
                assertFalse(oldCache.exists())
                Files.list(Path.of(activeCache)).use { assertEquals(0L, it.count()) }
                assertEquals(activeCache, repositories.maintenance.stats().audioCacheDirectory)
                assertEquals(activeCache, Path.of(repositories.audioCacheBytes.audioFilePath("next.audio")).parent.toString())
                assertTrue(personalDownload.exists())
                assertTrue(personalCache.exists())
                assertTrue(unrecordedOwnedName.exists())
                assertTrue(targetUnrelated.exists())
            }

            DesktopStorageRepositories.open(
                location = location,
                audioCacheDirectory = cache,
                downloadDirectory = downloads,
                credentialProtector = PassthroughStorageCredentialProtector,
            ).use { reopened ->
                assertEquals(activeDownloads, reopened.audioLocations.currentDirectory(AudioStorageKind.Downloads))
                assertEquals(activeCache, reopened.audioLocations.currentDirectory(AudioStorageKind.Cache))
                assertEquals(migratedPath, reopened.database.naviampStorageQueries.selectAllDownloadedAudio().executeAsOne().file_path)
                assertContentEquals(payload, Files.readAllBytes(Path.of(migratedPath)))
                val pending = Files.write(downloads.resolve("00000000000000000000000000000014.part"), byteArrayOf(14))
                assertTrue(reopened.audioLocations.deleteKnownFile(AudioStorageKind.Downloads, pending.toString()))
                assertFalse(pending.exists())
                reopened.maintenance.clearAll()
                assertFalse(Path.of(migratedPath).exists())
                assertTrue(personalDownload.exists())
                assertTrue(personalCache.exists())
                assertTrue(unrecordedOwnedName.exists())
                assertTrue(targetUnrelated.exists())
            }
        } finally {
            root.toFile().deleteRecursively()
        }
    }
}
