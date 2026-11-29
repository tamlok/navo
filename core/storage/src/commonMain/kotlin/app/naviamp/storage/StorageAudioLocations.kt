package app.naviamp.storage

import app.naviamp.domain.cache.AudioByteStore
import app.naviamp.domain.cache.AudioByteWriter
import app.naviamp.domain.cache.AudioStorageDirectoryEffects
import app.naviamp.domain.cache.AudioStorageFileCollision
import app.naviamp.domain.cache.AudioStorageKind
import app.naviamp.domain.cache.AudioStorageLocationChange
import app.naviamp.domain.cache.AudioStorageLocations
import app.naviamp.domain.cache.StoredAudioBytes
import app.naviamp.domain.cache.isNaviampOwnedAudioFileName
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** SQL is the commit authority for locations and audio references, including interrupted moves. */
class StorageAudioLocations(
    private val queries: NaviampStorageQueries,
    private val effects: AudioStorageDirectoryEffects,
    initialDownloadDirectory: String,
    initialCacheDirectory: String,
    private val nowEpochMillis: () -> Long,
) : AudioStorageLocations {
    private val mutations = Mutex()

    init {
        queries.transaction {
            seed(AudioStorageKind.Downloads, initialDownloadDirectory)
            seed(AudioStorageKind.Cache, initialCacheDirectory)
            queries.selectAllDownloadedAudio().executeAsList().forEach {
                authorize(AudioStorageKind.Downloads, effects.parentDirectory(it.file_path))
            }
            queries.selectAllCachedAudio().executeAsList().forEach {
                authorize(AudioStorageKind.Cache, effects.parentDirectory(it.file_path))
            }
        }
    }

    private fun seed(kind: AudioStorageKind, directory: String) {
        authorize(kind, directory)
        if (queries.selectActiveAudioStorageDirectory(kind.key).executeAsOneOrNull() == null) activate(kind, directory)
    }

    private fun authorize(kind: AudioStorageKind, directory: String) {
        queries.insertAudioStorageDirectory(kind.key, directory)
    }

    private fun activate(kind: AudioStorageKind, directory: String) {
        queries.deactivateAudioStorageDirectories(kind.key)
        queries.activateAudioStorageDirectory(kind.key, directory)
    }

    override fun currentDirectory(kind: AudioStorageKind): String =
        queries.selectActiveAudioStorageDirectory(kind.key).executeAsOne()

    /** Covers native writes AND their SQL publication, so switching cannot strand a late writer. */
    suspend fun <T> withMutation(block: suspend () -> T): T = mutations.withLock {
        try { block() } finally { reconcilePendingFiles() }
    }

    /** Read/repair transactions share the relocation gate without triggering unrelated cleanup. */
    suspend fun <T> withDirectoryAccess(block: suspend () -> T): T = mutations.withLock { block() }

    fun byteStore(kind: AudioStorageKind): AudioByteStore = object : AudioByteStore {
        private fun current() = effects.byteStore(currentDirectory(kind))
        override fun audioFilePath(fileName: String): String = current().audioFilePath(fileName)
        override suspend fun writeAudioBytes(
            temporaryFileName: String,
            errorMessage: String,
            writeBytes: suspend (AudioByteWriter) -> String,
        ): StoredAudioBytes = current().writeAudioBytes(temporaryFileName, errorMessage, writeBytes)
        override fun deleteAudioBytes(filePath: String) { deleteKnownFile(kind, filePath) }
    }

    fun exists(path: String): Boolean = effects.exists(path)

    fun deleteKnownFile(kind: AudioStorageKind, path: String): Boolean {
        if (!isNaviampOwnedAudioFileName(effects.fileName(path))) return false
        if (queries.selectAudioStorageDirectories(kind.key).executeAsList().none { effects.contains(it, path) }) return false
        return !effects.exists(path) || effects.delete(path)
    }

    /** Inaccessible old roots must neither erase rows nor block work in another available root. */
    fun reconcilePendingFiles(): Int {
        queries.selectPendingAudioFiles().executeAsList().forEach { pending ->
            try {
                if (queries.audioFileReferenceCount(pending.file_path).executeAsOne() > 0L ||
                    deleteKnownFile(if (pending.store_kind == AudioStorageKind.Downloads.key) AudioStorageKind.Downloads else AudioStorageKind.Cache, pending.file_path)) {
                    queries.deletePendingAudioFile(pending.file_path)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // Keep the exact path journaled for the next write, relocation, or process start.
            }
        }
        return queries.selectPendingAudioFiles().executeAsList().size
    }

    override suspend fun changeDirectory(
        kind: AudioStorageKind,
        path: String,
        useSubfolder: Boolean,
    ): AudioStorageLocationChange = withContext(Dispatchers.IO) {
        mutations.withLock {
            val target = effects.prepareDirectory(path, if (useSubfolder) listOf(kind.folderName) else emptyList())
            if (target == currentDirectory(kind)) return@withLock AudioStorageLocationChange(target, reconcilePendingFiles())
            val other = if (kind == AudioStorageKind.Downloads) AudioStorageKind.Cache else AudioStorageKind.Downloads
            require(target != currentDirectory(other)) { "Download and cache directories must be different" }
            authorize(kind, target)
            reconcilePendingFiles()
            if (kind == AudioStorageKind.Downloads) migrateDownloads(target) else discardCache(target)
            AudioStorageLocationChange(target, reconcilePendingFiles())
        }
    }

    private suspend fun migrateDownloads(target: String) {
        val copies = mutableListOf<Pair<Downloaded_audio, String>>()
        try {
            for (row in queries.selectAllDownloadedAudio().executeAsList()) {
                if (effects.contains(target, row.file_path)) continue
                check(effects.exists(row.file_path)) { "A downloaded file is unavailable" }
                val originalName = effects.fileName(row.file_path)
                require(isNaviampOwnedAudioFileName(originalName)) { "Unrecognized downloaded file" }
                val destination = effects.filePath(target, effects.newFileName(originalName.substringAfterLast('.')))
                if (effects.exists(destination)) throw AudioStorageFileCollision(destination)
                queries.insertPendingAudioFile(destination, AudioStorageKind.Downloads.key, nowEpochMillis())
                copies += row to destination
                try {
                    check(effects.copy(row.file_path, destination) == row.size_bytes) { "Downloaded file copy is incomplete" }
                } catch (collision: AudioStorageFileCollision) {
                    queries.deletePendingAudioFile(collision.path)
                    throw collision
                }
            }
            queries.transaction {
                copies.forEach { (row, destination) ->
                    queries.relocateDownloadedAudio(destination, row.source_id, row.remote_track_id, row.quality_key, row.file_path)
                    queries.insertPendingAudioFile(row.file_path, AudioStorageKind.Downloads.key, nowEpochMillis())
                }
                activate(AudioStorageKind.Downloads, target)
            }
        } finally {
            // Referenced destinations survive; failed/uncommitted copies and obsolete sources do not.
            withContext(NonCancellable) { reconcilePendingFiles() }
        }
    }

    private fun discardCache(target: String) {
        queries.transaction {
            queries.selectAllCachedAudio().executeAsList().forEach { row ->
                queries.insertPendingAudioFile(row.file_path, AudioStorageKind.Cache.key, nowEpochMillis())
                queries.deleteCachedAudio(row.source_id, row.remote_track_id, row.quality_key)
            }
            activate(AudioStorageKind.Cache, target)
        }
    }
}
