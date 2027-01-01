package com.nuvio.app.features.livetv

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.ExperimentalMaterial3Api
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
import androidx.compose.ui.text.font.FontWeight
import com.nuvio.app.core.ui.NuvioInputField
import com.nuvio.app.core.ui.NuvioModalBottomSheet
import com.nuvio.app.core.ui.NuvioTokens
import com.nuvio.app.core.ui.dismissNuvioBottomSheet
import com.nuvio.app.core.ui.nuvio
import kotlinx.coroutines.launch
import nuvio.composeapp.generated.resources.Res
import nuvio.composeapp.generated.resources.live_tv_categories_description
import nuvio.composeapp.generated.resources.live_tv_categories_hidden_count
import nuvio.composeapp.generated.resources.live_tv_categories_hide_all
import nuvio.composeapp.generated.resources.live_tv_categories_no_matches
import nuvio.composeapp.generated.resources.live_tv_categories_search_placeholder
import nuvio.composeapp.generated.resources.live_tv_categories_show_all
import nuvio.composeapp.generated.resources.live_tv_categories_title
import org.jetbrains.compose.resources.stringResource

/** Opens the list of categories, where each can be removed from the category lists. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun LiveTvCategoriesChip(
    categories: List<LiveTvCategoryVisibility>,
    hidden: Set<String>,
    onHiddenChange: (Set<String>) -> Unit,
) {
    val tokens = MaterialTheme.nuvio
    var isSheetVisible by remember { mutableStateOf(false) }
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val coroutineScope = rememberCoroutineScope()
    val hiddenCount = categories.count { it.key in hidden }

    LiveTvPanelFilterChip(
        label = if (hiddenCount == 0) {
            stringResource(Res.string.live_tv_categories_title)
        } else {
            stringResource(Res.string.live_tv_categories_hidden_count, hiddenCount)
        },
        selected = hiddenCount > 0,
        onClick = { isSheetVisible = true },
    )

    if (!isSheetVisible) return
    var query by remember { mutableStateOf("") }
    val matches = remember(categories, query) {
        categories.filter { it.name.contains(query.trim(), ignoreCase = true) }
    }
    NuvioModalBottomSheet(
        scrollContent = false,
        onDismissRequest = {
            coroutineScope.launch {
                dismissNuvioBottomSheet(sheetState = sheetState, onDismiss = { isSheetVisible = false })
            }
        },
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
                    text = stringResource(Res.string.live_tv_categories_title),
                    modifier = Modifier.padding(horizontal = tokens.spacing.screenHorizontal)
                        .padding(top = NuvioTokens.Space.s14),
                    style = MaterialTheme.typography.titleLarge,
                    color = tokens.colors.textPrimary,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    text = stringResource(Res.string.live_tv_categories_description),
                    modifier = Modifier.padding(horizontal = tokens.spacing.screenHorizontal)
                        .padding(top = NuvioTokens.Space.s4, bottom = NuvioTokens.Space.s12),
                    style = MaterialTheme.typography.bodyMedium,
                    color = tokens.colors.textMuted,
                )
            }
            item(key = "search") {
                NuvioInputField(
                    value = query,
                    onValueChange = { query = it },
                    placeholder = stringResource(Res.string.live_tv_categories_search_placeholder),
                    modifier = Modifier.padding(horizontal = tokens.spacing.screenHorizontal),
                )
                // Both act on what the search found.
                Row(
                    modifier = Modifier.padding(
                        horizontal = tokens.spacing.screenHorizontal,
                        vertical = NuvioTokens.Space.s12,
                    ),
                    horizontalArrangement = Arrangement.spacedBy(NuvioTokens.Space.s8),
                ) {
                    LiveTvPanelFilterChip(
                        label = stringResource(Res.string.live_tv_categories_show_all),
                        selected = false,
                        onClick = { onHiddenChange(hidden - matches.mapTo(HashSet()) { it.key }) },
                    )
                    LiveTvPanelFilterChip(
                        label = stringResource(Res.string.live_tv_categories_hide_all),
                        selected = false,
                        onClick = { onHiddenChange(hidden + matches.map { it.key }) },
                    )
                }
                LiveTvFilterSheetDivider()
            }
            if (matches.isEmpty()) {
                item(key = "none") {
                    Text(
                        text = stringResource(Res.string.live_tv_categories_no_matches),
                        modifier = Modifier.padding(
                            horizontal = tokens.spacing.screenHorizontal,
                            vertical = NuvioTokens.Space.s14,
                        ),
                        style = MaterialTheme.typography.bodyMedium,
                        color = tokens.colors.textMuted,
                    )
                }
            }
            items(items = matches, key = { "category:${it.key}" }) { category ->
                val isHidden = category.key in hidden
                LiveTvFilterSheetRow(
                    title = "${category.name} (${category.channelCount})",
                    selected = !isHidden,
                    onClick = { onHiddenChange(if (isHidden) hidden - category.key else hidden + category.key) },
                )
                if (category != matches.last()) LiveTvFilterSheetDivider()
            }
        }
    }
}
