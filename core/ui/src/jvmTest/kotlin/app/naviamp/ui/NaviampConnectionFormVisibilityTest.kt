package app.naviamp.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runDesktopComposeUiTest
import kotlinx.coroutines.launch
import app.naviamp.ui.generated.resources.Res
import app.naviamp.ui.generated.resources.connection_aurral_companion_sign_in_failed
import org.jetbrains.compose.resources.stringResource
import app.naviamp.domain.settings.NaviampThemeSettings
import kotlin.test.Test
import kotlin.test.assertEquals

@OptIn(ExperimentalTestApi::class)
class NaviampConnectionFormVisibilityTest {
    @Test
    fun anErrorThatArrivesWhileScrolledToSaveIsScrolledIntoViewAndAnnounced() = runDesktopComposeUiTest(600, 500) {
        val status = mutableStateOf<String?>(null)
        val scroll = mutableStateOf<androidx.compose.foundation.ScrollState?>(null)
        var scrollToBottom: () -> Unit = {}
        var expectedError = ""
        setContent {
            androidx.compose.material3.MaterialTheme {
                expectedError = stringResource(Res.string.connection_aurral_companion_sign_in_failed)
                val state = rememberScrollState()
                val coroutines = rememberCoroutineScope()
                scroll.value = state
                scrollToBottom = { coroutines.launch { state.scrollTo(state.maxValue) } }
                Column(Modifier.fillMaxSize().verticalScroll(state)) {
                    NaviampConnectionForm(
                        ConnectionFormState(serverUrl = "https://music.example", username = "demo"),
                        NaviampColors.Dark, isReconnect = true,
                        connectionStatus = status.value, connectionStatusIsError = status.value != null,
                        onFormChanged = {}, onConnect = {}, onCancel = {},
                    )
                }
            }
        }
        waitForIdle()
        scrollToBottom()
        waitForIdle()
        val bottom = scroll.value!!.value
        check(bottom > 0) { "The form must be taller than the window for this check" }

        status.value = "connection_aurral_companion_sign_in_failed"
        waitForIdle()

        onNodeWithTag(ConnectionErrorCardTestTag).assertIsDisplayed()
        onNodeWithText(expectedError).assertIsDisplayed()
        assertEquals(LiveRegionMode.Assertive,
            onNodeWithTag(ConnectionErrorCardTestTag).fetchSemanticsNode().config[SemanticsProperties.LiveRegion])
        check(scroll.value!!.value < bottom) { "The form did not scroll up to the error" }
    }

    @Test
    fun theSameErrorFailingAgainIsScrolledIntoViewAgain() = runDesktopComposeUiTest(600, 500) {
        val occurrence = mutableStateOf(1L)
        val scroll = mutableStateOf<androidx.compose.foundation.ScrollState?>(null)
        var scrollToBottom: () -> Unit = {}
        setContent {
            androidx.compose.material3.MaterialTheme {
                val state = rememberScrollState()
                val coroutines = rememberCoroutineScope()
                scroll.value = state
                scrollToBottom = { coroutines.launch { state.scrollTo(state.maxValue) } }
                Column(Modifier.fillMaxSize().verticalScroll(state)) {
                    NaviampConnectionForm(
                        ConnectionFormState(serverUrl = "https://music.example", username = "demo"),
                        NaviampColors.Dark, isReconnect = true,
                        connectionStatus = "connection_aurral_companion_sign_in_failed", connectionStatusIsError = true,
                        connectionErrorOccurrence = occurrence.value,
                        onFormChanged = {}, onConnect = {}, onCancel = {},
                    )
                }
            }
        }
        waitForIdle()
        for (attempt in 2L..3L) {
            // The user scrolls back down to Save and submits another rejected password.
            scrollToBottom()
            waitForIdle()
            val bottom = scroll.value!!.value
            check(bottom > 0) { "The form must be taller than the window for this check" }
            occurrence.value = attempt
            waitForIdle()
            onNodeWithTag(ConnectionErrorCardTestTag).assertIsDisplayed()
            check(scroll.value!!.value < bottom) { "Failure $attempt did not scroll up to the error" }
        }
    }

    @Test
    fun editingFormShowsAUsableCancelBesideSave() = runDesktopComposeUiTest(600, 1400) {
        var cancels = 0
        setContent {
            androidx.compose.material3.MaterialTheme {
                NaviampConnectionForm(
                    ConnectionFormState(serverUrl = "https://music.example", username = "demo"),
                    NaviampColors.Dark, isReconnect = true,
                    onFormChanged = {}, onConnect = {}, onCancel = { cancels++ },
                )
            }
        }
        onNodeWithTag(ConnectionConnectButtonTestTag).assertIsDisplayed()
        val cancel = onNodeWithTag(ConnectionCancelButtonTestTag).assertIsDisplayed()
        check(cancel.fetchSemanticsNode().size.width > 0) { "Cancel was squeezed to zero width by Save" }
        cancel.performClick()
        assertEquals(1, cancels)
    }

    @Test
    fun backAndCancelRespectTheConnectionAttemptAndDelegateWithoutSaving() = runDesktopComposeUiTest(600, 1400) {
        val connecting = mutableStateOf(true)
        val dispatcher = NaviampSystemBackDispatcher()
        var cancels = 0
        var saves = 0
        setContent {
            androidx.compose.runtime.CompositionLocalProvider(LocalNaviampSystemBackDispatcher provides dispatcher) {
                NaviampTheme(NaviampThemeSettings()) {
                    NaviampConnectionForm(
                        ConnectionFormState(serverUrl = "https://music.example", username = "demo"),
                        LocalNaviampTheme.current.colors, isReconnect = true,
                        isConnecting = connecting.value, saveWithoutReconnect = true,
                        onFormChanged = {}, onConnect = { saves++ }, onCancel = { cancels++ },
                    )
                }
            }
        }
        onNodeWithTag(ConnectionBackButtonTestTag).assertIsDisplayed().assertIsNotEnabled()
        onNodeWithTag(ConnectionCancelButtonTestTag).assertIsDisplayed().assertIsNotEnabled()
        onNodeWithTag(ConnectionConnectButtonTestTag).assertIsNotEnabled()
        runOnIdle { kotlin.test.assertNull(dispatcher.currentHandler) }
        runOnIdle { connecting.value = false }
        onNodeWithTag(ConnectionBackButtonTestTag).assertIsEnabled().performClick()
        onNodeWithTag(ConnectionCancelButtonTestTag).assertIsEnabled().performClick()
        runOnIdle { kotlin.test.assertNotNull(dispatcher.currentHandler).invoke() }
        assertEquals(3, cancels)
        assertEquals(0, saves)
    }
}
