package app.naviamp.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.runComposeUiTest
import app.naviamp.ui.generated.resources.*
import org.jetbrains.compose.resources.stringResource
import kotlin.test.Test

@OptIn(ExperimentalTestApi::class)
class NaviampConnectionStatusTextTest {
    @Test fun statusKeysOutsideTheEditorAreShownAsLocalizedText() = runComposeUiTest {
        val statuses = listOf(
            "connection_aurral_companion_invalid" to Res.string.connection_aurral_companion_invalid,
            "connection_aurral_companion_sign_in_failed" to Res.string.connection_aurral_companion_sign_in_failed,
            "connection_aurral_companion_unreachable" to Res.string.connection_aurral_companion_unreachable,
            "connection_aurral_companion_unsupported" to Res.string.connection_aurral_companion_unsupported,
            "connection_aurral_companion_forbidden" to Res.string.connection_aurral_companion_forbidden,
            "connection_save_failed" to Res.string.connection_save_failed,
            "settings_sync_setup_choice" to Res.string.settings_sync_setup_choice,
            "connect_paired_controller" to Res.string.connect_paired_controller,
        )
        val expected = mutableListOf<String>()
        setContent {
            Column {
                expected.clear()
                statuses.forEach { (key, resource) ->
                    expected += stringResource(resource)
                    NaviampConnectionStatusText(key, NaviampColors.Dark)
                }
                NaviampConnectionStatusText("Connected to https://music.example.", NaviampColors.Dark)
            }
        }
        statuses.forEach { (key, _) -> onNodeWithText(key).assertDoesNotExist() }
        expected.forEach { text -> onNodeWithText(text).assertExists() }
        onNodeWithText("Connected to https://music.example.").assertExists()
    }
}
