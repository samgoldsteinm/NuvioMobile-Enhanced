package com.nuvio.app.features.livetv

import androidx.compose.foundation.background
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Tv
import androidx.compose.material3.Icon
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.Dp
import coil3.compose.AsyncImage
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.layout
import androidx.compose.ui.unit.dp
import com.nuvio.app.core.ui.LocalNuvioListItemSpacing
import com.nuvio.app.core.ui.NuvioTokens
import com.nuvio.app.core.ui.background.appGlassSegment
import com.nuvio.app.core.ui.nuvio

internal val LiveTvTileColor = Color.White.copy(alpha = 0.09f)

/** Shows black and white logos alike. */
private val LiveTvCoverPlate = Color(0xFF8C8C8C)

/** The logo of a channel, else the picture its add-on has of it, else an icon. */
@Composable
internal fun LiveTvChannelPicture(channel: LiveTvChannel, padding: Dp, iconSize: Dp, iconTint: Color) {
    val pictures = remember(channel.logoUrl, channel.addon) {
        listOfNotNull(channel.logoUrl, channel.addon?.poster).filter(String::isNotBlank).distinct()
    }
    var at by remember(pictures) { mutableIntStateOf(0) }
    val picture = pictures.getOrNull(at)
    if (picture == null) {
        Icon(
            imageVector = Icons.Rounded.Tv,
            contentDescription = null,
            tint = iconTint,
            modifier = Modifier.size(iconSize),
        )
        return
    }
    AsyncImage(
        model = picture,
        contentDescription = channel.shownName,
        modifier = Modifier
            .fillMaxSize()
            .then(if (isFoundCover(picture)) Modifier.background(LiveTvCoverPlate) else Modifier)
            .padding(padding),
        contentScale = ContentScale.Fit,
        onError = { if (pictures.getOrNull(at) == picture) at++ },
    )
}

@Composable
internal fun Modifier.liveTvCardSegment(isFirst: Boolean = true, isLast: Boolean = true): Modifier {
    val tokens = MaterialTheme.nuvio
    val gap = LocalNuvioListItemSpacing.current ?: tokens.spacing.listGap
    val radius = NuvioTokens.Radius.card
    val shape = RoundedCornerShape(
        topStart = if (isFirst) radius else 0.dp,
        topEnd = if (isFirst) radius else 0.dp,
        bottomStart = if (isLast) radius else 0.dp,
        bottomEnd = if (isLast) radius else 0.dp,
    )
    val joined = if (isFirst) {
        this
    } else {
        this.layout { measurable, constraints ->
            val placeable = measurable.measure(constraints)
            val overlap = gap.roundToPx().coerceAtMost(placeable.height)
            layout(placeable.width, placeable.height - overlap) { placeable.place(0, -overlap) }
        }
    }
    return joined
        .appGlassSegment(isFirst = isFirst, isLast = isLast, radius = radius)
        .clip(shape)
        .background(tokens.colors.surface)
}

internal class LiveTvChannelLabel(val name: String, val tags: List<String>)

private val trailingTag = Regex("\\s*(?:\\((\\d{3,4}[pi])\\)|\\[([^\\[\\]]+)\\])\\s*$", RegexOption.IGNORE_CASE)

internal fun liveTvChannelLabel(channelName: String): LiveTvChannelLabel {
    var name = channelName.trim()
    val tags = mutableListOf<String>()
    while (true) {
        val match = trailingTag.find(name) ?: break
        val rest = name.substring(0, match.range.first).trim()
        if (rest.isEmpty()) break
        tags.add(0, match.groupValues[1].ifEmpty { match.groupValues[2] }.trim())
        name = rest
    }
    return LiveTvChannelLabel(name, tags)
}
