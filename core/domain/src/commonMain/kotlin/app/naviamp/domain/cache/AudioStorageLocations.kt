package app.naviamp.domain.cache

import app.naviamp.domain.settings.CacheSettings

enum class AudioStorageKind(val key: String, val folderName: String) {
    Downloads("download", "Naviamp Downloads"),
    Cache("cache", "Naviamp Cache"),
}

data class AudioStorageLocationChange(val directory: String, val pendingCleanupCount: Int)

/** Device-local storage. A successful change has committed both file references and the active root. */
interface AudioStorageLocations {
    fun currentDirectory(kind: AudioStorageKind): String
    suspend fun changeDirectory(kind: AudioStorageKind, path: String, useSubfolder: Boolean): AudioStorageLocationChange
}

fun CacheSettings.withAudioStorageLocations(locations: AudioStorageLocations): CacheSettings = copy(
    customDownloadDirectory = locations.currentDirectory(AudioStorageKind.Downloads),
    customAudioCacheDirectory = locations.currentDirectory(AudioStorageKind.Cache),
)

/** Native file/document effects only. Paths are opaque; only the adapter parses them. */
interface AudioStorageDirectoryEffects {
    suspend fun prepareDirectory(parent: String, childNames: List<String>): String
    fun parentDirectory(path: String): String
    fun filePath(directory: String, fileName: String): String
    fun fileName(path: String): String
    fun contains(directory: String, path: String): Boolean
    /** False means confirmed absence, never a lost permission, offline volume, or failed query. */
    fun exists(path: String): Boolean
    /** Exclusive, streaming, durable copy. Never replaces a destination or removes the source. */
    suspend fun copy(source: String, destination: String): Long
    fun delete(path: String): Boolean
    fun byteStore(directory: String): AudioByteStore
    fun newFileName(extension: String): String
}

/** Creation did not acquire this name; its journal must not authorize deleting someone else's file. */
class AudioStorageFileCollision(val path: String) : IllegalStateException("Audio destination already exists")
