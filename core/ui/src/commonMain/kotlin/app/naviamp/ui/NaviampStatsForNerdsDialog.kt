package app.naviamp.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Button
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.State
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.naviamp.ui.generated.resources.Res
import app.naviamp.ui.generated.resources.misc2_no_diagnostics
import app.naviamp.ui.generated.resources.common_close
import app.naviamp.ui.generated.resources.diagnostics_empty
import app.naviamp.ui.generated.resources.common_save
import app.naviamp.ui.generated.resources.diagnostics_error
import app.naviamp.ui.generated.resources.discovery_request_saved
import app.naviamp.ui.generated.resources.tv_stats_for_nerds
import org.jetbrains.compose.resources.stringResource

/** Shared diagnostics surface. Hosts contribute facts through Core state, never their own window. */
@Composable
fun NaviampStatsForNerdsDialog(
    diagnostics: NaviampDiagnosticsUi,
    onDismissRequest: () -> Unit,
    onSave: (() -> Unit)? = null,
    saving: Boolean = false,
    saveResult: Boolean? = null,
) {
    NaviampPopupPresence()
    NaviampAlertDialog(
        onDismissRequest = onDismissRequest,
        title = { Text(stringResource(Res.string.tv_stats_for_nerds)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                saveResult?.let { saved ->
                    Text(stringResource(if (saved) Res.string.discovery_request_saved else Res.string.diagnostics_error))
                }
                NaviampStatsForNerdsContent(diagnostics)
            }
        },
        dismissButton = {
            onSave?.let { save ->
                NaviampTextButton(onClick = save, enabled = !saving) { Text(stringResource(Res.string.common_save)) }
            }
        },
        confirmButton = {
            NaviampTextButton(onClick = onDismissRequest) { Text(stringResource(Res.string.common_close)) }
        },
    )
}

/** Read changing diagnostics only inside the independently mounted presentation surface. */
@Composable
fun NaviampStatsForNerdsWindowContent(
    diagnostics: State<NaviampDiagnosticsUi>,
    onClose: () -> Unit,
    theme: NaviampUiTheme,
) = NaviampStatsForNerdsWindowContent(diagnostics.value, onClose, theme)

/** Shared product content for hosts that supply an independent native diagnostics window. */
@Composable
fun NaviampStatsForNerdsWindowContent(
    diagnostics: NaviampDiagnosticsUi,
    onClose: () -> Unit,
    theme: NaviampUiTheme,
) {
    NaviampTheme(theme) {
        Surface(Modifier.fillMaxSize()) {
            Column(
                modifier = Modifier.fillMaxSize().padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text(stringResource(Res.string.tv_stats_for_nerds), fontSize = 20.sp, fontWeight = FontWeight.SemiBold)
                    Button(onClick = onClose) { Text(stringResource(Res.string.common_close)) }
                }
                NaviampStatsForNerdsContent(
                    diagnostics = diagnostics,
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                )
            }
        }
    }
}

@Composable
fun NaviampStatsForNerdsContent(
    diagnostics: NaviampDiagnosticsUi,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier.verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (diagnostics.sections.isEmpty()) {
            Text(stringResource(Res.string.diagnostics_empty))
        } else {
            diagnostics.sections.forEach { section ->
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f))
                        .padding(10.dp),
                    verticalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    Text(
                        localizedDiagnosticLabel(section.title),
                        color = MaterialTheme.colorScheme.onSurface,
                        fontWeight = FontWeight.SemiBold,
                    )
                    section.rows.forEachIndexed { index, (label, _) ->
                        Text(
                            "${localizedDiagnosticLabel(label)}: ${section.localizedValue(index)}",
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
            }
        }
    }
}
