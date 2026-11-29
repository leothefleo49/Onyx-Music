package com.lastwave.app.ui.stats

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CleaningServices
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.lastwave.app.data.scrobble.DedupPlan
import com.lastwave.app.data.scrobble.DedupScope
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Interactive duplicate cleanup dialog with scope selector and non-destructive live preview.
 * Guarantees legitimate consecutive/back-to-back replays are never removed.
 */
@Composable
fun SafeDuplicateCleanupDialog(
    totalLocalPlays: Int,
    onLoadPreview: suspend (DedupScope) -> DedupPlan,
    onConfirmClean: (DedupScope) -> Unit,
    onDismiss: () -> Unit,
) {
    var selectedScope by remember { mutableStateOf(DedupScope.ALL_SAFE_OVERLAPS) }
    var isScanning by remember { mutableStateOf(true) }
    var plan by remember { mutableStateOf<DedupPlan?>(null) }

    LaunchedEffect(selectedScope) {
        isScanning = true
        plan = runCatching { onLoadPreview(selectedScope) }.getOrNull()
        isScanning = false
    }

    val timeFmt = remember { SimpleDateFormat("MMM d, h:mm:ss a", Locale.getDefault()) }
    val dateFmt = remember { SimpleDateFormat("MMM d, yyyy", Locale.getDefault()) }

    AlertDialog(
        onDismissRequest = onDismiss,
        icon = { Icon(Icons.Filled.CleaningServices, contentDescription = null) },
        title = { Text("Clean Up Duplicate Plays") },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 460.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    text = "Back-to-back replays of the same song are always preserved. Choose how to scan:",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                DedupScope.entries.forEach { scope ->
                    val isSelected = scope == selectedScope
                    Surface(
                        shape = RoundedCornerShape(14.dp),
                        color = if (isSelected) {
                            MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f)
                        } else {
                            MaterialTheme.colorScheme.surfaceContainerHighest.copy(alpha = 0.55f)
                        },
                        border = if (isSelected) {
                            BorderStroke(1.dp, MaterialTheme.colorScheme.primary)
                        } else null,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { selectedScope = scope },
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.Top,
                        ) {
                            RadioButton(
                                selected = isSelected,
                                onClick = { selectedScope = scope },
                            )
                            Spacer(Modifier.width(4.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = scope.title,
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = FontWeight.SemiBold,
                                )
                                Text(
                                    text = scope.subtitle,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }

                // Live Preview Card
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = MaterialTheme.colorScheme.surfaceContainer,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(
                        modifier = Modifier.padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        if (isScanning) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                CircularProgressIndicator(strokeWidth = 2.dp, modifier = Modifier.size(16.dp))
                                Text("Scanning $totalLocalPlays plays…", style = MaterialTheme.typography.bodySmall)
                            }
                        } else {
                            val currentPlan = plan
                            val dupes = currentPlan?.duplicateCount ?: 0
                            val kept = (totalLocalPlays - dupes).coerceAtLeast(0)
                            Text(
                                text = if (dupes > 0) {
                                    "Preview: $dupes duplicate(s) will be removed ($kept genuine plays kept)"
                                } else {
                                    "No duplicates found for this scope — your history is clean!"
                                },
                                style = MaterialTheme.typography.bodySmall,
                                fontWeight = FontWeight.Bold,
                                color = if (dupes > 0) {
                                    MaterialTheme.colorScheme.primary
                                } else {
                                    MaterialTheme.colorScheme.onSurface
                                },
                            )
                            if (selectedScope == DedupScope.ONYX_ERA_ONLY) {
                                val cutoff = currentPlan?.onyxEraStartMs
                                Text(
                                    text = if (cutoff != null) {
                                        "Protecting all history before ${dateFmt.format(Date(cutoff))}"
                                    } else {
                                        "No Onyx Music plays recorded yet — nothing before Onyx will be touched."
                                    },
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            if (currentPlan != null && currentPlan.pairBreakdown.isNotEmpty()) {
                                currentPlan.pairBreakdown.entries.take(4).forEach { (pair, count) ->
                                    Text(
                                        text = "• $pair: $count duplicate(s)",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                            if (currentPlan != null && currentPlan.matches.isNotEmpty()) {
                                Text(
                                    text = "Sample matches:",
                                    style = MaterialTheme.typography.labelSmall,
                                    fontWeight = FontWeight.SemiBold,
                                )
                                currentPlan.matches.take(5).forEach { m ->
                                    val keepTs = timeFmt.format(Date(m.keep.scrobbledAtMs))
                                    Text(
                                        text = "“${m.keep.title}” — ${m.keep.artist} ($keepTs · ${m.reason})",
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
        },
        confirmButton = {
            val dupes = plan?.duplicateCount ?: 0
            Button(
                onClick = { onConfirmClean(selectedScope) },
                enabled = !isScanning && dupes > 0,
            ) {
                Text(if (dupes > 0) "Clean Up $dupes" else "Nothing to Clean")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Cancel")
            }
        },
    )
}

/**
 * Guarded Danger Zone dialog to completely reset local listening history (scrobble_events
 * + song_play_stats + sync cursors) with optional immediate Last.fm All-Time rebuild.
 * Preserves accounts, playlists, liked songs, downloads, settings, and auto-edit rules.
 */
@Composable
fun DangerResetHistoryDialog(
    totalLocalPlays: Int,
    hasLastFmConnected: Boolean,
    onConfirmReset: (resyncLastFmAfter: Boolean) -> Unit,
    onDismiss: () -> Unit,
) {
    var confirmText by remember { mutableStateOf("") }
    var resyncLastFm by remember { mutableStateOf(hasLastFmConnected) }
    val isConfirmed = confirmText.trim().equals("RESET", ignoreCase = true)

    AlertDialog(
        onDismissRequest = onDismiss,
        icon = {
            Icon(
                imageVector = Icons.Filled.Warning,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.error,
            )
        },
        title = {
            Text(
                text = "Reset All Listening History?",
                color = MaterialTheme.colorScheme.error,
                fontWeight = FontWeight.Bold,
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    text = "This permanently erases all $totalLocalPlays locally stored listening history plays & play counts in Onyx so you can rebuild clean totals from scratch.",
                    style = MaterialTheme.typography.bodySmall,
                )
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerHighest,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(
                        modifier = Modifier.padding(10.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Text(
                            text = "Kept 100% safe:",
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.Bold,
                        )
                        Text(
                            text = "• Connected Last.fm, Spotify & YouTube Music accounts\n• Playlists, Liked Songs & Downloaded audio\n• All settings, themes & auto-edit rules",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                if (hasLastFmConnected) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { resyncLastFm = !resyncLastFm },
                    ) {
                        Checkbox(checked = resyncLastFm, onCheckedChange = { resyncLastFm = it })
                        Text(
                            text = "Immediately re-sync full ALL-TIME Last.fm history right after reset (then import Spotify & YouTube/YT Music Takeout on top)",
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
                OutlinedTextField(
                    value = confirmText,
                    onValueChange = { confirmText = it },
                    label = { Text("Type RESET to confirm") },
                    placeholder = { Text("RESET") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = {
            Button(
                onClick = { onConfirmReset(resyncLastFm && hasLastFmConnected) },
                enabled = isConfirmed,
                colors = ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.error,
                    contentColor = MaterialTheme.colorScheme.onError,
                ),
            ) {
                Text(if (resyncLastFm && hasLastFmConnected) "Reset & Re-Sync Last.fm" else "Erase All History")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Cancel")
            }
        },
    )
}
