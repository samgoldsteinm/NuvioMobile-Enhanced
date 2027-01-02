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
import com.nuvio.app.features.livetv.LiveTvGuideSize
import com.nuvio.app.features.livetv.LiveTvRepository
import com.nuvio.app.core.ui.NuvioBottomSheetActionRow
import com.nuvio.app.core.ui.NuvioModalBottomSheet
import com.nuvio.app.core.ui.dismissNuvioBottomSheet
import kotlinx.coroutines.launch
import nuvio.composeapp.generated.resources.Res
import nuvio.composeapp.generated.resources.cd_selected
import nuvio.composeapp.generated.resources.live_tv_guide_size
import nuvio.composeapp.generated.resources.live_tv_guide_size_normal
import nuvio.composeapp.generated.resources.live_tv_guide_size_extra_large
import nuvio.composeapp.generated.resources.live_tv_guide_size_large
import nuvio.composeapp.generated.resources.live_tv_guide_size_small
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource

private val LiveTvGuideSize.labelRes: StringResource
    get() = when (this) {
        LiveTvGuideSize.Small -> Res.string.live_tv_guide_size_small
        LiveTvGuideSize.Normal -> Res.string.live_tv_guide_size_normal
        LiveTvGuideSize.Large -> Res.string.live_tv_guide_size_large
        LiveTvGuideSize.ExtraLarge -> Res.string.live_tv_guide_size_extra_large
    }

@Composable
internal fun LiveTvGuideSizeRow(isTablet: Boolean, selected: LiveTvGuideSize) {
    var showSheet by remember { mutableStateOf(false) }
    SettingsNavigationRow(
        title = stringResource(Res.string.live_tv_guide_size),
        description = stringResource(selected.labelRes),
        isTablet = isTablet,
        onClick = { showSheet = true },
    )
    if (showSheet) LiveTvGuideSizeSheet(selected, onDismiss = { showSheet = false })
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun LiveTvGuideSizeSheet(current: LiveTvGuideSize, onDismiss: () -> Unit) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val scope = rememberCoroutineScope()
    fun close() {
        scope.launch { dismissNuvioBottomSheet(sheetState = sheetState, onDismiss = onDismiss) }
    }
    NuvioModalBottomSheet(onDismissRequest = ::close, sheetState = sheetState) {
        Column(modifier = Modifier.fillMaxWidth().padding(bottom = 16.dp)) {
            Text(
                text = stringResource(Res.string.live_tv_guide_size),
                style = MaterialTheme.typography.titleLarge,
                color = MaterialTheme.colorScheme.onSurface,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
            )
            LiveTvGuideSize.entries.forEach { size ->
                val selected = size == current
                NuvioBottomSheetActionRow(
                    title = stringResource(size.labelRes),
                    selected = selected,
                    onClick = {
                        LiveTvRepository.setGuideSize(size)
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
