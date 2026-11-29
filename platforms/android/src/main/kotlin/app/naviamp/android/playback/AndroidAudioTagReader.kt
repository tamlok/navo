package app.naviamp.android.playback

import android.content.ContentResolver
import app.naviamp.android.AndroidAudioDirectoryEffects
import app.naviamp.domain.audio.AudioTag
import app.naviamp.domain.audio.AudioTagReader
import app.naviamp.domain.audio.audioTagsFromAudioBytes
import app.naviamp.domain.audio.MaximumAudioTagProbeBytes
import app.naviamp.domain.playback.PlaybackLocalAudio

class AndroidAudioTagReader(resolver: ContentResolver? = null) : AudioTagReader {
    private val files = AndroidAudioDirectoryEffects(resolver)

    override suspend fun read(localAudio: PlaybackLocalAudio): List<AudioTag> {
        return runCatching {
            files.openInputStream(localAudio.path).use { input ->
                val buffer = ByteArray(MaximumAudioTagProbeBytes)
                var size = 0
                while (size < buffer.size) {
                    val count = input.read(buffer, size, buffer.size - size)
                    if (count < 0) break
                    if (count == 0) break
                    size += count
                }
                if (size == 0) emptyList() else audioTagsFromAudioBytes(if (size == buffer.size) buffer else buffer.copyOf(size))
            }
        }.getOrDefault(emptyList())
    }
}
