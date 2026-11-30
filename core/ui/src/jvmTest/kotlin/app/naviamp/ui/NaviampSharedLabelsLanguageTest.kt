package app.naviamp.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.runComposeUiTest
import app.naviamp.domain.Artist
import app.naviamp.domain.ArtistId
import app.naviamp.domain.cache.DownloadJobStatus
import app.naviamp.domain.settings.InterfaceLanguage
import app.naviamp.ui.generated.resources.*
import kotlinx.coroutines.runBlocking
import kotlin.test.Test

/** Menus, navigation, transport controls and Downloads follow the selected language, not English literals. */
@OptIn(ExperimentalTestApi::class)
class NaviampSharedLabelsLanguageTest {
    private fun text(label: NaviampLabel): String = runBlocking { label.load() }

    private fun ComposeUiTest.inGerman(content: @Composable () -> Unit) = setContent {
        NaviampLocaleEnvironment(InterfaceLanguage.German, createNaviampLocaleEffect()) { content() }
    }

    @Test fun rowMenuActionsUseTheSharedTranslatedLabels() = runComposeUiTest {
        inGerman {
            Column {
                trackRowActions(canDownload = true, canAddToQueue = true, hasAlbum = true, canToggleFavorite = true)
                    .forEach { Text(it.label.resolve()) }
            }
        }
        listOf(NaviampAction.DownloadTrack, NaviampAction.AddToQueue, NaviampAction.GoToAlbum)
            .forEach { onNodeWithText(text(it.label)).assertExists() }
        listOf("Download track", "Add to queue", "Go to album", "Favorite").forEach { onAllNodesWithText(it).assertCountEquals(0) }
    }

    @Test fun downloadJobsAndArtistSubtitlesAreWordedInTheSelectedLanguage() = runComposeUiTest {
        val artist = Artist(ArtistId("artist"), "Band").toSharedMediaItemUi()
        inGerman {
            Column {
                DownloadJobCard(NaviampColors.Dark, NaviampDownloadJobUi(
                    id = "job", label = "Mix", status = DownloadJobStatus.Cancelled, completedCount = 75, totalCount = 176,
                    progress = 0.4f, canCancel = false, canRetry = true, failedTrackTitle = "Song",
                ), {}, {})
                Text(artist.displaySubtitle())
            }
        }
        onNodeWithText(text(naviampLabel(Res.string.downloads_job_cancelled, 75, 176))).assertExists()
        onNodeWithText("Song: " + text(naviampLabel(Res.string.downloads_job_download_failed))).assertExists()
        onNodeWithText(text(naviampLabel(Res.string.library_sources_retry))).assertExists()
        onNodeWithText(text(naviampLabel(Res.string.tv_artist))).assertExists()
        listOf("Cancelled - 75 of 176 saved", "Retry", "Artist").forEach { onAllNodesWithText(it).assertCountEquals(0) }
    }
}
