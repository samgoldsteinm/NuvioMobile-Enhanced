package com.nuvio.app.features.livetv

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Tv
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.unit.times
import coil3.compose.AsyncImage
import com.nuvio.app.core.format.formatLocalTime
import com.nuvio.app.core.ui.nuvio
import nuvio.composeapp.generated.resources.Res
import nuvio.composeapp.generated.resources.live_tv_guide_no_listings
import org.jetbrains.compose.resources.stringResource

internal const val LIVE_TV_GUIDE_SLOT_MILLIS = 30L * 60L * 1000L
internal const val LIVE_TV_GUIDE_WINDOW_MILLIS = 12L * 60L * 60L * 1000L
private val LiveTvGuideBlockGap = 3.dp
private val LiveTvGuideWideFrom = 700.dp

/**
 * How big the guide is drawn: what the user chose, on a phone or on a wide screen. A name gets two full
 * lines, also with the larger text of the phone's own settings ([fontScale]).
 */
internal data class LiveTvGuideMetrics(val scale: Float, val isWide: Boolean, val fontScale: Float) {
    val dpPerMinute: Dp get() = (if (isWide) 6.dp else 4.5.dp) * scale

    /** On a phone the programs need the rest of the screen. */
    val channelColumnWidth: Dp get() = if (isWide) 250.dp * scale else 116.dp * minOf(scale, 1.2f)
    val logoWidth: Dp get() = (if (isWide) 76.dp else 60.dp) * scale
    val logoHeight: Dp get() = (if (isWide) 48.dp else 36.dp) * scale
    val nameSize: TextUnit get() = (if (isWide) 16.sp else 12.sp) * minOf(scale, if (isWide) 2f else 1.25f)
    val nameLine: TextUnit get() = nameSize * 1.2f
    val titleSize: TextUnit get() = (if (isWide) 17.sp else 15.sp) * scale
    val timeSize: TextUnit get() = (if (isWide) 14.sp else 12.sp) * scale
    private val nameHeight: Dp get() = (nameLine.value * fontScale * 2).dp
    val rowHeight: Dp get() = if (isWide) maxOf(logoHeight, nameHeight) + 20.dp * scale else logoHeight + nameHeight + 16.dp

    fun width(millis: Long): Dp = dpPerMinute * (millis / 60_000f)

    val timelineWidth: Dp get() = width(LIVE_TV_GUIDE_WINDOW_MILLIS)
}

@Composable
internal fun rememberLiveTvGuideMetrics(size: LiveTvGuideSize, screenWidth: Dp): LiveTvGuideMetrics {
    val fontScale = LocalDensity.current.fontScale
    return remember(size, screenWidth >= LiveTvGuideWideFrom, fontScale) {
        LiveTvGuideMetrics(size.scale, screenWidth >= LiveTvGuideWideFrom, fontScale)
    }
}

internal fun liveTvGuideWindowStart(nowMillis: Long): Long =
    (nowMillis / LIVE_TV_GUIDE_SLOT_MILLIS) * LIVE_TV_GUIDE_SLOT_MILLIS - LIVE_TV_GUIDE_SLOT_MILLIS

internal fun liveTvGuideHasPrograms(programs: List<LiveTvEpgProgram>?, windowStart: Long): Boolean {
    val windowEnd = windowStart + LIVE_TV_GUIDE_WINDOW_MILLIS
    return programs?.any { it.endMillis > windowStart && it.startMillis < windowEnd } == true
}

/** Favorites first, then the channels with listings. The others follow, so every channel can be found here. */
internal fun liveTvGuideChannels(
    channels: List<LiveTvChannel>,
    epgPrograms: Map<String, List<LiveTvEpgProgram>>,
    windowStart: Long,
    favoriteChannelIds: Set<String>,
): List<LiveTvChannel> {
    if (epgPrograms.isEmpty()) return emptyList()
    val (listed, unlisted) = channels.partition { liveTvGuideHasPrograms(epgPrograms[it.id], windowStart) }
    return (listed + unlisted).sortedByDescending { it.id in favoriteChannelIds }
}

@Composable
internal fun LiveTvGuideTimeRuler(
    metrics: LiveTvGuideMetrics,
    scrollState: ScrollState,
    windowStart: Long,
    nowMillis: Long,
) {
    val tokens = MaterialTheme.nuvio
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(28.dp * metrics.scale.coerceAtLeast(1f)),
    ) {
        Box(modifier = Modifier.width(metrics.channelColumnWidth))
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxHeight()
                .horizontalScroll(scrollState),
        ) {
            Box(
                modifier = Modifier
                    .width(metrics.timelineWidth)
                    .fillMaxHeight(),
            ) {
                val slots = (LIVE_TV_GUIDE_WINDOW_MILLIS / LIVE_TV_GUIDE_SLOT_MILLIS).toInt()
                repeat(slots) { index ->
                    val slotStart = windowStart + index * LIVE_TV_GUIDE_SLOT_MILLIS
                    Text(
                        text = formatLocalTime(slotStart),
                        style = MaterialTheme.typography.labelMedium.copy(fontSize = metrics.timeSize, lineHeight = metrics.timeSize * 1.3f),
                        color = tokens.colors.textMuted,
                        modifier = Modifier
                            .offset(x = metrics.width(slotStart - windowStart))
                            .align(Alignment.CenterStart)
                            .padding(start = 4.dp),
                    )
                }
                LiveTvGuideNowLine(metrics = metrics, windowStart = windowStart, nowMillis = nowMillis)
            }
        }
    }
}

@Composable
private fun LiveTvGuideNowLine(metrics: LiveTvGuideMetrics, windowStart: Long, nowMillis: Long) {
    if (nowMillis < windowStart || nowMillis > windowStart + LIVE_TV_GUIDE_WINDOW_MILLIS) return
    Box(
        modifier = Modifier
            .offset(x = metrics.width(nowMillis - windowStart))
            .width(2.dp)
            .fillMaxHeight()
            .background(MaterialTheme.nuvio.colors.accent),
    )
}

internal fun LazyListScope.liveTvGuideRows(
    metrics: LiveTvGuideMetrics,
    channels: List<LiveTvChannel>,
    epgPrograms: Map<String, List<LiveTvEpgProgram>>,
    scrollState: ScrollState,
    windowStart: Long,
    nowMillis: Long,
    onChannelClick: (LiveTvChannel) -> Unit,
    onProgramClick: (LiveTvChannel, LiveTvEpgProgram) -> Unit,
) {
    itemsIndexed(channels, key = { _, channel -> "guide:${channel.id}" }) { index, channel ->
        LiveTvGuideRow(
            metrics = metrics,
            channel = channel,
            programs = epgPrograms[channel.id].orEmpty(),
            scrollState = scrollState,
            windowStart = windowStart,
            nowMillis = nowMillis,
            modifier = Modifier.liveTvCardSegment(isFirst = index == 0, isLast = index == channels.lastIndex),
            onChannelClick = { onChannelClick(channel) },
            onProgramClick = { program -> onProgramClick(channel, program) },
        )
    }
}

@Composable
private fun LiveTvGuideRow(
    metrics: LiveTvGuideMetrics,
    channel: LiveTvChannel,
    programs: List<LiveTvEpgProgram>,
    scrollState: ScrollState,
    windowStart: Long,
    nowMillis: Long,
    modifier: Modifier,
    onChannelClick: () -> Unit,
    onProgramClick: (LiveTvEpgProgram) -> Unit,
) {
    val tokens = MaterialTheme.nuvio
    val windowEnd = windowStart + LIVE_TV_GUIDE_WINDOW_MILLIS
    Row(
        modifier = modifier
            .fillMaxWidth()
            .height(metrics.rowHeight)
            .padding(vertical = 3.dp),
    ) {
        val channelModifier = Modifier
            .width(metrics.channelColumnWidth)
            .fillMaxHeight()
            .clip(RoundedCornerShape(10.dp))
            .clickable(onClick = onChannelClick)
            .padding(end = 6.dp)
        if (metrics.isWide) {
            Row(
                modifier = channelModifier,
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                LiveTvGuideLogo(channel, metrics)
                LiveTvGuideChannelName(channel, metrics, Modifier.weight(1f))
            }
        } else {
            Column(
                modifier = channelModifier,
                verticalArrangement = Arrangement.Center,
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                LiveTvGuideLogo(channel, metrics)
                LiveTvGuideChannelName(channel, metrics, Modifier.padding(top = 3.dp))
            }
        }
        if (!liveTvGuideHasPrograms(programs, windowStart)) {
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .clip(RoundedCornerShape(10.dp))
                    .background(LiveTvTileColor)
                    .clickable(onClick = onChannelClick)
                    .padding(horizontal = 8.dp),
                contentAlignment = Alignment.CenterStart,
            ) {
                Text(
                    text = stringResource(Res.string.live_tv_guide_no_listings),
                    style = MaterialTheme.typography.labelLarge.copy(fontSize = metrics.titleSize, lineHeight = metrics.titleSize * 1.25f),
                    color = tokens.colors.textMuted,
                    maxLines = 1,
                )
            }
            return@Row
        }
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxHeight()
                .horizontalScroll(scrollState),
        ) {
            Box(
                modifier = Modifier
                    .width(metrics.timelineWidth)
                    .fillMaxHeight(),
            ) {
                programs.forEach { program ->
                    val start = maxOf(program.startMillis, windowStart)
                    val end = minOf(program.endMillis, windowEnd)
                    if (end <= start) return@forEach
                    val width = metrics.width(end - start) - LiveTvGuideBlockGap
                    if (width <= 0.dp) return@forEach
                    val airing = program.isAiringAt(nowMillis)
                    val past = program.endMillis <= nowMillis
                    Column(
                        modifier = Modifier
                            .offset(x = metrics.width(start - windowStart))
                            .width(width)
                            .fillMaxHeight()
                            .clip(RoundedCornerShape(10.dp))
                            .background(if (airing) tokens.colors.overlaySelected else LiveTvTileColor)
                            .clickable { onProgramClick(program) }
                            .padding(horizontal = 8.dp, vertical = 6.dp),
                        verticalArrangement = Arrangement.Center,
                    ) {
                        Text(
                            text = program.title,
                            style = MaterialTheme.typography.labelLarge.copy(fontSize = metrics.titleSize, lineHeight = metrics.titleSize * 1.25f),
                            color = when {
                                airing -> tokens.colors.accent
                                past -> tokens.colors.textMuted
                                else -> tokens.colors.textPrimary
                            },
                            fontWeight = if (airing) FontWeight.SemiBold else FontWeight.Medium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = liveTvEpgTimeRange(program),
                            style = MaterialTheme.typography.labelSmall.copy(fontSize = metrics.timeSize, lineHeight = metrics.timeSize * 1.3f),
                            color = tokens.colors.textMuted.copy(alpha = if (past) 0.6f else 1f),
                            maxLines = 1,
                            overflow = TextOverflow.Clip,
                        )
                    }
                }
                LiveTvGuideNowLine(metrics = metrics, windowStart = windowStart, nowMillis = nowMillis)
            }
        }
    }
}

@Composable
private fun LiveTvGuideLogo(channel: LiveTvChannel, metrics: LiveTvGuideMetrics) {
    Box(
        modifier = Modifier
            .size(width = metrics.logoWidth, height = metrics.logoHeight)
            .clip(RoundedCornerShape(8.dp))
            .background(LiveTvTileColor),
        contentAlignment = Alignment.Center,
    ) {
        LiveTvChannelPicture(channel, padding = 3.dp, iconSize = 18.dp * metrics.scale, iconTint = MaterialTheme.nuvio.colors.textMuted)
    }
}

@Composable
private fun LiveTvGuideChannelName(channel: LiveTvChannel, metrics: LiveTvGuideMetrics, modifier: Modifier) {
    Text(
        text = channel.label.name,
        style = MaterialTheme.typography.labelSmall.copy(fontSize = metrics.nameSize, lineHeight = metrics.nameLine),
        color = MaterialTheme.nuvio.colors.textSecondary,
        textAlign = if (metrics.isWide) TextAlign.Start else TextAlign.Center,
        maxLines = 2,
        overflow = TextOverflow.Ellipsis,
        modifier = modifier,
    )
}
