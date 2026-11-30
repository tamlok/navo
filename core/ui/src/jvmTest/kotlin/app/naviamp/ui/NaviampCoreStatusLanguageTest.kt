package app.naviamp.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.runComposeUiTest
import app.naviamp.domain.home.HomeStationKind
import app.naviamp.domain.media.SimilarArtistsStatus
import app.naviamp.domain.playback.PlaybackState
import app.naviamp.domain.provider.SearchStatus
import app.naviamp.domain.settings.InterfaceLanguage
import app.naviamp.domain.source.ConnectionFailure
import app.naviamp.domain.source.NaviampConnectionStatus
import app.naviamp.ui.generated.resources.*
import kotlinx.coroutines.runBlocking
import kotlin.test.Test

/** Status text Core publishes as typed values is worded in the selected language in every area. */
@OptIn(ExperimentalTestApi::class)
class NaviampCoreStatusLanguageTest {
    private fun text(label: NaviampLabel): String = runBlocking { label.load() }

    private fun ComposeUiTest.inGerman(content: @Composable () -> Unit) = setContent {
        NaviampLocaleEnvironment(InterfaceLanguage.German, createNaviampLocaleEffect()) { Column { content() } }
    }

    private fun ComposeUiTest.assertNoEnglish(vararg english: String) =
        english.forEach { onAllNodesWithText(it, substring = true).assertCountEquals(0) }

    @Test fun connectionSyncAndSearchStatusesAreInTheSelectedLanguage() = runComposeUiTest {
        inGerman {
            Text(NaviampConnectionStatus.Connected("Home Music").label().resolve())
            Text(NaviampConnectionStatus.Offline.label().resolve())
            Text(NaviampConnectionStatus.Failed(ConnectionFailure.ProviderMessage("Server said no")).label().resolve())
            Text(NaviampSettingsSyncStatus.AutoExport(enabled = true).label.resolve())
            Text(SearchStatus.Disconnected.label().resolve())
            Text(SearchStatus.Matches(3).label().resolve())
            Text(NaviampLibraryStatus.Scanning.label.resolve())
        }
        onNodeWithText(text(NaviampConnectionStatus.Connected("Home Music").label())).assertExists()
        onNodeWithText(text(NaviampConnectionStatus.Offline.label())).assertExists()
        // A provider's own message is shown as it is.
        onNodeWithText("Server said no").assertExists()
        onNodeWithText(text(NaviampSettingsSyncStatus.AutoExport(enabled = true))).assertExists()
        onNodeWithText(text(SearchStatus.Disconnected.label())).assertExists()
        onNodeWithText(text(SearchStatus.Matches(3).label())).assertExists()
        assertNoEnglish("Connected to", "Downloaded music", "Auto-sync", "Connect to", "Found", "is scanning")
    }

    @Test fun radioPlaylistAndDetailStatusesAreInTheSelectedLanguage() = runComposeUiTest {
        val recent = app.naviamp.domain.radio.libraryRecentRadioStream()
            .copy(sessionTracks = List(10) { app.naviamp.domain.settings.SavedTrack("t$it", "Track $it", artistName = "Artist") })
        inGerman {
            Text(NaviampInternetRadioStatus.Disconnected.label.resolve())
            Text(NaviampInternetRadioStatus.Saved("Jazz FM").label.resolve())
            Text(recent.sessionSubtitleLabel().resolve())
            Text(NaviampPlaylistStatus.LoadingPlaylists.label.resolve())
            Text(NaviampPlaylistStatus.Renamed.label.resolve())
            Text(NaviampPlaylistStatus.AddedTracks(4, "Road Trip").label.resolve())
            Text(NaviampMediaDetailStatus.AlbumDisconnected.label.resolve())
            Text(NaviampMediaDetailStatus.NoAlbums("Björk").label.resolve())
            Text(SimilarArtistsStatus.NoneFound.label().resolve())
        }
        onNodeWithText(text(NaviampInternetRadioStatus.Disconnected)).assertExists()
        onNodeWithText(text(NaviampInternetRadioStatus.Saved("Jazz FM"))).assertExists()
        onNodeWithText(text(recent.sessionSubtitleLabel())).assertExists()
        onNodeWithText(text(NaviampPlaylistStatus.LoadingPlaylists)).assertExists()
        onNodeWithText(text(NaviampPlaylistStatus.Renamed)).assertExists()
        onNodeWithText(text(NaviampPlaylistStatus.AddedTracks(4, "Road Trip"))).assertExists()
        onNodeWithText(text(NaviampMediaDetailStatus.AlbumDisconnected)).assertExists()
        onNodeWithText(text(NaviampMediaDetailStatus.NoAlbums("Björk"))).assertExists()
        assertNoEnglish("tracks", "Saved", "Loading", "Renamed", "Added", "No albums", "similar artists")
    }

    @Test fun mixPlaybackAndHomeStatusesAreInTheSelectedLanguage() = runComposeUiTest {
        val genreGroup = SharedGenreMixTreeRowUi("rock", "Rock", trackCount = 345, albumCount = 12,
            depth = 0, expandable = false, expanded = false, selectableGenreCount = 3)
        inGerman {
            Text(NaviampMixStatus.GenreRequired.label.resolve())
            Text(NaviampMixStatus.SonicUnsupported.label.resolve())
            Text(genreGroup.displaySubtitle())
            Text(NowPlayingUi(title = "t", subtitle = "s", playbackState = PlaybackState.Paused).displayStateLabel())
            Text(NaviampLyricsStatus.Unavailable.label.resolve())
            Text(NaviampBusyMessage.LoadingTrackRadio.label.resolve())
            Text(NaviampPlaybackProfileStatus.Saved.label.resolve())
            Text(NaviampStatusMessage.QueueSaved("Mix").label.resolve())
            Text(SharedHomeStationUi("library", "Library Radio", "",
                titleLabel = HomeStationKind.Library.titleLabel()).titleLabel.resolve())
            Text(localizedDiagnosticLabel("Playback") + "|" + localizedDiagnosticLabel("Queue group"))
        }
        onNodeWithText(text(NaviampMixStatus.GenreRequired)).assertExists()
        onNodeWithText(text(NaviampMixStatus.SonicUnsupported)).assertExists()
        onNodeWithText(text(naviampPluralLabel(Res.plurals.mix_library_genre_count, 3)) + " · " + text(naviampPluralLabel(Res.plurals.tv_track_count, 345)) + " · " + text(naviampPluralLabel(Res.plurals.media_album_count, 12))).assertExists()
        onNodeWithText(text(PlaybackState.Paused.label())).assertExists()
        onNodeWithText(text(NaviampLyricsStatus.Unavailable)).assertExists()
        onNodeWithText(text(NaviampBusyMessage.LoadingTrackRadio.label)).assertExists()
        onNodeWithText(text(NaviampPlaybackProfileStatus.Saved)).assertExists()
        onNodeWithText(text(NaviampStatusMessage.QueueSaved("Mix"))).assertExists()
        onNodeWithText(text(HomeStationKind.Library.titleLabel())).assertExists()
        onNodeWithText(text(naviampLabel(Res.string.diagnostics_playback)) + "|" + text(naviampLabel(Res.string.diagnostics_queue_group))).assertExists()
        assertNoEnglish("Select at least", "does not support", "library genres", "Paused", "Lyrics unavailable",
            "Loading track radio", "profile saved", "Library Radio", "Queue group")
    }

    @Test fun diagnosticsWordTypedValuesAndKeepLiteralValues() = runComposeUiTest {
        val section = naviampDiagnosticsSection("Playback") {
            row("Title", "Album")
            row("Title", "Idle")
            row("Listen reporting mode", "Idle")
            row("Status", NaviampConnectionStatus.Connected("Home").label(), "Connected")
            row("Lyrics", NaviampLyricsStatus.Loading(online = false), "Loading")
            row("Shuffle", false)
        }
        inGerman {
            section.rows.indices.forEach { index -> Text("${section.rows[index].first}=${section.localizedValue(index)}") }
        }
        // A track titled "Album" keeps its title; only Core's own statuses and fixed values are translated.
        onNodeWithText("Title=Album").assertExists()
        // Listen-reporting vocabulary is translated only in its own rows: a track titled "Idle" keeps its title.
        onNodeWithText("Title=Idle").assertExists()
        onNodeWithText("Listen reporting mode=" + text(naviampLabel(Res.string.diagnostics_mode_idle))).assertExists()
        onNodeWithText("Status=" + text(NaviampConnectionStatus.Connected("Home").label())).assertExists()
        onNodeWithText("Lyrics=" + text(NaviampLyricsStatus.Loading(online = false))).assertExists()
        assertNoEnglish("Connected(", "Loading lyrics", "Status=Connected", "Shuffle=false", "Title=Inaktiv")
    }

    @Test fun cachedOfflinePlaylistStatusesFollowLanguageChanges() = runComposeUiTest {
        var language by mutableStateOf(InterfaceLanguage.English)
        val statuses = listOf(
            NaviampPlaylistStatus.OfflineActionUnavailable,
            NaviampPlaylistStatus.OfflineNothingPlayable,
            NaviampPlaylistStatus.TrackNotDownloaded,
            NaviampPlaylistStatus.DownloadFailed("Road Trip 夜行"),
            NaviampPlaylistStatus.DownloadStorageLimit("Road Trip 夜行"),
            NaviampPlaylistStatus.DownloadMobileDataDisabled("Road Trip 夜行"),
            NaviampPlaylistStatus.AlreadyDownloaded("Road Trip 夜行"),
        )
        val effect = createNaviampLocaleEffect()
        setContent {
            NaviampLocaleEnvironment(language, effect) {
                Column {
                    statuses.forEachIndexed { index, status ->
                        Text(status.resolve(), Modifier.testTag("offline-status-$index"))
                    }
                }
            }
        }
        listOf(InterfaceLanguage.English, InterfaceLanguage.German, InterfaceLanguage.ChineseSimplified).forEach { next ->
            runOnIdle { language = next }
            waitForIdle()
            statuses.forEachIndexed { index, status ->
                onNodeWithTag("offline-status-$index").assertTextEquals(text(status))
            }
            statuses.drop(3).indices.forEach { index ->
                onNodeWithTag("offline-status-${index + 3}").assertTextContains("Road Trip 夜行", substring = true)
            }
        }
    }
}
