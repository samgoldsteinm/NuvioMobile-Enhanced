package com.nuvio.app.features.player

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.nuvio.app.features.livetv.LiveTvSportsFollows
import com.nuvio.app.features.livetv.LiveTvSportsRepository
import com.nuvio.app.features.livetv.LiveTvSportsSession
import com.nuvio.app.features.livetv.LiveTvSportsSheetTab
import com.nuvio.app.features.livetv.SportsGamePages
import com.nuvio.app.features.livetv.rememberLiveTvEpgNowMillis
import com.nuvio.app.features.livetv.sheetTabs
import kotlinx.coroutines.delay
import nuvio.composeapp.generated.resources.Res
import nuvio.composeapp.generated.resources.action_close
import nuvio.composeapp.generated.resources.player_match_details
import org.jetbrains.compose.resources.stringResource

private const val SCORE_CHECK_MILLIS = 30_000L

internal fun PlayerScreenRuntime.openMatchPanel() {
    if (sportsSession?.hasMatchDetails != true) return
    showMatchPanel = true
    showSourcesPanel = false
    showEpisodesPanel = false
    showChaptersPanel = false
    showDiscTitlesPanel = false
    showQualityPanel = false
    showSpeedPanel = false
    showLiveChannelsPanel = false
    controlsVisible = false
}

@Composable
internal fun PlayerMatchPanel(visible: Boolean, session: LiveTvSportsSession, onDismiss: () -> Unit) {
    val scores by LiveTvSportsRepository.uiState.collectAsStateWithLifecycle()
    val follows by LiveTvSportsFollows.state.collectAsStateWithLifecycle()
    val event = remember(scores.events, session) { session.currentEvent() }
    val tabs = remember(event.league) { event.league.sheetTabs() - LiveTvSportsSheetTab.Watch }
    var tab by remember(session) { mutableStateOf(tabs.firstOrNull()) }
    val nowMillis = rememberLiveTvEpgNowMillis()
    LaunchedEffect(visible, event.league.id) {
        while (visible) {
            LiveTvSportsRepository.refreshLeague(event.league.id)
            delay(SCORE_CHECK_MILLIS)
        }
    }
    PlayerSidePanel(visible = visible, onDismiss = onDismiss, width = 460.dp) {
        Column(modifier = Modifier.fillMaxSize().padding(vertical = 14.dp)) {
            PlayerPanelHeader(
                title = stringResource(Res.string.player_match_details),
                modifier = Modifier.padding(horizontal = 18.dp),
            ) {
                PlayerDialogButton(label = stringResource(Res.string.action_close), onClick = onDismiss)
            }
            tab?.let { selected ->
                SportsGamePages(
                    event = event,
                    follows = follows,
                    nowMillis = nowMillis,
                    tabs = tabs,
                    selected = selected,
                    onSelect = { tab = it },
                    isCompact = true,
                    modifier = Modifier.weight(1f),
                )
            }
        }
    }
}
