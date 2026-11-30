package app.naviamp.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.runComposeUiTest
import app.naviamp.domain.settings.InterfaceLanguage
import app.naviamp.ui.generated.resources.*
import kotlinx.coroutines.runBlocking
import kotlin.test.Test

/** Dialogs and details built in shared UI follow the selected language, not English literals. */
@OptIn(ExperimentalTestApi::class)
class NaviampDialogLanguageTest {
    private fun text(label: NaviampLabel): String = runBlocking { label.load() }

    private fun ComposeUiTest.inGerman(content: @Composable () -> Unit) = setContent {
        NaviampLocaleEnvironment(InterfaceLanguage.German, createNaviampLocaleEffect()) { content() }
    }

    @Test fun theSmartPlaylistEditorIsInTheSelectedLanguage() = runComposeUiTest {
        inGerman { SmartPlaylistBuilderDialog(NaviampColors(), onDismissRequest = {}, onSave = {}) }
        onNodeWithText(text(naviampLabel(Res.string.common_cancel))).assertExists()
        onNodeWithText(text(naviampLabel(Res.string.common_save))).assertExists()
        onNodeWithText(text(naviampLabel(Res.string.smart_playlist_add_filter))).performScrollTo().assertExists()
        listOf("Cancel", "Save", "Add filter", "Filters").forEach { onAllNodesWithText(it).assertCountEquals(0) }
    }

    @Test fun trackDetailsAndVisualizerNamesAreInTheSelectedLanguage() = runComposeUiTest {
        val sections = listOf(NaviampDetailSectionUi(Res.string.ui_song, listOf(
            NaviampDetailRowUi(Res.string.tv_album_sort_title, "Fixture"),
            NaviampDetailRowUi(Res.string.ui_year, "1999"),
        )))
        inGerman {
            Column {
                sections.forEach { section ->
                    Text(section.localizedTitle())
                    section.rows.forEach { row -> Text("${row.localizedLabel()}=${row.localizedValue()}") }
                }
                Text(org.jetbrains.compose.resources.stringResource(NaviampVisualizer.VinylGroove.labelResource))
            }
        }
        onNodeWithText(text(naviampLabel(Res.string.tv_album_sort_title)) + "=Fixture").assertExists()
        onNodeWithText(text(naviampLabel(Res.string.ui_year)) + "=1999").assertExists()
        onNodeWithText(text(naviampLabel(NaviampVisualizer.VinylGroove.labelResource))).assertExists()
        listOf("Song", "Year=1999", "Vinyl Groove").forEach { onAllNodesWithText(it).assertCountEquals(0) }
    }
}
