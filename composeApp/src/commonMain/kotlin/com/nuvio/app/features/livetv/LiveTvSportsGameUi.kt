package com.nuvio.app.features.livetv

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.intl.Locale
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import com.nuvio.app.core.format.formatDateSkeleton
import com.nuvio.app.core.ui.PlatformBackHandler
import com.nuvio.app.core.ui.nuvio
import kotlinx.coroutines.delay
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import nuvio.composeapp.generated.resources.Res
import nuvio.composeapp.generated.resources.action_back
import nuvio.composeapp.generated.resources.live_tv_sports_game_about
import nuvio.composeapp.generated.resources.live_tv_sports_game_age
import nuvio.composeapp.generated.resources.live_tv_sports_game_all_plays
import nuvio.composeapp.generated.resources.live_tv_sports_game_bats_throws
import nuvio.composeapp.generated.resources.live_tv_sports_game_birthplace
import nuvio.composeapp.generated.resources.live_tv_sports_game_college
import nuvio.composeapp.generated.resources.live_tv_sports_game_country
import nuvio.composeapp.generated.resources.live_tv_sports_game_draft
import nuvio.composeapp.generated.resources.live_tv_sports_game_experience
import nuvio.composeapp.generated.resources.live_tv_sports_game_height
import nuvio.composeapp.generated.resources.live_tv_sports_game_injuries
import nuvio.composeapp.generated.resources.live_tv_sports_game_injury
import nuvio.composeapp.generated.resources.live_tv_sports_game_no_players
import nuvio.composeapp.generated.resources.live_tv_sports_game_no_plays
import nuvio.composeapp.generated.resources.live_tv_sports_game_no_profile
import nuvio.composeapp.generated.resources.live_tv_sports_game_recent
import nuvio.composeapp.generated.resources.live_tv_sports_game_roster
import nuvio.composeapp.generated.resources.live_tv_sports_game_scoring
import nuvio.composeapp.generated.resources.live_tv_sports_game_season
import nuvio.composeapp.generated.resources.live_tv_sports_game_show_all
import nuvio.composeapp.generated.resources.live_tv_sports_game_this_game
import nuvio.composeapp.generated.resources.live_tv_sports_game_weight
import nuvio.composeapp.generated.resources.live_tv_sports_game_win_chance
import nuvio.composeapp.generated.resources.live_tv_sports_hub_details_failed
import nuvio.composeapp.generated.resources.live_tv_sports_hub_spoiler
import org.jetbrains.compose.resources.stringResource
import kotlin.time.Instant

private const val LIVE_REFRESH_MILLIS = 60_000L
private const val PLAYS_SHOWN = 40
private const val INJURIES_SHOWN = 4
private val boxNameWidth = 158.dp
private val boxRowHeight = 46.dp

/** The details of one game, shared by every tab and page so that they load once and reveal the score together. */
@Stable
internal class SportsGameState(val event: LiveTvSportsEvent, private val hideScores: Boolean) {
    var isRevealed by mutableStateOf(false)
    var result by mutableStateOf<Result<LiveTvSportsDetails>?>(null)
    var attempt by mutableStateOf(0)

    val isHidden: Boolean
        get() = hideScores && !isRevealed && event.state != LiveTvSportsState.Upcoming
    val details: LiveTvSportsDetails?
        get() = result?.getOrNull()?.forState(event.state)?.takeIf { !isHidden }

    fun retry() {
        result = null
        attempt++
    }
}

private class KeptGame {
    var value: SportsGameState? = null
}

/** What is open on the tabs. A player's page covers them, and going back shows them as they were. */
@Stable
private class SportsTabsState {
    var teamIndex by mutableStateOf(0)
    var onlyScoring by mutableStateOf(false)
    val openPlays = mutableStateMapOf<String, Boolean>()
    val tabScroll = ScrollState(0)
}

@Composable
internal fun rememberSportsGame(event: LiveTvSportsEvent, hideScores: Boolean): SportsGameState {
    val kept = remember(event.key) { KeptGame() }
    val game = remember(event, hideScores) {
        SportsGameState(event, hideScores).also { next ->
            kept.value?.let { last ->
                next.isRevealed = last.isRevealed
                next.result = last.result
                next.attempt = last.attempt
            }
            kept.value = next
        }
    }
    LaunchedEffect(event.key, event.state, game.attempt, game.isHidden) {
        if (!event.league.hasDetails || game.isHidden) return@LaunchedEffect
        kept.value?.result = LiveTvSportsDetailsRepository.details(event)
        while (event.state == LiveTvSportsState.Live) {
            delay(LIVE_REFRESH_MILLIS)
            kept.value?.result = LiveTvSportsDetailsRepository.details(event)
        }
    }
    return game
}

internal sealed interface SportsPage {
    data class Player(val athlete: LiveTvSportsAthlete) : SportsPage
    data class Team(val teamId: String, val name: String, val logoUrl: String?) : SportsPage
}

/** A game's header and tabs. Players and teams open on top of it, with their own way back. */
@Composable
internal fun SportsGamePages(
    event: LiveTvSportsEvent,
    follows: LiveTvSportsFollowState,
    nowMillis: Long,
    tabs: List<LiveTvSportsSheetTab>,
    selected: LiveTvSportsSheetTab,
    onSelect: (LiveTvSportsSheetTab) -> Unit,
    isCompact: Boolean,
    modifier: Modifier = Modifier,
    watch: @Composable ColumnScope.() -> Unit = {},
) {
    val game = rememberSportsGame(event, follows.hideScores)
    var pages by remember(event.key) { mutableStateOf(emptyList<SportsPage>()) }
    val open: (SportsPage) -> Unit = { if (it != pages.lastOrNull()) pages = pages + it }
    val gameScroll = rememberScrollState()
    val view = remember(event.key) { SportsTabsState() }
    val page = pages.lastOrNull()
    PlatformBackHandler(enabled = page != null) { pages = pages.dropLast(1) }
    if (page != null) {
        key(pages.size, page) {
            Column(modifier.fillMaxWidth()) {
                SportsPageBar(page) { pages = pages.dropLast(1) }
                Column(Modifier.fillMaxWidth().weight(1f, fill = false).verticalScroll(rememberScrollState()).padding(bottom = 24.dp)) {
                    when (page) {
                        is SportsPage.Player -> SportsPlayerPage(game, page.athlete)
                        is SportsPage.Team -> SportsRoster(event.league, page.teamId) { open(SportsPage.Player(it)) }
                    }
                }
            }
        }
        return
    }
    val details = game.details
    val shownTabs = tabs.filter { tab ->
        when (tab) {
            LiveTvSportsSheetTab.Plays -> details?.plays?.isNotEmpty() == true
            LiveTvSportsSheetTab.Stats -> details?.stats?.isNotEmpty() == true
            LiveTvSportsSheetTab.Players -> event.competitors.any { it.teamId != null }
            else -> true
        }
    }
    val tab = if (selected in shownTabs) selected else shownTabs.first()
    Column(modifier.fillMaxWidth().verticalScroll(gameScroll)) {
        SportsSheetHeader(event = event, follows = follows, nowMillis = nowMillis, isCompact = isCompact) { team ->
            team.teamId?.let { open(SportsPage.Team(it, team.name, team.logoUrl)) }
        }
        if (shownTabs.size > 1) SportsSheetTabs(tabs = shownTabs, selected = tab, onSelect = onSelect, scroll = view.tabScroll)
        when (tab) {
            LiveTvSportsSheetTab.Watch -> watch()
            LiveTvSportsSheetTab.Table ->
                SportsTableTab(event = event, followedKeys = follows.teamKeys, hideScores = follows.hideScores)
            LiveTvSportsSheetTab.Players -> SportsPlayersTab(game, view, open)
            else -> SportsGameContent(game) { loaded ->
                when (tab) {
                    LiveTvSportsSheetTab.Plays -> SportsPlaysTab(event, view, loaded.plays)
                    LiveTvSportsSheetTab.Stats -> SportsTeamStatsTab(event, loaded.stats)
                    else -> SportsOverviewTab(event, loaded) { open(SportsPage.Player(it)) }
                }
            }
        }
        Box(Modifier.height(20.dp))
    }
}

@Composable
private fun SportsGameContent(game: SportsGameState, content: @Composable (LiveTvSportsDetails) -> Unit) {
    val result = game.result
    val details = game.details
    when {
        game.isHidden -> SportsTapNote(stringResource(Res.string.live_tv_sports_hub_spoiler)) { game.isRevealed = true }
        result == null -> SportsLoading()
        details == null -> SportsTapNote(stringResource(Res.string.live_tv_sports_hub_details_failed)) { game.retry() }
        else -> content(details)
    }
}

@Composable
private fun SportsPageBar(page: SportsPage, onBack: () -> Unit) {
    val tokens = MaterialTheme.nuvio
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        IconButton(onClick = onBack) {
            Icon(Icons.AutoMirrored.Rounded.ArrowBack, stringResource(Res.string.action_back), tint = tokens.colors.textPrimary)
        }
        if (page is SportsPage.Team) {
            SportsLogo(url = page.logoUrl, size = 28.dp)
            Text(
                text = page.name,
                style = MaterialTheme.typography.titleMedium,
                color = tokens.colors.textPrimary,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
internal fun SportsPhoto(athlete: LiveTvSportsAthlete, size: Dp) {
    val tokens = MaterialTheme.nuvio
    var isLoaded by remember(athlete.photoUrl) { mutableStateOf(false) }
    Box(
        modifier = Modifier.size(size).clip(CircleShape).background(tokens.colors.overlaySelected),
        contentAlignment = Alignment.Center,
    ) {
        if (!isLoaded) {
            Text(
                text = remember(athlete.name) { athlete.name.split(' ').filter { it.isNotBlank() }.let { listOfNotNull(it.firstOrNull(), it.drop(1).lastOrNull()) }.joinToString("") { it.take(1).uppercase() } },
                style = if (size > 60.dp) MaterialTheme.typography.headlineSmall else MaterialTheme.typography.labelSmall,
                color = tokens.colors.textSecondary,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
            )
        }
        if (athlete.photoUrl != null) {
            AsyncImage(
                model = athlete.photoUrl,
                contentDescription = null,
                modifier = Modifier.fillMaxSize(),
                contentScale = ContentScale.Crop,
                onSuccess = { isLoaded = true },
            )
        }
    }
}

/** Very dark team colours would vanish on the dark page. */
private fun LiveTvSportsCompetitor?.barColor(fallback: Color): Color {
    val color = this?.color?.let { Color(it) } ?: return fallback
    return if (color.luminance() < 0.08f) lerp(color, Color.White, 0.35f) else color
}

@Composable
internal fun SportsWinChance(event: LiveTvSportsEvent, homeChance: Int) {
    val tokens = MaterialTheme.nuvio
    val away = event.competitors.firstOrNull { !it.isHome } ?: return
    val home = event.competitors.firstOrNull { it.isHome } ?: return
    SportsSheetSection(stringResource(Res.string.live_tv_sports_game_win_chance))
    Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 4.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row {
            listOf(away to 100 - homeChance, home to homeChance).forEachIndexed { index, (team, chance) ->
                Text(
                    text = if (index == 0) "$chance%  ${team.shortName}" else "${team.shortName}  $chance%",
                    modifier = Modifier.weight(1f),
                    style = MaterialTheme.typography.bodyMedium,
                    color = tokens.colors.textPrimary,
                    fontWeight = if (chance >= 50) FontWeight.Bold else FontWeight.Normal,
                    textAlign = if (index == 0) TextAlign.Start else TextAlign.End,
                    maxLines = 1,
                )
            }
        }
        Row(
            modifier = Modifier.fillMaxWidth().height(8.dp).clip(CircleShape),
            horizontalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            val share = (homeChance / 100f).coerceIn(0.01f, 0.99f)
            Box(Modifier.weight(1f - share).height(8.dp).background(away.barColor(tokens.colors.accent)))
            Box(Modifier.weight(share).height(8.dp).background(home.barColor(tokens.colors.textSecondary)))
        }
    }
}

@Composable
internal fun SportsInjuries(event: LiveTvSportsEvent, injuries: List<LiveTvSportsInjury>, onPlayer: (LiveTvSportsAthlete) -> Unit) {
    val tokens = MaterialTheme.nuvio
    SportsSheetSection(stringResource(Res.string.live_tv_sports_game_injuries))
    injuries.groupBy { it.isHome }.forEach { (isHome, members) ->
        var showsAll by remember(event.key, isHome) { mutableStateOf(false) }
        event.competitors.firstOrNull { it.isHome == isHome }?.let { team ->
            Row(
                modifier = Modifier.padding(horizontal = 20.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                SportsLogo(url = team.logoUrl, size = 20.dp)
                Text(team.shortName, style = MaterialTheme.typography.labelLarge, color = tokens.colors.textPrimary, fontWeight = FontWeight.SemiBold)
            }
        }
        (if (showsAll) members else members.take(INJURIES_SHOWN)).forEach { injury ->
            SportsAthleteRow(
                athlete = injury.athlete,
                note = listOfNotNull(injury.athlete.position, injury.detail).joinToString(" · "),
                end = injury.status,
                endColor = injuryColor(injury.status),
                onClick = onPlayer,
            )
        }
        if (!showsAll && members.size > INJURIES_SHOWN) {
            SportsTapNote(stringResource(Res.string.live_tv_sports_game_show_all, members.size)) { showsAll = true }
        }
    }
}

@Composable
private fun injuryColor(status: String): Color = when {
    status.startsWith("Out", ignoreCase = true) || status.startsWith("Injured", ignoreCase = true) -> Color(0xFFE57373)
    else -> MaterialTheme.nuvio.colors.warning
}

@Composable
internal fun SportsAthleteRow(
    athlete: LiveTvSportsAthlete,
    note: String,
    end: String? = null,
    endColor: Color = MaterialTheme.nuvio.colors.textMuted,
    onClick: (LiveTvSportsAthlete) -> Unit,
) {
    val tokens = MaterialTheme.nuvio
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(enabled = athlete.id != null) { onClick(athlete) }
            .padding(horizontal = 20.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        SportsPhoto(athlete, 36.dp)
        Column(Modifier.weight(1f)) {
            Text(
                text = listOfNotNull(athlete.name, athlete.number?.let { "#$it" }).joinToString("  "),
                style = MaterialTheme.typography.bodyMedium,
                color = tokens.colors.textPrimary,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (note.isNotBlank()) {
                Text(note, style = MaterialTheme.typography.bodySmall, color = tokens.colors.textMuted, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        if (end != null) {
            Text(end, style = MaterialTheme.typography.labelMedium, color = endColor, fontWeight = FontWeight.SemiBold, maxLines = 1)
        }
    }
}

private fun gameDate(startMillis: Long): String {
    val date = Instant.fromEpochMilliseconds(startMillis).toLocalDateTime(TimeZone.currentSystemDefault()).date
    return formatDateSkeleton(date.toString(), Locale.current.toLanguageTag(), "MMMd")
}

@Composable
internal fun SportsSeries(series: LiveTvSportsSeries) {
    val tokens = MaterialTheme.nuvio
    SportsSheetSection(series.title)
    Text(
        text = series.summary,
        modifier = Modifier.padding(horizontal = 20.dp, vertical = 2.dp),
        style = MaterialTheme.typography.bodyMedium,
        color = tokens.colors.textPrimary,
        fontWeight = FontWeight.SemiBold,
    )
    series.meetings.forEach { meeting ->
        Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(
                text = meeting.startMillis?.let(::gameDate).orEmpty(),
                modifier = Modifier.width(64.dp),
                style = MaterialTheme.typography.bodySmall,
                color = tokens.colors.textMuted,
                maxLines = 1,
            )
            Text(
                text = "${meeting.away} @ ${meeting.home}",
                modifier = Modifier.weight(1f),
                style = MaterialTheme.typography.bodySmall,
                color = tokens.colors.textPrimary,
            )
            Text(meeting.score, style = MaterialTheme.typography.bodySmall, color = tokens.colors.textPrimary, fontWeight = FontWeight.SemiBold)
        }
    }
}

@Composable
private fun SportsChoices(labels: List<String>, selected: Int, logos: List<String?> = emptyList(), onSelect: (Int) -> Unit) {
    val tokens = MaterialTheme.nuvio
    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        labels.forEachIndexed { index, label ->
            val isSelected = index == selected
            Row(
                modifier = Modifier
                    .weight(1f)
                    .clip(RoundedCornerShape(12.dp))
                    .background(if (isSelected) tokens.colors.overlaySelected else tokens.colors.surface)
                    .clickable { onSelect(index) }
                    .heightIn(min = 44.dp)
                    .padding(horizontal = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
            ) {
                if (index in logos.indices) SportsLogo(url = logos[index], size = 22.dp)
                Text(
                    text = label,
                    style = MaterialTheme.typography.labelLarge,
                    color = if (isSelected) tokens.colors.textPrimary else tokens.colors.textSecondary,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun SportsPlaysTab(event: LiveTvSportsEvent, view: SportsTabsState, groups: List<LiveTvSportsPlayGroup>) {
    val onlyScoring = view.onlyScoring
    val opened = view.openPlays
    SportsChoices(
        labels = listOf(stringResource(Res.string.live_tv_sports_game_all_plays), stringResource(Res.string.live_tv_sports_game_scoring)),
        selected = if (onlyScoring) 1 else 0,
        onSelect = { view.onlyScoring = it == 1 },
    )
    val shown = remember(groups, onlyScoring) {
        if (onlyScoring) groups.map { group -> group.copy(plays = group.plays.filter { it.isScoring }) }.filter { it.plays.isNotEmpty() } else groups
    }
    if (shown.isEmpty()) SportsSheetNote(stringResource(Res.string.live_tv_sports_game_no_plays))
    shown.forEachIndexed { index, group ->
        // Counted from the first group, so an opened one stays open when a newer one arrives.
        val id = "${shown.size - index}:${group.title}"
        val isOpen = opened[id] ?: (onlyScoring || index == 0)
        key(id) { SportsPlayGroup(event, group, isOpen) { opened[id] = !isOpen } }
    }
}

@Composable
private fun SportsPlayGroup(event: LiveTvSportsEvent, group: LiveTvSportsPlayGroup, isOpen: Boolean, onToggle: () -> Unit) {
    val tokens = MaterialTheme.nuvio
    var showsAll by remember { mutableStateOf(false) }
    Row(
        modifier = Modifier.fillMaxWidth().clickable(onClick = onToggle).heightIn(min = 48.dp).padding(horizontal = 16.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Icon(
            imageVector = if (isOpen) Icons.Rounded.KeyboardArrowDown else Icons.AutoMirrored.Rounded.KeyboardArrowRight,
            contentDescription = null,
            tint = tokens.colors.textMuted,
            modifier = Modifier.size(20.dp),
        )
        if (group.isHome != null) SportsLogo(url = event.competitors.firstOrNull { it.isHome == group.isHome }?.logoUrl, size = 24.dp)
        Column(Modifier.weight(1f)) {
            Text(group.title, style = MaterialTheme.typography.titleSmall, color = tokens.colors.textPrimary, fontWeight = FontWeight.SemiBold)
            if (group.subtitle != null) Text(group.subtitle, style = MaterialTheme.typography.bodySmall, color = tokens.colors.textMuted)
        }
        group.plays.firstOrNull { it.score != null }?.score?.let {
            Text(it, style = MaterialTheme.typography.labelLarge, color = tokens.colors.accent, fontWeight = FontWeight.Bold)
        }
    }
    if (!isOpen) return
    (if (showsAll) group.plays else group.plays.take(PLAYS_SHOWN)).forEach { play -> SportsPlayRow(event, play, showsTeam = group.isHome == null) }
    if (!showsAll && group.plays.size > PLAYS_SHOWN) {
        SportsTapNote(stringResource(Res.string.live_tv_sports_game_show_all, group.plays.size)) { showsAll = true }
    }
}

@Composable
private fun SportsPlayRow(event: LiveTvSportsEvent, play: LiveTvSportsPlay, showsTeam: Boolean) {
    val tokens = MaterialTheme.nuvio
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(if (play.isScoring) tokens.colors.accent.copy(alpha = 0.12f) else Color.Transparent)
            .padding(horizontal = 20.dp, vertical = 7.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        if (play.clock.isNotBlank()) {
            Text(play.clock, Modifier.width(62.dp), style = MaterialTheme.typography.labelMedium, color = tokens.colors.textMuted, maxLines = 2)
        }
        if (showsTeam) {
            Box(Modifier.width(20.dp)) {
                play.isHome?.let { isHome -> SportsLogo(url = event.competitors.firstOrNull { it.isHome == isHome }?.logoUrl, size = 20.dp) }
            }
        }
        Text(
            text = play.text,
            modifier = Modifier.weight(1f),
            style = MaterialTheme.typography.bodyMedium,
            color = tokens.colors.textPrimary,
            fontWeight = if (play.isScoring) FontWeight.SemiBold else FontWeight.Normal,
        )
        if (play.score != null) {
            Text(play.score, style = MaterialTheme.typography.labelLarge, color = tokens.colors.textPrimary, fontWeight = FontWeight.Bold, maxLines = 1)
        }
    }
}

@Composable
private fun SportsPlayersTab(game: SportsGameState, view: SportsTabsState, open: (SportsPage) -> Unit) {
    val event = game.event
    val teams = remember(event) { event.competitors.filter { it.teamId != null } }
    val team = teams.getOrNull(view.teamIndex) ?: teams.firstOrNull() ?: return
    val teamId = team.teamId ?: return
    SportsChoices(
        labels = teams.map { it.shortName.ifBlank { it.name } },
        selected = teams.indexOf(team),
        logos = teams.map { it.logoUrl },
        onSelect = { view.teamIndex = it },
    )
    val openPlayer: (LiveTvSportsAthlete) -> Unit = { open(SportsPage.Player(it)) }
    val hasPlayed = event.state != LiveTvSportsState.Upcoming
    if (game.isHidden) {
        SportsTapNote(stringResource(Res.string.live_tv_sports_hub_spoiler)) { game.isRevealed = true }
    } else if (hasPlayed && game.result == null) {
        SportsLoading()
        return
    }
    val box = game.details?.boxes?.firstOrNull { it.isHome == team.isHome }
    if (box == null) {
        key(teamId) { SportsRoster(event.league, teamId, openPlayer) }
        return
    }
    SportsTapNote(stringResource(Res.string.live_tv_sports_game_roster, team.shortName)) {
        open(SportsPage.Team(teamId, team.name, team.logoUrl))
    }
    box.groups.forEach { group -> key(teamId, group.title) { SportsBoxTable(group, openPlayer) } }
}

private fun statWidth(label: String, values: List<String>): Dp = (maxOf(label.length, values.maxOfOrNull { it.length } ?: 0) * 8 + 14).coerceIn(34, 84).dp

@Composable
private fun SportsBoxTable(group: LiveTvSportsBoxGroup, onPlayer: (LiveTvSportsAthlete) -> Unit) {
    val tokens = MaterialTheme.nuvio
    if (group.title.isNotBlank()) SportsSheetSection(group.title)
    val widths = remember(group) { group.columns.mapIndexed { index, column -> statWidth(column.label, group.rows.map { it.values[index] } + listOfNotNull(group.totals.getOrNull(index))) } }
    Row(Modifier.fillMaxWidth().padding(start = 16.dp)) {
        Column(Modifier.width(boxNameWidth)) {
            Box(Modifier.height(28.dp))
            group.rows.forEach { row ->
                Row(
                    modifier = Modifier.fillMaxWidth().height(boxRowHeight).clickable(enabled = row.athlete.id != null) { onPlayer(row.athlete) },
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    SportsPhoto(row.athlete, 30.dp)
                    Column(Modifier.weight(1f)) {
                        Text(
                            text = row.athlete.name,
                            style = MaterialTheme.typography.bodySmall,
                            color = tokens.colors.textPrimary,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        val note = listOfNotNull(row.athlete.number?.let { "#$it" }, row.athlete.position).joinToString(" · ")
                        if (note.isNotBlank()) {
                            Text(note, style = MaterialTheme.typography.labelSmall, color = tokens.colors.textMuted, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
            }
        }
        Column(Modifier.weight(1f).horizontalScroll(rememberScrollState()).padding(end = 12.dp)) {
            SportsStatCells(group.columns.map { it.label }, widths, 28.dp, tokens.colors.textMuted, FontWeight.Medium)
            group.rows.forEach { row ->
                SportsStatCells(
                    values = row.values,
                    widths = widths,
                    height = boxRowHeight,
                    color = tokens.colors.textPrimary,
                    weight = FontWeight.Normal,
                    modifier = Modifier.clickable(enabled = row.athlete.id != null) { onPlayer(row.athlete) },
                )
            }
            if (group.totals.isNotEmpty()) SportsStatCells(group.totals, widths, 34.dp, tokens.colors.textSecondary, FontWeight.Bold)
        }
    }
}

@Composable
private fun SportsStatCells(values: List<String>, widths: List<Dp>, height: Dp, color: Color, weight: FontWeight, modifier: Modifier = Modifier) {
    Row(modifier.height(height), verticalAlignment = Alignment.CenterVertically) {
        values.forEachIndexed { index, value -> SportsTableCell(value, widths[index], color, weight) }
    }
}

@Composable
private fun SportsRoster(league: LiveTvSportsLeague, teamId: String, onPlayer: (LiveTvSportsAthlete) -> Unit) {
    var result by remember { mutableStateOf<Result<List<LiveTvSportsRosterGroup>>?>(null) }
    var attempt by remember { mutableStateOf(0) }
    LaunchedEffect(league.path, teamId, attempt) { result = LiveTvSportsDetailsRepository.roster(league, teamId) }
    val current = result
    val groups = current?.getOrNull()
    when {
        current == null -> SportsLoading()
        groups == null -> SportsTapNote(stringResource(Res.string.live_tv_sports_hub_details_failed)) {
            result = null
            attempt++
        }
        groups.isEmpty() -> SportsSheetNote(stringResource(Res.string.live_tv_sports_game_no_players))
        else -> groups.forEach { group ->
            if (group.title != null) SportsSheetSection(group.title)
            group.players.forEach { player ->
                SportsAthleteRow(
                    athlete = player,
                    note = player.position.orEmpty(),
                    end = player.injury,
                    endColor = injuryColor(player.injury.orEmpty()),
                    onClick = onPlayer,
                )
            }
        }
    }
}

@Composable
private fun SportsPlayerPage(game: SportsGameState, shown: LiveTvSportsAthlete) {
    val tokens = MaterialTheme.nuvio
    val league = game.event.league
    var result by remember { mutableStateOf<Result<LiveTvSportsProfile>?>(null) }
    var attempt by remember { mutableStateOf(0) }
    LaunchedEffect(shown.id, attempt) { if (shown.id != null) result = LiveTvSportsDetailsRepository.profile(league, shown.id) }
    val profile = result?.getOrNull()
    val athlete = profile?.athlete?.let { it.copy(photoUrl = it.photoUrl ?: shown.photoUrl, position = it.position ?: shown.position) } ?: shown
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        SportsPhoto(athlete, 88.dp)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(athlete.name, style = MaterialTheme.typography.headlineSmall, color = tokens.colors.textPrimary, fontWeight = FontWeight.Bold)
            Text(
                text = listOfNotNull(athlete.number?.let { "#$it" }, athlete.position, profile?.team).joinToString(" · "),
                style = MaterialTheme.typography.bodyMedium,
                color = tokens.colors.textSecondary,
            )
            val body = profile?.facts.orEmpty().filter { it.kind in bodyFacts }
            if (body.isNotEmpty()) {
                Text(
                    text = body.map { if (it.kind == LiveTvSportsFact.Kind.Age) "${factLabel(it.kind)} ${it.value}" else it.value }.joinToString(" · "),
                    style = MaterialTheme.typography.bodyMedium,
                    color = tokens.colors.textMuted,
                )
            }
        }
    }
    if (game.isHidden) {
        SportsTapNote(stringResource(Res.string.live_tv_sports_hub_spoiler)) { game.isRevealed = true }
    } else {
        val lines = remember(game.details, shown.id) {
            game.details?.boxes.orEmpty().flatMap { it.groups }.mapNotNull { group ->
                group.rows.firstOrNull { it.athlete.id == shown.id && shown.id != null }?.let { group to it }
            }
        }
        if (lines.isNotEmpty()) SportsSheetSection(stringResource(Res.string.live_tv_sports_game_this_game))
        lines.forEach { (group, row) ->
            SportsStatTiles(
                title = group.title.takeIf { lines.size > 1 },
                tiles = group.columns.mapIndexed { index, column -> LiveTvSportsHeadline(column.label, row.values[index], null) },
            )
        }
    }
    when {
        shown.id == null -> Unit
        result == null -> SportsLoading()
        profile == null -> SportsTapNote(stringResource(Res.string.live_tv_sports_hub_details_failed)) {
            result = null
            attempt++
        }
        profile.isEmpty -> SportsSheetNote(stringResource(Res.string.live_tv_sports_game_no_profile))
        else -> SportsProfile(profile, showsRecent = !game.isHidden)
    }
}

/** Shown next to the photo instead of in the list below. */
private val bodyFacts = setOf(LiveTvSportsFact.Kind.Age, LiveTvSportsFact.Kind.Height, LiveTvSportsFact.Kind.Weight)

@Composable
private fun SportsProfile(profile: LiveTvSportsProfile, showsRecent: Boolean) {
    if (profile.headlines.isNotEmpty() || profile.season != null) SportsSheetSection(stringResource(Res.string.live_tv_sports_game_season))
    if (profile.headlines.isNotEmpty()) SportsStatTiles(profile.headlineTitle, profile.headlines)
    profile.season?.let { SportsNumberTable(it) }
    if (showsRecent && profile.recent.isNotEmpty()) {
        SportsSheetSection(stringResource(Res.string.live_tv_sports_game_recent))
        profile.recent.forEach { SportsNumberTable(it) }
    }
    val facts = profile.facts.filterNot { it.kind in bodyFacts }
    if (facts.isNotEmpty()) {
        SportsSheetSection(stringResource(Res.string.live_tv_sports_game_about))
        facts.forEach { fact ->
            Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 5.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(factLabel(fact.kind), Modifier.width(110.dp), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.nuvio.colors.textMuted)
                Text(fact.value, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.nuvio.colors.textPrimary)
            }
        }
    }
}

@Composable
private fun factLabel(kind: LiveTvSportsFact.Kind): String = stringResource(
    when (kind) {
        LiveTvSportsFact.Kind.Age -> Res.string.live_tv_sports_game_age
        LiveTvSportsFact.Kind.Height -> Res.string.live_tv_sports_game_height
        LiveTvSportsFact.Kind.Weight -> Res.string.live_tv_sports_game_weight
        LiveTvSportsFact.Kind.Birthplace -> Res.string.live_tv_sports_game_birthplace
        LiveTvSportsFact.Kind.Country -> Res.string.live_tv_sports_game_country
        LiveTvSportsFact.Kind.College -> Res.string.live_tv_sports_game_college
        LiveTvSportsFact.Kind.Draft -> Res.string.live_tv_sports_game_draft
        LiveTvSportsFact.Kind.Experience -> Res.string.live_tv_sports_game_experience
        LiveTvSportsFact.Kind.BatsThrows -> Res.string.live_tv_sports_game_bats_throws
        LiveTvSportsFact.Kind.Injury -> Res.string.live_tv_sports_game_injury
    },
)

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SportsStatTiles(title: String?, tiles: List<LiveTvSportsHeadline>) {
    val tokens = MaterialTheme.nuvio
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        if (!title.isNullOrBlank()) {
            Text(title, Modifier.padding(horizontal = 4.dp), style = MaterialTheme.typography.bodySmall, color = tokens.colors.textMuted)
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            tiles.forEach { tile ->
                Column(
                    modifier = Modifier
                        .clip(RoundedCornerShape(10.dp))
                        .background(tokens.colors.surface)
                        .widthIn(min = 62.dp)
                        .padding(horizontal = 10.dp, vertical = 8.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Text(tile.value.ifBlank { "–" }, style = MaterialTheme.typography.titleMedium, color = tokens.colors.textPrimary, fontWeight = FontWeight.Bold, maxLines = 1)
                    Text(tile.label, style = MaterialTheme.typography.labelSmall, color = tokens.colors.textMuted, maxLines = 1)
                    if (tile.rank != null) Text(tile.rank, style = MaterialTheme.typography.labelSmall, color = tokens.colors.accent, maxLines = 1)
                }
            }
        }
    }
}

@Composable
private fun SportsNumberTable(table: LiveTvSportsStatTable) {
    val tokens = MaterialTheme.nuvio
    val widths = remember(table) { table.columns.mapIndexed { index, column -> statWidth(column.label, table.rows.map { it.values[index] }) } }
    val hasDates = remember(table) { table.rows.any { it.startMillis != null } }
    val rowHeight = if (hasDates) 42.dp else 32.dp
    if (table.title != null) {
        Text(table.title, Modifier.padding(horizontal = 20.dp, vertical = 4.dp), style = MaterialTheme.typography.bodySmall, color = tokens.colors.textMuted)
    }
    Row(Modifier.fillMaxWidth().padding(start = 20.dp, top = 2.dp, bottom = 8.dp)) {
        Column(Modifier.width(132.dp)) {
            Box(Modifier.height(26.dp))
            table.rows.forEach { row ->
                Column(Modifier.height(rowHeight), verticalArrangement = Arrangement.Center) {
                    Text(
                        text = listOfNotNull(row.startMillis?.let(::gameDate), row.title).joinToString("  "),
                        style = MaterialTheme.typography.bodySmall,
                        color = tokens.colors.textPrimary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (row.result != null) Text(row.result, style = MaterialTheme.typography.labelSmall, color = tokens.colors.textMuted, maxLines = 1)
                }
            }
        }
        Column(Modifier.weight(1f).horizontalScroll(rememberScrollState()).padding(end = 12.dp)) {
            SportsStatCells(table.columns.map { it.label }, widths, 26.dp, tokens.colors.textMuted, FontWeight.Medium)
            table.rows.forEach { row -> SportsStatCells(row.values, widths, rowHeight, tokens.colors.textPrimary, FontWeight.Normal) }
        }
    }
}
