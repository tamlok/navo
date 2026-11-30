package app.naviamp.ui

import app.naviamp.domain.Album
import app.naviamp.domain.AlbumId
import app.naviamp.domain.Artist
import app.naviamp.domain.ArtistId
import app.naviamp.domain.Playlist
import app.naviamp.domain.Track
import app.naviamp.domain.TrackId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class SharedActionSourcesTest {
    @Test
    fun playlistDetailDispatcherRequiresAndPreservesEveryVisibleAction() {
        val playlist = Playlist("playlist", "Playlist", trackCount = 3)
        val item = SharedMediaItemUi(id = playlist.id, title = playlist.name, subtitle = "Playlist")
        val choice = NaviampPlaylistChoiceUi("target", "Target")
        val dispatched = mutableListOf<String>()
        val handlers = ResolvedPlaylistDetailActionHandlers<Playlist>(
            onPlay = { _, shuffle -> dispatched += "play:$shuffle" },
            onAddToQueue = { dispatched += "queue" },
            onDownload = { _, value -> dispatched += "download:$value" },
            onAddToPlaylist = { _, target -> dispatched += "add:${target.id}" },
            onCreatePlaylistAndAdd = { _, name -> dispatched += "create:$name" },
            onCopy = { _, name, deduplicate -> dispatched += "copy:$name:$deduplicate" },
            onRename = { _, name -> dispatched += "rename:$name" },
            onDelete = { dispatched += "delete" },
        )
        val requests = listOf(
            NaviampPlaylistDetailActionRequest(item, NaviampPlaylistDetailCommand.Play(shuffle = false)),
            NaviampPlaylistDetailActionRequest(item, NaviampPlaylistDetailCommand.Play(shuffle = true)),
            NaviampPlaylistDetailActionRequest(item, NaviampPlaylistDetailCommand.AddToQueue),
            NaviampPlaylistDetailActionRequest(
                item,
                NaviampPlaylistDetailCommand.Download(KeepDownloadedActionValue),
            ),
            NaviampPlaylistDetailActionRequest(item, NaviampPlaylistDetailCommand.AddToPlaylist(choice)),
            NaviampPlaylistDetailActionRequest(item, NaviampPlaylistDetailCommand.CreatePlaylistAndAdd("New")),
            NaviampPlaylistDetailActionRequest(item, NaviampPlaylistDetailCommand.Copy("Copy", false)),
            NaviampPlaylistDetailActionRequest(item, NaviampPlaylistDetailCommand.Copy("Unique", true)),
            NaviampPlaylistDetailActionRequest(item, NaviampPlaylistDetailCommand.Rename("Renamed")),
            NaviampPlaylistDetailActionRequest(item, NaviampPlaylistDetailCommand.Delete),
        )

        val results = requests.map { request ->
            dispatchResolvedPlaylistDetailAction(request, playlist, handlers)
        }

        assertEquals(List(requests.size) { PlaylistDetailActionDispatchResult.Dispatched }, results)
        assertEquals(
            listOf(
                "play:false",
                "play:true",
                "queue",
                "download:$KeepDownloadedActionValue",
                "add:target",
                "create:New",
                "copy:Copy:false",
                "copy:Unique:true",
                "rename:Renamed",
                "delete",
            ),
            dispatched,
        )
    }

    @Test
    fun playlistDetailDispatcherReportsMissingPlaylistsAndInvalidValues() {
        val playlist = Playlist("playlist", "Playlist", trackCount = 3)
        val item = SharedMediaItemUi(id = playlist.id, title = playlist.name, subtitle = "Playlist")
        val handlers = ResolvedPlaylistDetailActionHandlers<Playlist>(
            onPlay = { _, _ -> },
            onAddToQueue = {},
            onDownload = { _, _ -> },
            onAddToPlaylist = { _, _ -> },
            onCreatePlaylistAndAdd = { _, _ -> },
            onCopy = { _, _, _ -> },
            onRename = { _, _ -> },
            onDelete = {},
        )

        assertEquals(
            PlaylistDetailActionDispatchResult.MissingPlaylist,
            dispatchResolvedPlaylistDetailAction(
                NaviampPlaylistDetailActionRequest(item, NaviampPlaylistDetailCommand.Play(false)),
                null,
                handlers,
            ),
        )
        assertEquals(
            PlaylistDetailActionDispatchResult.InvalidValue,
            dispatchResolvedPlaylistDetailAction(
                NaviampPlaylistDetailActionRequest(item, NaviampPlaylistDetailCommand.CreatePlaylistAndAdd("")),
                playlist,
                handlers,
            ),
        )
    }

    @Test
    fun albumDetailDispatcherRequiresAndPreservesEveryVisibleAction() {
        val album = album("album")
        val item = SharedMediaItemUi(id = album.id.value, title = album.title, subtitle = "Artist")
        val choice = NaviampPlaylistChoiceUi("target", "Target")
        val dispatched = mutableListOf<String>()
        val handlers = ResolvedAlbumDetailActionHandlers<Album>(
            onPlay = { _, shuffle -> dispatched += "play:$shuffle" },
            onStartRadio = { dispatched += "radio" },
            onDownload = { dispatched += "download" },
            onAddToQueue = { dispatched += "queue" },
            onAddToPlaylist = { _, target -> dispatched += "add:${target.id}" },
            onCreatePlaylistAndAdd = { _, name -> dispatched += "create:$name" },
            onToggleFavorite = { dispatched += "favorite" },
            onSaveArtworkPreference = { _, preference -> dispatched += "artwork:${preference.name}" },
        )
        val requests = listOf(
            NaviampAlbumDetailActionRequest(item, NaviampAlbumDetailCommand.Play(false)),
            NaviampAlbumDetailActionRequest(item, NaviampAlbumDetailCommand.Play(true)),
            NaviampAlbumDetailActionRequest(item, NaviampAlbumDetailCommand.StartRadio),
            NaviampAlbumDetailActionRequest(item, NaviampAlbumDetailCommand.Download),
            NaviampAlbumDetailActionRequest(item, NaviampAlbumDetailCommand.AddToQueue),
            NaviampAlbumDetailActionRequest(item, NaviampAlbumDetailCommand.AddToPlaylist(choice)),
            NaviampAlbumDetailActionRequest(item, NaviampAlbumDetailCommand.CreatePlaylistAndAdd("New")),
            NaviampAlbumDetailActionRequest(item, NaviampAlbumDetailCommand.ToggleFavorite),
            NaviampAlbumDetailActionRequest(
                item,
                NaviampAlbumDetailCommand.SaveArtworkPreference(
                    app.naviamp.domain.settings.AlbumArtworkPreference.Track,
                ),
            ),
        )

        val results = requests.map { dispatchResolvedAlbumDetailAction(it, album, handlers) }

        assertEquals(List(requests.size) { AlbumDetailActionDispatchResult.Dispatched }, results)
        assertEquals(
            listOf(
                "play:false",
                "play:true",
                "radio",
                "download",
                "queue",
                "add:target",
                "create:New",
                "favorite",
                "artwork:Track",
            ),
            dispatched,
        )
        assertEquals(
            AlbumDetailActionDispatchResult.MissingAlbum,
            dispatchResolvedAlbumDetailAction(requests.first(), null, handlers),
        )
        assertEquals(
            AlbumDetailActionDispatchResult.InvalidValue,
            dispatchResolvedAlbumDetailAction(
                NaviampAlbumDetailActionRequest(item, NaviampAlbumDetailCommand.CreatePlaylistAndAdd("")),
                album,
                handlers,
            ),
        )
    }

    @Test
    fun artistDetailDispatchersRequireEveryArtistAndDiscographyAction() {
        val artist = Artist(ArtistId("artist"), "Artist")
        val artistItem = SharedMediaItemUi("artist", "Artist", "")
        val album = album("album")
        val albumItem = SharedMediaItemUi("album", "Album", "Artist")
        val choice = NaviampPlaylistChoiceUi("target", "Target")
        val similar = SharedSimilarArtistUi("similar", "Similar")
        val artistActions = mutableListOf<String>()
        val artistHandlers = ResolvedArtistDetailActionHandlers<Artist>(
            onPlayCatalog = { _, albums, shuffle -> artistActions += "play:${albums.size}:$shuffle" },
            onStartRadio = { artistActions += "radio" },
            onAddToQueue = { artistActions += "queue" },
            onAddToPlaylist = { _, target -> artistActions += "add:${target.id}" },
            onCreatePlaylistAndAdd = { _, name -> artistActions += "create:$name" },
            onToggleFavorite = { artistActions += "favorite" },
            onPlayPopular = { artistActions += "popular-play" },
            onStartPopularRadio = { artistActions += "popular-radio" },
            onAddPopularToQueue = { artistActions += "popular-queue" },
            onFindSimilar = { artistActions += "find-similar" },
            onSelectSimilar = { _, item -> artistActions += "similar:${item.id}" },
            onOpenSimilarExternal = { _, url -> artistActions += "external:$url" },
        )
        val artistRequests = listOf(
            NaviampArtistDetailActionRequest(
                artistItem,
                NaviampArtistDetailCommand.PlayCatalog(listOf(albumItem), false),
            ),
            NaviampArtistDetailActionRequest(artistItem, NaviampArtistDetailCommand.StartRadio),
            NaviampArtistDetailActionRequest(artistItem, NaviampArtistDetailCommand.AddToQueue),
            NaviampArtistDetailActionRequest(artistItem, NaviampArtistDetailCommand.AddToPlaylist(choice)),
            NaviampArtistDetailActionRequest(artistItem, NaviampArtistDetailCommand.CreatePlaylistAndAdd("New")),
            NaviampArtistDetailActionRequest(artistItem, NaviampArtistDetailCommand.ToggleFavorite),
            NaviampArtistDetailActionRequest(artistItem, NaviampArtistDetailCommand.PlayPopular),
            NaviampArtistDetailActionRequest(artistItem, NaviampArtistDetailCommand.StartPopularRadio),
            NaviampArtistDetailActionRequest(artistItem, NaviampArtistDetailCommand.AddPopularToQueue),
            NaviampArtistDetailActionRequest(artistItem, NaviampArtistDetailCommand.FindSimilar),
            NaviampArtistDetailActionRequest(artistItem, NaviampArtistDetailCommand.SelectSimilar(similar)),
            NaviampArtistDetailActionRequest(
                artistItem,
                NaviampArtistDetailCommand.OpenSimilarExternal("https://example.test"),
            ),
        )

        assertEquals(
            List(artistRequests.size) { ArtistDetailActionDispatchResult.Dispatched },
            artistRequests.map { dispatchResolvedArtistDetailAction(it, artist, artistHandlers) },
        )
        assertEquals(12, artistActions.size)

        val albumActions = mutableListOf<String>()
        val albumHandlers = ResolvedArtistAlbumActionHandlers<Album>(
            onSelect = { albumActions += "select" },
            onStartRadio = { albumActions += "radio" },
            onDownload = { albumActions += "download" },
            onAddToQueue = { albumActions += "queue" },
            onAddToPlaylist = { _, target -> albumActions += "add:${target.id}" },
            onCreatePlaylistAndAdd = { _, name -> albumActions += "create:$name" },
            onToggleFavorite = { albumActions += "favorite" },
        )
        val albumRequests = listOf(
            NaviampArtistAlbumActionRequest(albumItem, NaviampArtistAlbumCommand.Select),
            NaviampArtistAlbumActionRequest(albumItem, NaviampArtistAlbumCommand.StartRadio),
            NaviampArtistAlbumActionRequest(albumItem, NaviampArtistAlbumCommand.Download),
            NaviampArtistAlbumActionRequest(albumItem, NaviampArtistAlbumCommand.AddToQueue),
            NaviampArtistAlbumActionRequest(albumItem, NaviampArtistAlbumCommand.AddToPlaylist(choice)),
            NaviampArtistAlbumActionRequest(albumItem, NaviampArtistAlbumCommand.CreatePlaylistAndAdd("New")),
            NaviampArtistAlbumActionRequest(albumItem, NaviampArtistAlbumCommand.ToggleFavorite),
        )

        assertEquals(
            List(albumRequests.size) { ArtistAlbumActionDispatchResult.Dispatched },
            albumRequests.map { dispatchResolvedArtistAlbumAction(it, album, albumHandlers) },
        )
        assertEquals(7, albumActions.size)
        assertEquals(
            ArtistDetailActionDispatchResult.MissingArtist,
            dispatchResolvedArtistDetailAction(artistRequests.first(), null, artistHandlers),
        )
        assertEquals(
            ArtistAlbumActionDispatchResult.MissingAlbum,
            dispatchResolvedArtistAlbumAction(albumRequests.first(), null, albumHandlers),
        )
    }

    private fun album(id: String): Album = Album(
        id = AlbumId(id),
        title = id,
        artistName = "Artist",
        coverArtId = null,
        recentlyAddedAtIso8601 = null,
    )

    private fun track(id: String): Track = Track(
        id = TrackId(id),
        title = id,
        artistName = "Artist",
        albumTitle = null,
        durationSeconds = null,
        coverArtId = null,
        audioInfo = null,
        replayGain = null,
    )

}
