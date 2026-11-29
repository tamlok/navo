package app.naviamp.android

import app.naviamp.domain.cache.AudioByteStoreService
import app.naviamp.domain.cache.AudioStorageKind
import app.naviamp.domain.network.SharedHttpClient
import app.naviamp.storage.StorageAudioLocations
import java.util.UUID

internal class AndroidAudioFileServices(
    locations: StorageAudioLocations,
    httpClient: SharedHttpClient,
) {
    val audioCacheByteStoreService = AudioByteStoreService(
        store = locations.byteStore(AudioStorageKind.Cache),
        httpClient = httpClient,
        uniqueSuffix = { UUID.randomUUID().toString().replace("-", "") },
    )
    val downloadAudioByteStoreService = AudioByteStoreService(
        store = locations.byteStore(AudioStorageKind.Downloads),
        httpClient = httpClient,
        uniqueSuffix = { UUID.randomUUID().toString().replace("-", "") },
    )
}
