package app.naviamp.android.playback

import android.content.ContentResolver
import app.naviamp.android.AndroidAudioDirectoryEffects
import app.naviamp.android.isAndroidAudioDocumentLocator
import app.naviamp.app.JvmAudioFileByteSources
import app.naviamp.audiotags.AudioFileByteSourceOpener
import app.naviamp.audiotags.CloseableAudioByteSource

/** Opens managed SAF documents or ordinary files; all tag parsing stays in Core. */
class AndroidAudioFileByteSources(resolver: ContentResolver) : AudioFileByteSourceOpener {
    private val documents = AndroidAudioDirectoryEffects(resolver)

    override fun open(path: String): CloseableAudioByteSource? =
        if (isAndroidAudioDocumentLocator(path)) documents.openRandomAccessSource(path)
        else JvmAudioFileByteSources.open(path)
}
