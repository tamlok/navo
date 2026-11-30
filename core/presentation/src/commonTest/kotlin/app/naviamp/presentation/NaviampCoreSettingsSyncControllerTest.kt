package app.naviamp.presentation

import app.naviamp.app.NaviampSettingsSyncController
import app.naviamp.domain.access.PersistedGrantEffect
import app.naviamp.domain.access.PersistedGrantResolution
import app.naviamp.domain.settings.InterfaceSettings
import app.naviamp.domain.settings.SettingsSyncDocument
import app.naviamp.domain.settings.SettingsSyncLocalSnapshot
import app.naviamp.domain.settings.SettingsSyncPreferences
import app.naviamp.domain.settings.SettingsSyncRuntimeState
import app.naviamp.domain.settings.toSettingsSyncServerProfile
import kotlinx.serialization.encodeToString
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class NaviampCoreSettingsSyncControllerTest {
    @Test fun transferredPreferencesPublishNormalizedForkStateWithoutReopeningAccounts() = runTest {
        val pin = app.naviamp.domain.settings.QuickAccessPin("receiver", app.naviamp.domain.settings.QuickAccessKind.Playlist, "mix", "Mix")
        val local = SettingsSyncLocalSnapshot(
            interfaceSettings = InterfaceSettings(checkForUpdates = false, quickAccess = listOf(pin),
                theme = app.naviamp.domain.settings.NaviampThemeSettings(app.naviamp.domain.settings.NaviampThemeMode.Dark,
                    app.naviamp.domain.settings.NaviampForestTheme.id)),
            playback = app.naviamp.domain.settings.PlaybackSettings(volumePercent = 31, debugLoggingEnabled = true,
                outputDevice = app.naviamp.domain.settings.AudioOutputDevicePreference(
                    app.naviamp.domain.settings.AudioOutputDeviceMode.Pinned, "local", "Local speakers"),
                compactLyricsFontSizeSp = 64, resumePlaylists = false),
            generatedRadio = app.naviamp.domain.radio.GeneratedRadioLibrary(stations = listOf(
                app.naviamp.domain.radio.GeneratedRadioStation("local", "Local station", app.naviamp.domain.radio.GeneratedRadioKind.Library))),
        )
        val incomingRadio = local.generatedRadio.copy(stations = listOf(local.generatedRadio.stations.single().copy(id = "sent", name = "Sent")))
        val document = SettingsSyncDocument(serverProfiles = listOf(testAccount("sender", "https://sender.example").toSettingsSyncServerProfile()),
            preferences = SettingsSyncPreferences(
                interfaceSettings = InterfaceSettings(artistTopTracksLimit = -1, quickAccess = listOf(pin.copy(sourceId = "sender"))),
                playback = app.naviamp.domain.settings.PlaybackSettings(compactLyricsFontSizeSp = 48,
                    lyricsDisplayPreference = app.naviamp.domain.settings.LyricsDisplayPreference.LineSynced, crossfadeDurationSeconds = 99),
                generatedRadio = incomingRadio,
            ))
        val transfer = app.naviamp.domain.connect.NaviampConnectAccountTransfer(document, includeSettings = true)
        val wire = app.naviamp.domain.connect.NaviampConnectWireCodec.encode(app.naviamp.domain.connect.NaviampConnectEnvelope(
            1, "session", 1, message = app.naviamp.domain.connect.NaviampConnectAccountTransferPayload("transfer", transfer)))
        val legacyDocument = document.copy(schemaVersion = 1, preferences = document.preferences.copy(
            interfaceSettings = document.preferences.interfaceSettings.copy(quickAccess = emptyList()),
            playback = document.preferences.playback.copy(compactLyricsFontSizeSp = 24),
            generatedRadio = null,
        ))
        // Default-omitting upstream JSON has none of the fork fields or the schema-version marker.
        val legacyWire = kotlinx.serialization.json.Json.encodeToString(app.naviamp.domain.connect.NaviampConnectEnvelope(
            1, "session", 1, message = app.naviamp.domain.connect.NaviampConnectAccountTransferPayload(
                "transfer", transfer.copy(document = legacyDocument)))).replace("\"schemaVersion\":1,", "")
        for ((version, payload) in listOf(2 to wire, 1 to wire.replace("\"schemaVersion\":2", "\"schemaVersion\":1"),
            1 to wire.replace("\"schemaVersion\":2,", ""), 1 to legacyWire)) {
            val accounts = ConnectTestAccounts(listOf(testAccount("receiver", "https://receiver.example")), initialSettings = local)
            val store = NaviampCoreStateStore()
            store.updateShell { it.copy(general = it.general.copy(interfaceSettings = local.interfaceSettings),
                playback = it.playback.copy(settings = local.playback)) }
            val connection = NaviampCoreConnectionController(app.naviamp.app.NaviampConnectionController(), store, accounts,
                initialInventory = accounts.initialInventory())
            var publications = 0
            val sync = NaviampCoreSettingsSyncController(store, accounts.settingsSync(), onDocumentApplied = { snapshot, imported, previous ->
                publications++
                kotlin.test.assertNull(imported, "Preferences never reopen an imported credential editor")
                assertEquals(local.playback, previous)
                assertEquals(snapshot.playback, store.state.value.shell.playback.settings)
                assertEquals(snapshot.interfaceSettings, store.state.value.shell.general.interfaceSettings)
            })
            val importer = NaviampCoreAccountTransferImporter(connection, accounts::settingsSnapshot, sync::applyTransferredPreferences,
                { store.state.value.shell.general.interfaceSettings }, { store.state.value.shell.playback.settings }, accounts::currentSourceId)
            val decoded = (app.naviamp.domain.connect.NaviampConnectWireCodec.decode(payload).message as
                app.naviamp.domain.connect.NaviampConnectAccountTransferPayload).transfer!!
            assertTrue(importer.import(decoded).settingsApplied)
            val applied = accounts.settingsSnapshot()
            assertEquals(if (version == 1) local.interfaceSettings.theme else document.preferences.interfaceSettings.theme,
                applied.interfaceSettings.theme)
            assertEquals(document.preferences.interfaceSettings.normalized().artistTopTracksLimit, applied.interfaceSettings.artistTopTracksLimit)
            assertEquals(listOf(pin), applied.interfaceSettings.quickAccess)
            assertFalse(applied.interfaceSettings.checkForUpdates)
            assertEquals(if (version == 1) local.playback.compactLyricsFontSizeSp else 48, applied.playback.compactLyricsFontSizeSp)
            assertEquals(version != 1, applied.playback.resumePlaylists)
            assertEquals(app.naviamp.domain.settings.LyricsDisplayPreference.LineSynced, applied.playback.lyricsDisplayPreference)
            assertEquals(12, applied.playback.crossfadeDurationSeconds)
            assertEquals(local.playback.outputDevice, applied.playback.outputDevice)
            assertEquals(31, applied.playback.volumePercent)
            assertTrue(applied.playback.debugLoggingEnabled)
            assertEquals(if (version == 1) local.generatedRadio else incomingRadio, applied.generatedRadio)
            assertTrue(accounts.appliedSettings.single().serverProfiles.isEmpty())
            assertTrue(accounts.connectRequests.isEmpty())
            assertFalse(store.state.value.shell.connectionSettings.connection.editingConnection)
            assertEquals(1, publications)
        }
    }

    @Test
    fun coreOwnsDirectoryExportImportAndStatusPolicy() = runTest {
        val store = NaviampCoreStateStore()
        val port = RecordingSettingsSyncPort()
        var runtime = SettingsSyncRuntimeState()
        var applied: SettingsSyncDocument? = null
        var snapshot = SettingsSyncLocalSnapshot()
        var publishedSnapshot: SettingsSyncLocalSnapshot? = null
        val controller = NaviampCoreSettingsSyncController(
            store,
            NaviampCoreSettingsSyncServices(
                pickerTitle = { it.name },
                controller = NaviampSettingsSyncController(
                    deviceId = "test",
                    state = { runtime },
                    saveState = { runtime = it },
                    nowEpochMillis = { 100L },
                    snapshot = { snapshot },
                    applyDocument = {
                        applied = it
                        snapshot = snapshot.copy(interfaceSettings = it.preferences.interfaceSettings)
                    },
                ),
                port = port,
            ),
            onDocumentApplied = { snapshot, _, _ -> publishedSnapshot = snapshot },
        )

        controller.execute(NaviampCoreCommand.SettingsSync.ChangeDirectory("/sync"))
        controller.execute(NaviampCoreCommand.SettingsSync.ChangeAutoExport(true))
        controller.execute(NaviampCoreCommand.SettingsSync.Export)
        port.document = SettingsSyncDocument(
            updatedAtEpochMillis = 200L,
            preferences = SettingsSyncPreferences(
                interfaceSettings = InterfaceSettings(showDesktopTooltips = false, keepScreenAwake = true),
            ),
        )
        controller.execute(NaviampCoreCommand.SettingsSync.Import)

        assertEquals(listOf("write:/sync", "write:/sync", "read:/sync"), port.operations)
        assertEquals(port.document, applied)
        assertEquals(app.naviamp.ui.NaviampSettingsSyncStatus.Reconciled(app.naviamp.domain.settings.SettingsSyncOperationKind.Imported), store.state.value.settingsSync.status)
        assertEquals("/sync", store.state.value.settingsSync.directoryPath)
        assertTrue(store.state.value.settingsSync.autoExportEnabled)
        assertTrue(runtime.autoExportEnabled)
        assertEquals(false, store.state.value.shell.general.interfaceSettings.showDesktopTooltips)
        assertTrue(store.state.value.shell.general.interfaceSettings.keepScreenAwake)
        assertEquals(snapshot, publishedSnapshot)
    }

    @Test
    fun importOfAnAccountThisDeviceHoldsReportsThatConnectionAndAsksForNoPassword() = runTest {
        val store = NaviampCoreStateStore()
        val port = RecordingSettingsSyncPort()
        var runtime = SettingsSyncRuntimeState()
        val held = app.naviamp.domain.source.SavedMediaSource(
            id = "local-1", providerId = app.naviamp.domain.provider.ProviderIdNavidrome, cacheNamespace = "ns",
            displayName = "Home", baseUrl = "https://music.example", username = "listener",
            token = "stored-token", salt = "salt", createdAtEpochMillis = 1L,
            lastConnectedAtEpochMillis = null, lastSyncStartedAtEpochMillis = null, lastSyncCompletedAtEpochMillis = null,
        )
        val other = held.copy(id = "local-2", username = "guest")
        val snapshot = SettingsSyncLocalSnapshot(serverProfiles = listOf(other, held))
        var imported: app.naviamp.domain.source.SavedMediaSource? = null
        val controller = NaviampCoreSettingsSyncController(
            store,
            NaviampCoreSettingsSyncServices(
                pickerTitle = { it.name },
                controller = NaviampSettingsSyncController(
                    deviceId = "test", state = { runtime }, saveState = { runtime = it }, nowEpochMillis = { 100L },
                    snapshot = { snapshot }, applyDocument = {},
                ),
                port = port,
            ),
            onDocumentApplied = { _, connection, _ -> imported = connection },
        )

        controller.execute(NaviampCoreCommand.SettingsSync.ChangeDirectory("/sync"))
        port.document = SettingsSyncDocument(
            updatedAtEpochMillis = 200L,
            serverProfiles = listOf(held.toSettingsSyncServerProfile()),
        )
        controller.execute(NaviampCoreCommand.SettingsSync.Import)

        // The import resolves to the matching account (not simply the first saved connection) and,
        // because it holds credentials, the status no longer asks for a password.
        assertEquals("local-1", imported?.id)
        assertEquals(app.naviamp.ui.NaviampSettingsSyncStatus.Reconciled(app.naviamp.domain.settings.SettingsSyncOperationKind.Imported), store.state.value.settingsSync.status)
    }

    @Test
    fun corePreventsAutoExportWithoutLocationAndOwnsNativePickerSequences() = runTest {
        val store = NaviampCoreStateStore()
        val port = RecordingSettingsSyncPort().apply { selectedDirectory = "/picked" }
        var runtime = SettingsSyncRuntimeState()
        val controller = NaviampCoreSettingsSyncController(
            store,
            NaviampCoreSettingsSyncServices(
                pickerTitle = { it.name },
                controller = NaviampSettingsSyncController(
                    deviceId = "test",
                    state = { runtime },
                    saveState = { runtime = it },
                    nowEpochMillis = { 100L },
                    snapshot = { SettingsSyncLocalSnapshot() },
                    applyDocument = {},
                ),
                port = port,
            ),
        )

        controller.execute(NaviampCoreCommand.SettingsSync.ChangeAutoExport(true))
        assertFalse(store.state.value.settingsSync.autoExportEnabled)
        assertEquals(app.naviamp.ui.NaviampSettingsSyncStatus.AutoExport(false), store.state.value.settingsSync.status)

        controller.execute(NaviampCoreCommand.SettingsSync.ExportFolder)
        assertEquals("/picked", store.state.value.settingsSync.directoryPath)
        assertEquals(app.naviamp.ui.NaviampSettingsSyncStatus.Exported("naviamp-settings.json", automatic = false), store.state.value.settingsSync.status)
        assertTrue(port.operations.contains("pick:Export"))
    }

    @Test
    fun localPortableSettingChangesAutoExportWhenConfigured() = runTest {
        val store = NaviampCoreStateStore()
        val port = RecordingSettingsSyncPort()
        var runtime = SettingsSyncRuntimeState()
        val controller = NaviampCoreSettingsSyncController(
            store,
            NaviampCoreSettingsSyncServices(
                pickerTitle = { it.name },
                controller = NaviampSettingsSyncController(
                    deviceId = "test",
                    state = { runtime },
                    saveState = { runtime = it },
                    nowEpochMillis = { 100L },
                    snapshot = { SettingsSyncLocalSnapshot() },
                    applyDocument = {},
                ),
                port = port,
            ),
        )
        controller.execute(NaviampCoreCommand.SettingsSync.ChangeDirectory("/sync"))
        controller.execute(NaviampCoreCommand.SettingsSync.ChangeAutoExport(true))
        port.operations.clear()

        controller.localSettingsChanged()

        assertEquals(listOf("write:/sync"), port.operations)
        assertEquals(app.naviamp.ui.NaviampSettingsSyncStatus.Exported("naviamp-settings.json", automatic = true), store.state.value.settingsSync.status)
        assertEquals(101L, runtime.lastLocalUpdateEpochMillis)
    }

    @Test
    fun unavailableDocumentHostNeverWritesEvenWithASavedFolder() = runTest {
        val store = NaviampCoreStateStore()
        val port = RecordingSettingsSyncPort(available = false)
        port.saveConfiguration(NaviampCoreSettingsSyncConfiguration(directoryPath = "/stale", autoExportEnabled = true))
        var runtime = SettingsSyncRuntimeState()
        val controller = NaviampCoreSettingsSyncController(
            store,
            NaviampCoreSettingsSyncServices(
                pickerTitle = { it.name },
                controller = NaviampSettingsSyncController(
                    deviceId = "test",
                    state = { runtime },
                    saveState = { runtime = it },
                    nowEpochMillis = { 100L },
                    snapshot = { SettingsSyncLocalSnapshot() },
                    applyDocument = {},
                ),
                port = port,
            ),
        )

        controller.localSettingsChanged()
        controller.execute(NaviampCoreCommand.SettingsSync.Export)

        assertTrue(port.operations.none { it.startsWith("write:") })
    }

    @Test
    fun importFileUsesDocumentPickerWithoutChangingTheSyncDirectory() = runTest {
        val store = NaviampCoreStateStore()
        val port = RecordingSettingsSyncPort().apply {
            selectedDocument = "/backup/naviamp-settings.json"
            document = SettingsSyncDocument(updatedAtEpochMillis = 200L)
        }
        var runtime = SettingsSyncRuntimeState()
        val controller = NaviampCoreSettingsSyncController(
            store,
            NaviampCoreSettingsSyncServices(
                pickerTitle = { it.name },
                controller = NaviampSettingsSyncController(
                    deviceId = "test",
                    state = { runtime },
                    saveState = { runtime = it },
                    nowEpochMillis = { 100L },
                    snapshot = { SettingsSyncLocalSnapshot() },
                    applyDocument = {},
                ),
                port = port,
            ),
        )

        controller.execute(NaviampCoreCommand.SettingsSync.ImportFile)

        assertEquals(
            listOf("pick-file:Import", "read-file:/backup/naviamp-settings.json"),
            port.operations,
        )
        assertEquals(null, store.state.value.settingsSync.directoryPath)
        assertEquals(app.naviamp.ui.NaviampSettingsSyncStatus.Reconciled(app.naviamp.domain.settings.SettingsSyncOperationKind.Imported), store.state.value.settingsSync.status)
    }

    @Test
    fun inboundDocumentIntentUsesTheSameCommonImportTransactionWithoutOpeningAPicker() = runTest {
        val store = NaviampCoreStateStore()
        val port = RecordingSettingsSyncPort().apply {
            document = SettingsSyncDocument(updatedAtEpochMillis = 200L)
        }
        var runtime = SettingsSyncRuntimeState()
        val controller = NaviampCoreSettingsSyncController(
            store,
            NaviampCoreSettingsSyncServices(
                pickerTitle = { it.name },
                controller = NaviampSettingsSyncController(
                    deviceId = "test",
                    state = { runtime },
                    saveState = { runtime = it },
                    nowEpochMillis = { 100L },
                    snapshot = { SettingsSyncLocalSnapshot() },
                    applyDocument = {},
                ),
                port = port,
            ),
        )

        controller.execute(NaviampCoreCommand.SettingsSync.ImportFilePath("content://shared/settings"))

        assertEquals(listOf("read-file:content://shared/settings"), port.operations)
        assertEquals(app.naviamp.ui.NaviampSettingsSyncStatus.Reconciled(app.naviamp.domain.settings.SettingsSyncOperationKind.Imported), store.state.value.settingsSync.status)
    }

    @Test
    fun validLocationGrantIsUsedAsSaved() = runTest {
        val store = NaviampCoreStateStore()
        val grants = FakeLocationGrants(PersistedGrantResolution.Resolved(stale = false), recreated = "grant:new")
        val port = RecordingSettingsSyncPort().apply {
            locationGrants = grants
            document = SettingsSyncDocument(updatedAtEpochMillis = 200L)
        }
        val controller = grantTestController(store, port)

        controller.execute(NaviampCoreCommand.SettingsSync.ChangeDirectory("grant:old"))
        controller.execute(NaviampCoreCommand.SettingsSync.Import)

        assertEquals(listOf("read:grant:old"), port.operations)
        assertEquals(emptyList(), grants.recreatedTokens)
        assertEquals("grant:old", store.state.value.settingsSync.directoryPath)
        assertFalse(store.state.value.settingsSync.locationNeedsReselection)
    }

    @Test
    fun staleReachableLocationGrantIsRefreshedAndPersistedBeforeUse() = runTest {
        val store = NaviampCoreStateStore()
        val grants = FakeLocationGrants(PersistedGrantResolution.Resolved(stale = true), recreated = "grant:new")
        val port = RecordingSettingsSyncPort().apply { locationGrants = grants }
        val controller = grantTestController(store, port)

        controller.execute(NaviampCoreCommand.SettingsSync.ChangeDirectory("grant:old"))
        controller.execute(NaviampCoreCommand.SettingsSync.Export)

        assertEquals(listOf("grant:old"), grants.recreatedTokens)
        assertEquals(listOf("write:grant:new"), port.operations)
        assertEquals("grant:new", port.configuration().directoryPath)
        assertEquals("grant:new", store.state.value.settingsSync.directoryPath)
        assertEquals(app.naviamp.ui.NaviampSettingsSyncStatus.Exported("naviamp-settings.json", automatic = false), store.state.value.settingsSync.status)
    }

    @Test
    fun staleUnreachableLocationGrantAsksForTheLocationAgain() = runTest {
        val store = NaviampCoreStateStore()
        val grants = FakeLocationGrants(PersistedGrantResolution.Resolved(stale = true), recreated = null)
        val port = RecordingSettingsSyncPort().apply { locationGrants = grants }
        val controller = grantTestController(store, port)

        controller.execute(NaviampCoreCommand.SettingsSync.ChangeDirectory("grant:old"))
        controller.execute(NaviampCoreCommand.SettingsSync.Import)

        assertEquals(emptyList(), port.operations)
        assertEquals("grant:old", port.configuration().directoryPath)
        assertTrue(store.state.value.settingsSync.locationNeedsReselection)
        assertEquals(null, store.state.value.settingsSync.status)

        // Choosing the folder again replaces the request with the normal status.
        grants.resolution = PersistedGrantResolution.Resolved(stale = false)
        controller.execute(NaviampCoreCommand.SettingsSync.ChangeDirectory("grant:chosen"))

        assertFalse(store.state.value.settingsSync.locationNeedsReselection)
        assertEquals(app.naviamp.ui.NaviampSettingsSyncStatus.Location(configured = true), store.state.value.settingsSync.status)
    }
}

private fun grantTestController(
    store: NaviampCoreStateStore,
    port: RecordingSettingsSyncPort,
): NaviampCoreSettingsSyncController {
    var runtime = SettingsSyncRuntimeState()
    return NaviampCoreSettingsSyncController(
        store,
        NaviampCoreSettingsSyncServices(
            controller = NaviampSettingsSyncController(
                deviceId = "test",
                state = { runtime },
                saveState = { runtime = it },
                nowEpochMillis = { 100L },
                snapshot = { SettingsSyncLocalSnapshot() },
                applyDocument = {},
            ),
            port = port,
        ),
    )
}

private class FakeLocationGrants(
    var resolution: PersistedGrantResolution,
    private val recreated: String?,
) : PersistedGrantEffect {
    val recreatedTokens = mutableListOf<String>()

    override fun resolve(token: String): PersistedGrantResolution = resolution

    override fun recreate(token: String): String? {
        recreatedTokens += token
        return recreated
    }
}

private class RecordingSettingsSyncPort(override val available: Boolean = true) : NaviampCoreSettingsSyncPort {
    override var locationGrants: PersistedGrantEffect? = null
    private var saved = NaviampCoreSettingsSyncConfiguration()
    val operations = mutableListOf<String>()
    var document: SettingsSyncDocument? = null
    var selectedDirectory: String? = null
    var selectedDocument: String? = null

    override fun configuration() = saved

    override fun saveConfiguration(configuration: NaviampCoreSettingsSyncConfiguration) {
        saved = configuration
    }

    override suspend fun readDocument(directoryPath: String): SettingsSyncDocument? {
        operations += "read:$directoryPath"
        return document
    }

    override suspend fun readDocumentFile(filePath: String): SettingsSyncDocument? {
        operations += "read-file:$filePath"
        return document
    }

    override suspend fun writeDocument(directoryPath: String, document: SettingsSyncDocument): String {
        operations += "write:$directoryPath"
        this.document = document
        return "naviamp-settings.json"
    }

    override suspend fun chooseDirectory(currentPath: String?, title: String): String? {
        operations += "pick:$title"
        return selectedDirectory
    }

    override suspend fun chooseDocument(currentPath: String?, title: String): String? {
        operations += "pick-file:$title"
        return selectedDocument
    }

    override fun defaultDirectory() = "/home"
}
