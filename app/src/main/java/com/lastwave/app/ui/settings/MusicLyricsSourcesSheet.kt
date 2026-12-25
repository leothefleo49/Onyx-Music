package com.lastwave.app.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.lastwave.app.data.local.AutoSourcePriority
import com.lastwave.app.data.local.LyricsProvider
import com.lastwave.app.data.local.MiscSettings

/**
 * General "Music & lyrics sources" preferences: which audio source Onyx prefers, how
 * lossless/provider modules rank, and which lyrics provider is tried first — all in one
 * place instead of hiding source priority inside the Pro audio panel or the lyrics sheet.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun MusicLyricsSourcesSheet(
    misc: MiscSettings,
    onSetSourcePriority: (AutoSourcePriority) -> Unit,
    onSetPreferLossless: (Boolean) -> Unit,
    onSetPreferModules: (Boolean) -> Unit,
    onSetLyricsProvider: (LyricsProvider) -> Unit,
    onSetWordByWord: (Boolean) -> Unit,
    onOpenOverrides: () -> Unit,
    onDismiss: () -> Unit,
) {
    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp)
                .padding(bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                text = "Music & lyrics sources",
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Black,
            )
            Text(
                text = "General preferences for every song. Playlist or song overrides (see the button at the bottom) still win while that playlist / song plays.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            Text(
                text = "MUSIC SOURCE",
                style = MaterialTheme.typography.labelSmall,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.padding(top = 6.dp),
            )
            Text(
                text = "Where Onyx pulls audio from, in priority order",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            AutoSourcePriority.entries.forEach { priority ->
                SourceOptionCard(
                    selected = misc.autoSourcePriority == priority,
                    title = priority.title,
                    subtitle = priority.subtitle,
                    onClick = { onSetSourcePriority(priority) },
                )
            }
            SourceToggleRow(
                title = "Prefer lossless / Hi-Res when available",
                subtitle = "Use studio FLAC from the Lossless addon & provider modules when a confident match exists; otherwise YouTube Music",
                checked = misc.preferLosslessStreaming,
                onCheckedChange = onSetPreferLossless,
            )
            SourceToggleRow(
                title = "Also ask installed provider modules",
                subtitle = "Query provider modules in parallel with the addon; a module hit plays instantly on a miss",
                checked = misc.preferProviderModules,
                onCheckedChange = onSetPreferModules,
            )

            Text(
                text = "LYRICS SOURCE",
                style = MaterialTheme.typography.labelSmall,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.padding(top = 10.dp),
            )
            Text(
                text = "Preferred lyrics provider \u2014 tried first, with automatic fallback to the others when it has no match",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            LyricsProvider.entries.forEach { provider ->
                SourceOptionCard(
                    selected = misc.lyricsProvider == provider,
                    title = provider.title,
                    subtitle = provider.subtitle,
                    onClick = { onSetLyricsProvider(provider) },
                )
            }
            SourceToggleRow(
                title = "Word-by-word lyrics when available",
                subtitle = "Use syllable-timed lyrics instead of plain line-synced lyrics",
                checked = misc.wordByWordLyrics,
                onCheckedChange = onSetWordByWord,
            )

            OutlinedButton(
                onClick = onOpenOverrides,
                modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
            ) {
                Text("Per-playlist & per-song overrides")
            }
        }
    }
}

@Composable
private fun SourceOptionCard(
    selected: Boolean,
    title: String,
    subtitle: String,
    onClick: () -> Unit,
) {
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(16.dp),
        color = if (selected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainerHigh,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp)) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Bold,
                color = if (selected) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurface,
            )
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = if (selected) {
                    MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.8f)
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                },
            )
        }
    }
}

@Composable
private fun SourceToggleRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Column(Modifier.weight(1f)) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Switch(checked = checked, onCheckedChange = onCheckedChange)
        }
    }
}
