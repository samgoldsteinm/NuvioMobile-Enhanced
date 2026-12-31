package com.nuvio.app.features.settings

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.nuvio.app.core.format.ClockFormat
import com.nuvio.app.core.format.ClockFormatSetting
import com.nuvio.app.core.ui.NuvioBottomSheetActionRow
import com.nuvio.app.core.ui.NuvioModalBottomSheet
import com.nuvio.app.core.ui.dismissNuvioBottomSheet
import kotlinx.coroutines.launch
import nuvio.composeapp.generated.resources.Res
import nuvio.composeapp.generated.resources.cd_selected
import nuvio.composeapp.generated.resources.settings_clock_format
import nuvio.composeapp.generated.resources.settings_clock_format_12
import nuvio.composeapp.generated.resources.settings_clock_format_24
import nuvio.composeapp.generated.resources.settings_clock_format_device
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource

private val ClockFormat.labelRes: StringResource
    get() = when (this) {
        ClockFormat.Device -> Res.string.settings_clock_format_device
        ClockFormat.TwelveHour -> Res.string.settings_clock_format_12
        ClockFormat.TwentyFourHour -> Res.string.settings_clock_format_24
    }

@Composable
internal fun ClockFormatSettingsRow(isTablet: Boolean) {
    var showSheet by remember { mutableStateOf(false) }
    SettingsNavigationRow(
        title = stringResource(Res.string.settings_clock_format),
        description = stringResource(ClockFormatSetting.selected.labelRes),
        isTablet = isTablet,
        onClick = { showSheet = true },
    )
    if (showSheet) ClockFormatSheet(onDismiss = { showSheet = false })
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ClockFormatSheet(onDismiss: () -> Unit) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val scope = rememberCoroutineScope()
    fun close() {
        scope.launch { dismissNuvioBottomSheet(sheetState = sheetState, onDismiss = onDismiss) }
    }
    NuvioModalBottomSheet(onDismissRequest = ::close, sheetState = sheetState) {
        Column(modifier = Modifier.fillMaxWidth().padding(bottom = 16.dp)) {
            Text(
                text = stringResource(Res.string.settings_clock_format),
                style = MaterialTheme.typography.titleLarge,
                color = MaterialTheme.colorScheme.onSurface,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
            )
            ClockFormat.entries.forEach { format ->
                val selected = format == ClockFormatSetting.selected
                NuvioBottomSheetActionRow(
                    title = stringResource(format.labelRes),
                    selected = selected,
                    onClick = {
                        ThemeSettingsRepository.setClockFormat(format)
                        close()
                    },
                    trailingContent = {
                        if (selected) {
                            Icon(
                                imageVector = Icons.Default.Check,
                                contentDescription = stringResource(Res.string.cd_selected),
                                tint = MaterialTheme.colorScheme.primary,
                            )
                        }
                    },
                )
            }
        }
    }
}
