package com.nuvio.app.features.livetv

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.Language
import androidx.compose.material.icons.rounded.LocationOn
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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.nuvio.app.core.ui.NuvioInputField
import com.nuvio.app.core.ui.NuvioModalBottomSheet
import com.nuvio.app.core.ui.NuvioTokens
import com.nuvio.app.core.ui.dismissNuvioBottomSheet
import com.nuvio.app.core.ui.nuvio
import kotlinx.coroutines.launch
import nuvio.composeapp.generated.resources.Res
import nuvio.composeapp.generated.resources.live_tv_language_all
import nuvio.composeapp.generated.resources.live_tv_language_and_unknown
import nuvio.composeapp.generated.resources.live_tv_language_include_unknown
import nuvio.composeapp.generated.resources.live_tv_language_no_matches
import nuvio.composeapp.generated.resources.live_tv_language_search_placeholder
import nuvio.composeapp.generated.resources.live_tv_language_title
import nuvio.composeapp.generated.resources.live_tv_region_all
import nuvio.composeapp.generated.resources.live_tv_region_include_unknown
import nuvio.composeapp.generated.resources.live_tv_region_no_matches
import nuvio.composeapp.generated.resources.live_tv_region_search_placeholder
import nuvio.composeapp.generated.resources.live_tv_region_title
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource

private class LiveTvChoiceTexts(
    val icon: ImageVector,
    val title: StringResource,
    val all: StringResource,
    val includeUnknown: StringResource,
    val searchPlaceholder: StringResource,
    val noMatches: StringResource,
)

/** Opens the list of languages. The choice applies to every channel list and to the guide. */
@Composable
internal fun LiveTvLanguageChip(options: List<LiveTvLanguageOption>, selected: String, onSelected: (String) -> Unit) =
    LiveTvChoiceChip(
        options,
        selected,
        onSelected,
        LiveTvChoiceTexts(
            icon = Icons.Rounded.Language,
            title = Res.string.live_tv_language_title,
            all = Res.string.live_tv_language_all,
            includeUnknown = Res.string.live_tv_language_include_unknown,
            searchPlaceholder = Res.string.live_tv_language_search_placeholder,
            noMatches = Res.string.live_tv_language_no_matches,
        ),
    )

/** The same for regions. Works together with the language. */
@Composable
internal fun LiveTvRegionChip(options: List<LiveTvLanguageOption>, selected: String, onSelected: (String) -> Unit) =
    LiveTvChoiceChip(
        options,
        selected,
        onSelected,
        LiveTvChoiceTexts(
            icon = Icons.Rounded.LocationOn,
            title = Res.string.live_tv_region_title,
            all = Res.string.live_tv_region_all,
            includeUnknown = Res.string.live_tv_region_include_unknown,
            searchPlaceholder = Res.string.live_tv_region_search_placeholder,
            noMatches = Res.string.live_tv_region_no_matches,
        ),
    )

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun LiveTvChoiceChip(
    options: List<LiveTvLanguageOption>,
    saved: String,
    onSelected: (String) -> Unit,
    texts: LiveTvChoiceTexts,
) {
    val tokens = MaterialTheme.nuvio
    var isSheetVisible by remember { mutableStateOf(false) }
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val coroutineScope = rememberCoroutineScope()
    val choice = liveTvLanguageChoice(saved)
    val selected = options.firstOrNull { it.code == choice.code }
    val unknown = options.firstOrNull { it.code == LIVE_TV_LANGUAGE_UNKNOWN }
    val shape = tokens.shapes.chip
    val tint = if (selected != null) tokens.colors.accent else tokens.colors.textMuted

    Row(
        modifier = Modifier
            .clip(shape)
            .background(if (selected != null) tokens.colors.overlaySelected else tokens.colors.surface)
            .border(
                width = if (selected != null) 0.dp else NuvioTokens.Border.thin,
                color = if (selected != null) Color.Transparent else tokens.colors.borderSubtle,
                shape = shape,
            )
            .clickable { isSheetVisible = true }
            .padding(horizontal = 16.dp, vertical = 9.dp),
        horizontalArrangement = Arrangement.spacedBy(NuvioTokens.Space.s6),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            imageVector = texts.icon,
            contentDescription = null,
            modifier = Modifier.size(NuvioTokens.Icon.sm),
            tint = tint,
        )
        Text(
            text = when {
                selected == null -> stringResource(texts.all)
                choice.withUnknown && unknown != null && selected != unknown ->
                    stringResource(Res.string.live_tv_language_and_unknown, selected.label)
                else -> selected.label
            },
            style = MaterialTheme.typography.labelLarge,
            color = if (selected != null) tokens.colors.accent else tokens.colors.textSecondary,
            fontWeight = if (selected != null) FontWeight.SemiBold else FontWeight.Medium,
            maxLines = 1,
        )
        Icon(
            imageVector = Icons.Rounded.KeyboardArrowDown,
            contentDescription = null,
            modifier = Modifier.size(NuvioTokens.Icon.sm + NuvioTokens.Space.s2),
            tint = tint,
        )
    }

    if (!isSheetVisible) return
    fun close() {
        coroutineScope.launch {
            dismissNuvioBottomSheet(sheetState = sheetState, onDismiss = { isSheetVisible = false })
        }
    }

    fun select(code: String) {
        onSelected(choice.copy(code = code).saved)
        close()
    }

    var query by remember { mutableStateOf("") }
    val matches = remember(options, query) {
        options.filter { it.label.contains(query.trim(), ignoreCase = true) }
    }
    NuvioModalBottomSheet(
        scrollContent = false,
        onDismissRequest = ::close,
        sheetState = sheetState,
    ) {
        LazyColumn(
            modifier = Modifier
                .align(Alignment.CenterHorizontally)
                .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal))
                .widthIn(max = tokens.components.sheetMaxWidth)
                .fillMaxWidth(),
            contentPadding = PaddingValues(bottom = tokens.spacing.screenHorizontal),
        ) {
            item(key = "title") {
                Text(
                    text = stringResource(texts.title),
                    modifier = Modifier.padding(
                        horizontal = tokens.spacing.screenHorizontal,
                        vertical = NuvioTokens.Space.s14,
                    ),
                    style = MaterialTheme.typography.titleLarge,
                    color = tokens.colors.textPrimary,
                    fontWeight = FontWeight.SemiBold,
                )
                LiveTvFilterSheetDivider()
            }
            item(key = "search") {
                NuvioInputField(
                    value = query,
                    onValueChange = { query = it },
                    placeholder = stringResource(texts.searchPlaceholder),
                    modifier = Modifier.padding(
                        horizontal = tokens.spacing.screenHorizontal,
                        vertical = NuvioTokens.Space.s12,
                    ),
                )
                LiveTvFilterSheetDivider()
            }
            if (query.isBlank()) {
                item(key = "all") {
                    LiveTvFilterSheetRow(
                        title = stringResource(texts.all),
                        icon = texts.icon,
                        selected = selected == null,
                        onClick = { select("") },
                    )
                    LiveTvFilterSheetDivider()
                }
                if (unknown != null) {
                    item(key = "with-unknown") {
                        LiveTvFilterSheetSwitchRow(
                            title = stringResource(texts.includeUnknown, unknown.channelCount),
                            checked = choice.withUnknown,
                            onCheckedChange = { onSelected(choice.copy(withUnknown = it).saved) },
                        )
                        LiveTvFilterSheetDivider()
                    }
                }
            } else if (matches.isEmpty()) {
                item(key = "none") {
                    Text(
                        text = stringResource(texts.noMatches),
                        modifier = Modifier.padding(
                            horizontal = tokens.spacing.screenHorizontal,
                            vertical = NuvioTokens.Space.s14,
                        ),
                        style = MaterialTheme.typography.bodyMedium,
                        color = tokens.colors.textMuted,
                    )
                }
            }
            items(items = matches, key = { "choice:${it.code}" }) { option ->
                LiveTvFilterSheetRow(
                    title = "${option.label} (${option.channelCount})",
                    selected = option.code == choice.code,
                    onClick = { select(option.code) },
                )
                if (option != matches.last()) LiveTvFilterSheetDivider()
            }
        }
    }
}
