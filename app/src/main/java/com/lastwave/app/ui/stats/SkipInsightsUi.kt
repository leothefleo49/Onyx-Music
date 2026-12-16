package com.lastwave.app.ui.stats

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import com.lastwave.app.data.repository.OverallSkipInsights
import com.lastwave.app.data.repository.PlaylistSkipInsights
import com.lastwave.app.data.repository.SkippedTrackInsight

@Composable
private fun SkipSummaryPill(value: String, label: String, modifier: Modifier = Modifier) {
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHighest,
        modifier = modifier,
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(
                text = value,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Black,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
internal fun SkippedSongRow(
    insight: SkippedTrackInsight,
    rank: Int? = null,
    onClick: (() -> Unit)? = null,
    trailing: (@Composable () -> Unit)? = null,
) {
    Surface(
        onClick = { onClick?.invoke() },
        enabled = onClick != null,
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHighest,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 10.dp, vertical = 9.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (rank != null) {
                    Box(
                        modifier = Modifier
                            .size(24.dp)
                            .clip(CircleShape)
                            .background(MaterialTheme.colorScheme.primaryContainer),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = rank.toString(),
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.Black,
                            color = MaterialTheme.colorScheme.onPrimaryContainer,
                        )
                    }
                    Spacer(Modifier.width(8.dp))
                }
                if (!insight.artworkUrl.isNullOrBlank()) {
                    AsyncImage(
                        model = insight.artworkUrl,
                        contentDescription = null,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier
                            .size(42.dp)
                            .clip(RoundedCornerShape(9.dp))
                            .background(MaterialTheme.colorScheme.surfaceVariant),
                    )
                    Spacer(Modifier.width(10.dp))
                }
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = insight.title,
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = "${insight.artist} \u00b7 ${insight.verdict}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Spacer(Modifier.width(8.dp))
                Column(horizontalAlignment = Alignment.End) {
                    Text(
                        text = if (insight.skipCount == 1) "1 skip" else "${insight.skipCount} skips",
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.Bold,
                        color = if (insight.skipRatePercent >= 50) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.tertiary,
                    )
                    Text(
                        text = "${insight.skipRatePercent}% skipped",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                trailing?.let {
                    Spacer(Modifier.width(4.dp))
                    it()
                }
            }
            Spacer(Modifier.height(6.dp))
            LinearProgressIndicator(
                progress = { (insight.skipRatePercent.coerceIn(0, 100) / 100f) },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(4.dp)
                    .clip(RoundedCornerShape(2.dp)),
                color = if (insight.skipRatePercent >= 50) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.tertiary,
                trackColor = MaterialTheme.colorScheme.surfaceVariant,
            )
            Spacer(Modifier.height(4.dp))
            Text(
                text = "Finished ${insight.playCount}\u00d7 \u00b7 heard ${insight.listenedMinutes} min",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/**
 * Stats-hub card: overall most-skipped songs with a sort switch between raw
 * skip count and skip rate, plus lifetime summary pills.
 */
@Composable
fun SkipInsightsCard(
    data: OverallSkipInsights,
    onTrackClick: (SkippedTrackInsight) -> Unit = {},
) {
    var sortMode by remember { mutableIntStateOf(0) }
    val visible = remember(data.skippedSongs, sortMode) {
        val base = data.skippedSongs.filter { it.skipCount > 0 }
        val sorted = if (sortMode == 1) {
            base.sortedWith(
                compareByDescending<SkippedTrackInsight> { it.skipRatePercent }
                    .thenByDescending { it.skipCount },
            )
        } else {
            base
        }
        sorted.take(12)
    }
    Surface(
        shape = RoundedCornerShape(24.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    imageVector = Icons.Filled.SkipNext,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(22.dp),
                )
                Spacer(Modifier.width(8.dp))
                Column {
                    Text(
                        text = "Most skipped songs",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                    )
                    Text(
                        text = "Songs you skip early most often \u2014 candidates to remove from your playlists.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            if (data.totalSkips == 0) {
                Text(
                    text = "No skipped songs recorded yet. Skip a song before it finishes and it will show up here.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    SkipSummaryPill(data.totalSkips.toString(), "total skips", Modifier.weight(1f))
                    SkipSummaryPill(data.tracksWithSkips.toString(), "songs skipped", Modifier.weight(1f))
                    SkipSummaryPill("${data.overallSkipRatePercent}%", "skip rate", Modifier.weight(1f))
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(
                        selected = sortMode == 0,
                        onClick = { sortMode = 0 },
                        label = { Text("Most skipped") },
                    )
                    FilterChip(
                        selected = sortMode == 1,
                        onClick = { sortMode = 1 },
                        label = { Text("Highest skip %") },
                    )
                }
                visible.forEachIndexed { index, insight ->
                    SkippedSongRow(
                        insight = insight,
                        rank = index + 1,
                        onClick = { onTrackClick(insight) },
                    )
                }
                if (data.skippedSongs.size > visible.size) {
                    Text(
                        text = "+${data.skippedSongs.size - visible.size} more skipped songs",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

/** Stats-hub card ranking saved/local/YT playlists by how much you skip inside them. */
@Composable
fun PlaylistSkipRatesCard(data: OverallSkipInsights) {
    val rows = remember(data.playlistInsights) { data.playlistInsights.take(8) }
    if (rows.isEmpty()) return
    Surface(
        shape = RoundedCornerShape(24.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                text = "Playlists with the most skips",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
            )
            Text(
                text = "See which playlists hold the songs you skip most; open a playlist and choose Skip insights to remove them.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            rows.forEach { pl ->
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerHighest,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = pl.playlistTitle,
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.Bold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                            Spacer(Modifier.width(8.dp))
                            Text(
                                text = "${pl.totalSkips} skips \u00b7 ${pl.skipRatePercent}%",
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.tertiary,
                            )
                        }
                        Text(
                            text = "${pl.skippedTrackCount} of ${pl.trackCount} songs skipped before finishing",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        if (pl.mostSkipped.isNotEmpty()) {
                            Spacer(Modifier.height(3.dp))
                            Text(
                                text = "Top skipped: " + pl.mostSkipped.take(3).joinToString(", ") {
                                    "${it.title} (${it.skipCount}\u00d7)"
                                },
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }
        }
    }
}

/**
 * Body for the per-playlist "Skip insights" sheet. Removing a row calls
 * [onRemoveTrack] with that track's original index inside the playlist.
 */
@Composable
fun PlaylistSkipInsightsContent(
    title: String,
    insights: PlaylistSkipInsights?,
    onRemoveTrack: ((SkippedTrackInsight) -> Unit)? = null,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 20.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(
                imageVector = Icons.Filled.SkipNext,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(22.dp),
            )
            Spacer(Modifier.width(8.dp))
            Column {
                Text(
                    text = "Skip insights",
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold,
                )
                Text(
                    text = title,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        if (insights == null) {
            Text(
                text = "Calculating skip stats\u2026",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            return@Column
        }
        if (insights.mostSkipped.isEmpty()) {
            Text(
                text = if (insights.matchedTrackCount == 0) {
                    "No listening history yet for the songs in this playlist. Play some tracks, then come back to see which ones you skip most."
                } else {
                    "None of the songs in this playlist have been skipped yet. Songs you skip before 85% completion will appear here."
                },
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            return@Column
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            SkipSummaryPill(insights.totalSkips.toString(), "skips", Modifier.weight(1f))
            SkipSummaryPill("${insights.skipRatePercent}%", "skip rate", Modifier.weight(1f))
            SkipSummaryPill(insights.skippedTrackCount.toString(), "songs skipped", Modifier.weight(1f))
        }
        Text(
            text = if (onRemoveTrack != null) {
                "Tap Remove on any song you'd rather not keep in this playlist."
            } else {
                "Songs you skip early most often in this playlist."
            },
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        insights.mostSkipped.forEach { insight ->
            SkippedSongRow(
                insight = insight,
                trailing = if (onRemoveTrack != null) {
                    {
                        TextButton(onClick = { onRemoveTrack(insight) }) {
                            Text("Remove", color = MaterialTheme.colorScheme.error)
                        }
                    }
                } else null,
            )
        }
        Spacer(Modifier.height(12.dp))
    }
}
