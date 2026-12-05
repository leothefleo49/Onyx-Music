package com.lastwave.app.ui.playlist

import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AutoFixHigh
import androidx.compose.material.icons.filled.Backup
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Restore
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.Undo
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.lastwave.app.data.playlist.FullServicesSnapshotBackup
import com.lastwave.app.data.playlist.PlaylistDiagnosticReport
import com.lastwave.app.data.playlist.QuickFixPlan
import com.lastwave.app.ui.common.ExpressiveHeader

data class PlaylistDiagnosticUiState(
    val isVisible: Boolean = false,
    val isBusy: Boolean = false,
    val progressMessage: String = "",
    val report: PlaylistDiagnosticReport? = null,
    val quickFixPlan: QuickFixPlan? = null,
    val pendingBackup: FullServicesSnapshotBackup? = null,
    val pendingImportBackup: FullServicesSnapshotBackup? = null,
    val hasUndoAvailable: Boolean = false,
    val lastUndoSummary: String? = null,
    val statusMessage: String? = null,
    val errorMessage: String? = null,
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun PlaylistDiagnosticSheet(
    state: PlaylistDiagnosticUiState,
    onDismiss: () -> Unit,
    onScanAll: () -> Unit,
    onShareDiagnostic: () -> Unit,
    onSaveDiagnosticToUri: (Uri) -> Unit,
    onCreateAndSaveBackupToUri: (Uri) -> Unit,
    onCreateAndShareBackup: () -> Unit,
    onPickImportBackupUri: (Uri) -> Unit,
    onConfirmImportBackup: (restoreRemoteServices: Boolean) -> Unit,
    onDismissImportConfirm: () -> Unit,
    onApplyQuickFix: (includeRemoteTrackSync: Boolean, selectedActionIndices: Set<Int>) -> Unit,
    onUndoQuickFix: () -> Unit,
    onCancelWork: () -> Unit,
) {
    if (!state.isVisible) return

    var includeRemoteSync by remember { mutableStateOf(true) }
    var restoreRemoteOnImport by remember { mutableStateOf(true) }
    var showQuickFixConfirm by remember { mutableStateOf(false) }
    val planActionsSize = state.quickFixPlan?.actions?.size ?: 0
    var selectedActions by remember(state.quickFixPlan) {
        mutableStateOf((0 until planActionsSize).toSet())
    }

    val saveDiagnosticLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/json"),
    ) { uri ->
        if (uri != null) onSaveDiagnosticToUri(uri)
    }

    val saveBackupLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/json"),
    ) { uri ->
        if (uri != null) onCreateAndSaveBackupToUri(uri)
    }

    val openBackupLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri != null) onPickImportBackupUri(uri)
    }

    BackHandler(enabled = state.isVisible) {
        // Back always works now: cancel any running task and leave instead of
        // trapping the user inside a full-screen popup.
        onCancelWork()
        onDismiss()
    }
    Surface(
        modifier = Modifier.fillMaxSize(),
        color = MaterialTheme.colorScheme.background,
    ) {
        Column(modifier = Modifier.fillMaxSize()) {
            ExpressiveHeader(
                title = "Playlist Sync Diagnostics",
                subtitle = "Scan, back up and auto-fix playlists",
                onBack = {
                    onCancelWork()
                    onDismiss()
                },
            )
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 20.dp)
                    .padding(
                        bottom = 32.dp +
                            com.lastwave.app.ui.player.LocalMiniPlayerScrollClearance.current +
                            com.lastwave.app.ui.common.safeDrawingBottomPadding(),
                    ),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
            Text(
                text = "The scan checks Onyx, Spotify and YouTube Music, then repairs duplicate/merged copies, generic names and stale ordering automatically. A full Undo checkpoint is saved first.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            state.quickFixPlan?.takeIf { it.actions.isNotEmpty() }?.let { plan ->
                Button(
                    onClick = { showQuickFixConfirm = true },
                    enabled = !state.isBusy,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Icon(Icons.Filled.AutoFixHigh, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text("Apply Smart Auto Fix (${plan.actions.size} repairs)")
                }
            }

            // Persistent Undo card (survives app restarts!)
            if (state.hasUndoAvailable) {
                Surface(
                    shape = RoundedCornerShape(18.dp),
                    color = MaterialTheme.colorScheme.tertiaryContainer,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(
                        modifier = Modifier.padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(
                                Icons.Filled.History,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onTertiaryContainer,
                            )
                            Spacer(Modifier.width(8.dp))
                            Column(Modifier.weight(1f)) {
                                Text(
                                    text = "Undo Last Quick Fix Available",
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.Bold,
                                    color = MaterialTheme.colorScheme.onTertiaryContainer,
                                )
                                state.lastUndoSummary?.takeIf { it.isNotBlank() }?.let { summary ->
                                    Text(
                                        text = summary,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onTertiaryContainer.copy(alpha = 0.85f),
                                    )
                                }
                            }
                        }
                        Button(
                            onClick = onUndoQuickFix,
                            enabled = !state.isBusy,
                            colors = ButtonDefaults.buttonColors(
                                containerColor = MaterialTheme.colorScheme.tertiary,
                                contentColor = MaterialTheme.colorScheme.onTertiary,
                            ),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Icon(Icons.Filled.Undo, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(8.dp))
                            Text("Undo Quick Fix Changes")
                        }
                    }
                }
            }

            if (state.isBusy) {
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(
                        modifier = Modifier.padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                text = state.progressMessage.ifBlank { "Working…" },
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.weight(1f),
                            )
                            TextButton(onClick = onCancelWork) { Text("Cancel") }
                        }
                    }
                }
            }

            state.statusMessage?.takeIf { it.isNotBlank() }?.let { msg ->
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.7f),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        modifier = Modifier.padding(12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(
                            Icons.Filled.CheckCircle,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(18.dp),
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = msg,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onPrimaryContainer,
                        )
                    }
                }
            }

            state.errorMessage?.takeIf { it.isNotBlank() }?.let { err ->
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = MaterialTheme.colorScheme.errorContainer,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        modifier = Modifier.padding(12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(
                            Icons.Filled.Warning,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.error,
                            modifier = Modifier.size(18.dp),
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = err,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onErrorContainer,
                        )
                    }
                }
            }

            // Section 1: Live Scan & Detailed Export
            Text(
                text = "Scan & export details",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
            )
            Button(
                onClick = onScanAll,
                enabled = !state.isBusy,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Icon(Icons.Filled.Search, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text(if (state.report == null) "Scan All Connected Services & Onyx" else "Re-Scan All Services")
            }

            val report = state.report
            if (report != null) {
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(
                        modifier = Modifier.padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(
                            text = "Scan Results",
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.Bold,
                        )
                        Text(
                            text = "Onyx local: ${report.onyxLocalPlaylists.size} • Spotify: ${report.spotifyPlaylists.size} • YouTube Music: ${report.ytMusicPlaylists.size} • Device offline: ${report.localOfflinePlaylists.size}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Text(
                            text = "Duplicate / overlapping groups: ${report.duplicateGroups.size} • Anomalies flagged: ${report.anomalies.size}",
                            style = MaterialTheme.typography.bodySmall,
                            fontWeight = FontWeight.Medium,
                            color = if (report.duplicateGroups.isNotEmpty() || report.anomalies.isNotEmpty()) {
                                MaterialTheme.colorScheme.primary
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            },
                        )
                        if (report.duplicateGroups.isNotEmpty()) {
                            Spacer(Modifier.height(2.dp))
                            report.duplicateGroups.take(6).forEach { group ->
                                val summaryLine = group.members.joinToString(" · ") { m ->
                                    val svc = when (m.service) {
                                        "spotify" -> "Spotify"
                                        "youtube_music" -> "YT Music"
                                        "onyx_local" -> "Onyx"
                                        else -> m.service
                                    }
                                    "$svc (${m.trackCount})"
                                }
                                Text(
                                    text = "• ${group.canonicalTitle}: $summaryLine",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            if (report.duplicateGroups.size > 6) {
                                Text(
                                    text = "…and ${report.duplicateGroups.size - 6} more group(s)",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                        Spacer(Modifier.height(4.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            FilledTonalButton(
                                onClick = { saveDiagnosticLauncher.launch("onyx-playlist-diagnostic.json") },
                                enabled = !state.isBusy,
                                modifier = Modifier.weight(1f),
                            ) {
                                Icon(Icons.Filled.Download, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(Modifier.width(6.dp))
                                Text("Save JSON", maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                            OutlinedButton(
                                onClick = onShareDiagnostic,
                                enabled = !state.isBusy,
                                modifier = Modifier.weight(1f),
                            ) {
                                Icon(Icons.Filled.Share, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(Modifier.width(6.dp))
                                Text("Share JSON", maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                        }
                    }
                }
            }

            HorizontalDivider()

            // Section 2: Exact Pre-Change Full Backup & Restore
            Text(
                text = "Full backup & restore",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
            )
            Text(
                text = "Export a complete snapshot of Onyx + Spotify + YouTube Music BEFORE making changes. Importing this file copies your playlists back to that exact state.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                FilledTonalButton(
                    onClick = { saveBackupLauncher.launch("onyx-full-playlist-backup.json") },
                    enabled = !state.isBusy,
                    modifier = Modifier.weight(1f),
                ) {
                    Icon(Icons.Filled.Backup, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Save Backup", maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                OutlinedButton(
                    onClick = onCreateAndShareBackup,
                    enabled = !state.isBusy,
                    modifier = Modifier.weight(1f),
                ) {
                    Icon(Icons.Filled.Share, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Share Backup", maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
            OutlinedButton(
                onClick = { openBackupLauncher.launch(arrayOf("application/json", "text/*", "*/*")) },
                enabled = !state.isBusy,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Icon(Icons.Filled.Restore, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text("Import & Restore From Backup File")
            }

            HorizontalDivider()

            // Section 3: Smart Auto Fix Mode
            Text(
                text = "Smart Auto Fix (safe & reversible)",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
            )
            val plan = state.quickFixPlan
            if (plan == null) {
                Text(
                    text = "Run a live scan above to preview Smart Auto Fix repairs for duplicates, mismatched track counts, and generic \"Playlist\" stubs.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else if (plan.actions.isEmpty()) {
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = "Everything looks clean — no duplicate playlists or broken stubs found!",
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(14.dp),
                    )
                }
            } else {
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(
                        modifier = Modifier.padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = "${selectedActions.size}/${plan.actions.size} Repair(s) Selected",
                                style = MaterialTheme.typography.labelLarge,
                                fontWeight = FontWeight.Bold,
                                modifier = Modifier.weight(1f),
                            )
                            TextButton(
                                onClick = {
                                    selectedActions = if (selectedActions.size == plan.actions.size) {
                                        emptySet()
                                    } else {
                                        plan.actions.indices.toSet()
                                    }
                                },
                                enabled = !state.isBusy,
                            ) {
                                Text(if (selectedActions.size == plan.actions.size) "Uncheck All" else "Select All")
                            }
                        }
                        plan.actions.forEachIndexed { idx, action ->
                            val isChecked = idx in selectedActions
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.Top,
                            ) {
                                Checkbox(
                                    checked = isChecked,
                                    onCheckedChange = { checked ->
                                        selectedActions = if (checked) selectedActions + idx else selectedActions - idx
                                    },
                                    enabled = !state.isBusy,
                                )
                                Column(
                                    modifier = Modifier
                                        .weight(1f)
                                        .padding(top = 10.dp),
                                    verticalArrangement = Arrangement.spacedBy(2.dp),
                                ) {
                                    Text(
                                        text = action.title,
                                        style = MaterialTheme.typography.bodySmall,
                                        fontWeight = FontWeight.SemiBold,
                                    )
                                    Text(
                                        text = action.description,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text(
                                    text = "Also sync missing tracks & fix generic names on Spotify / YT Music",
                                    style = MaterialTheme.typography.bodySmall,
                                    fontWeight = FontWeight.Medium,
                                )
                                Text(
                                    text = "Strictly additive — never deletes remote playlists or songs.",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            Switch(
                                checked = includeRemoteSync,
                                onCheckedChange = { includeRemoteSync = it },
                                enabled = !state.isBusy,
                            )
                        }
                        Button(
                            onClick = { showQuickFixConfirm = true },
                            enabled = !state.isBusy && selectedActions.isNotEmpty(),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Icon(Icons.Filled.AutoFixHigh, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(8.dp))
                            Text("Apply Smart Auto Fix (${selectedActions.size})")
                        }
                    }
                }
            }
        }
        }
    }

    if (showQuickFixConfirm && state.quickFixPlan != null) {
        AlertDialog(
            onDismissRequest = { showQuickFixConfirm = false },
            title = { Text("Apply Smart Auto Fix?") },
            text = {
                Text(
                    "Onyx will automatically save a full Undo checkpoint before applying ${selectedActions.size} repair(s). " +
                        "Remote Spotify/YouTube Music playlists are never deleted — you can tap 'Undo Quick Fix Changes' anytime, or save a backup file first.",
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        showQuickFixConfirm = false
                        onApplyQuickFix(includeRemoteSync, selectedActions)
                    },
                ) {
                    Text("Apply Now")
                }
            },
            dismissButton = {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(
                        onClick = {
                            showQuickFixConfirm = false
                            saveBackupLauncher.launch("onyx-pre-fix-backup.json")
                        },
                    ) {
                        Text("Save Backup First")
                    }
                    TextButton(onClick = { showQuickFixConfirm = false }) {
                        Text("Cancel")
                    }
                }
            },
        )
    }

    state.pendingImportBackup?.let { backup ->
        AlertDialog(
            onDismissRequest = onDismissImportConfirm,
            title = { Text("Restore Exact Backup?") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        "Backup from ${backup.createdAtIso.take(19).replace('T', ' ')}:\n" +
                            "• ${backup.onyxPlaylists.size} Onyx local playlists\n" +
                            "• ${backup.spotifyPlaylists.size} Spotify playlists\n" +
                            "• ${backup.ytMusicPlaylists.size} YouTube Music playlists\n" +
                            "• ${backup.syncLinks.size} cross-service links",
                    )
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(
                                "Also restore Spotify & YouTube Music playlists",
                                style = MaterialTheme.typography.bodySmall,
                                fontWeight = FontWeight.Medium,
                            )
                            Text(
                                "Copies connected playlists back to their exact snapshot tracks & names.",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Switch(
                            checked = restoreRemoteOnImport,
                            onCheckedChange = { restoreRemoteOnImport = it },
                        )
                    }
                }
            },
            confirmButton = {
                Button(onClick = { onConfirmImportBackup(restoreRemoteOnImport) }) {
                    Text("Restore Exact State")
                }
            },
            dismissButton = {
                TextButton(onClick = onDismissImportConfirm) {
                    Text("Cancel")
                }
            },
        )
    }
}
