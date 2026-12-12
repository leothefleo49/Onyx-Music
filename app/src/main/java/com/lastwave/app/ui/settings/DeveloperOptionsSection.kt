package com.lastwave.app.ui.settings

import android.content.Intent
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AutoFixHigh
import androidx.compose.material.icons.filled.BugReport
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.FiberManualRecord
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.Terminal
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.lastwave.app.diagnostics.AutoBugDetector
import com.lastwave.app.diagnostics.DebugBundleExporter
import com.lastwave.app.diagnostics.DetectedBug
import com.lastwave.app.diagnostics.FlightRecorder
import com.lastwave.app.diagnostics.LogConfig
import java.io.FileInputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Developer Options hub:
 *  - Records every tap, swipe, key press, route change, app response, background task,
 *    network response, and error into a privacy-redacted flight recorder.
 *  - Runs an automated bug detector (rage taps, dead taps, playback stalls, import failures,
 *    HTTP error storms, ANR freezes, and log-scanned exceptions).
 *  - 1-tap Share or Save `.zip` debug bundle to send directly for debugging.
 */
@Composable
internal fun DeveloperOptionsContent(
    onOpenPlaylistDiagnostics: (() -> Unit)? = null,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    val recentEvents by FlightRecorder.recentEvents.collectAsStateWithLifecycle()
    val totalEvents by FlightRecorder.totalEvents.collectAsStateWithLifecycle()
    val detectedBugs by AutoBugDetector.bugs.collectAsStateWithLifecycle()

    var flightEnabled by remember { mutableStateOf(LogConfig.isFlightRecorderEnabled()) }
    var bugDetectorEnabled by remember { mutableStateOf(LogConfig.isAutoBugDetectorEnabled()) }
    var verboseEnabled by remember { mutableStateOf(LogConfig.isVerboseEnabled()) }
    var isExporting by remember { mutableStateOf(false) }
    var statusNote by remember { mutableStateOf<String?>(null) }
    var lastExportedFile by remember { mutableStateOf<java.io.File?>(null) }

    val saveZipLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/zip"),
    ) { destUri ->
        val src = lastExportedFile
        if (destUri != null && src != null && src.exists() && src.length() > 0L) {
            scope.launch(Dispatchers.IO) {
                val expected = src.length()
                var copied = 0L
                val ok = runCatching {
                    context.contentResolver.openOutputStream(destUri, "wt")?.use { out ->
                        FileInputStream(src).use { input ->
                            copied = input.copyTo(out)
                        }
                    } ?: return@runCatching false
                    copied == expected
                }.getOrDefault(false)
                if (!ok) {
                    // Never leave the Documents provider's empty placeholder
                    // behind after a failed copy.
                    runCatching { context.contentResolver.delete(destUri, null, null) }
                }
                withContext(Dispatchers.Main) {
                    Toast.makeText(
                        context,
                        if (ok) "Saved debug bundle (${src.length() / 1024} KB)" else "Couldn't save debug bundle",
                        Toast.LENGTH_LONG,
                    ).show()
                }
            }
        } else if (destUri != null) {
            runCatching { context.contentResolver.delete(destUri, null, null) }
            Toast.makeText(context, "Debug bundle is missing; export it again", Toast.LENGTH_LONG).show()
        }
    }

    val timeFmt = remember { SimpleDateFormat("HH:mm:ss", Locale.US) }

    Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
        // 1. Export & Summary Card
        Surface(
            shape = RoundedCornerShape(24.dp),
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(
                modifier = Modifier.padding(18.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Surface(
                        shape = RoundedCornerShape(14.dp),
                        color = MaterialTheme.colorScheme.primaryContainer,
                        modifier = Modifier.size(44.dp),
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.Center,
                        ) {
                            Icon(
                                imageVector = Icons.Filled.BugReport,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onPrimaryContainer,
                                modifier = Modifier.size(22.dp),
                            )
                        }
                    }
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Text(
                            text = "Action Recorder & Auto-Bug Detector",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold,
                        )
                        Text(
                            text = "$totalEvents actions/responses recorded • ${detectedBugs.size} auto-detected issue${if (detectedBugs.size == 1) "" else "s"}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }

                Text(
                    text = "Exports every tap, swipe, navigation, app response, background sync, network outcome, crash, and auto-detected bug report in one privacy-redacted .zip (tokens & cookies are automatically stripped).",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Button(
                        onClick = {
                            if (isExporting) return@Button
                            isExporting = true
                            scope.launch {
                                val res = runCatching { DebugBundleExporter.exportBundle(context) }
                                isExporting = false
                                res.fold(
                                    onSuccess = { bundle ->
                                        lastExportedFile = bundle.file
                                        val msg = "Bundle ready: ${bundle.sizeBytes / 1024} KB (${bundle.eventCount} events, ${bundle.bugCount} issues)"
                                        statusNote = msg
                                        Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                                        val share = Intent(Intent.ACTION_SEND).apply {
                                            type = "application/zip"
                                            putExtra(Intent.EXTRA_STREAM, bundle.shareUri)
                                            putExtra(Intent.EXTRA_SUBJECT, "Onyx Music Debug Bundle")
                                            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                        }
                                        runCatching {
                                            context.startActivity(Intent.createChooser(share, "Share Onyx Debug Bundle"))
                                        }
                                    },
                                    onFailure = { err ->
                                        val msg = "Export failed: ${err.message}"
                                        statusNote = msg
                                        Toast.makeText(context, msg, Toast.LENGTH_LONG).show()
                                    },
                                )
                            }
                        },
                        enabled = !isExporting,
                        modifier = Modifier.weight(1f),
                    ) {
                        if (isExporting) {
                            CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                        } else {
                            Icon(Icons.Filled.Share, contentDescription = null, modifier = Modifier.size(18.dp))
                        }
                        Spacer(Modifier.width(6.dp))
                        Text("Share .zip", maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }

                    FilledTonalButton(
                        onClick = {
                            if (isExporting) return@FilledTonalButton
                            isExporting = true
                            scope.launch {
                                val res = runCatching { DebugBundleExporter.exportBundle(context) }
                                isExporting = false
                                res.fold(
                                    onSuccess = { bundle ->
                                        lastExportedFile = bundle.file
                                        statusNote = "Select where to save ${bundle.file.name}"
                                        saveZipLauncher.launch(bundle.file.name)
                                    },
                                    onFailure = { err ->
                                        statusNote = "Export failed: ${err.message}"
                                    },
                                )
                            }
                        },
                        enabled = !isExporting,
                        modifier = Modifier.weight(1f),
                    ) {
                        Icon(Icons.Filled.Download, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Save .zip", maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }

                statusNote?.let { note ->
                    Text(
                        text = note,
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
            }
        }

        onOpenPlaylistDiagnostics?.let { openDiagnostics ->
            FilledTonalButton(
                onClick = openDiagnostics,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Icon(Icons.Filled.AutoFixHigh, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text("Playlist scan, exact backup & reversible fix")
            }
        }

        // 2. Capture Controls
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            SectionLabel("Recording & Detection")
            val toggleRows = listOf<@Composable (GroupPosition) -> Unit>(
                { pos ->
                    SettingsToggleCard(
                        icon = Icons.Filled.FiberManualRecord,
                        iconContainer = MaterialTheme.colorScheme.primaryContainer,
                        iconTint = MaterialTheme.colorScheme.primary,
                        title = "Record All Actions & App Responses",
                        subtitle = "Captures taps, swipes, keys, screen switches, playback, background tasks & errors",
                        checked = flightEnabled,
                        onCheckedChange = { enabled ->
                            flightEnabled = enabled
                            LogConfig.setFlightRecorderEnabled(enabled)
                        },
                        position = pos,
                    )
                },
                { pos ->
                    SettingsToggleCard(
                        icon = Icons.Filled.BugReport,
                        iconContainer = MaterialTheme.colorScheme.tertiaryContainer,
                        iconTint = MaterialTheme.colorScheme.onTertiaryContainer,
                        title = "Automatic Bug Detector",
                        subtitle = "Flags rage-taps, dead controls, playback stalls, import failures, HTTP storms & ANRs",
                        checked = bugDetectorEnabled,
                        onCheckedChange = { enabled ->
                            bugDetectorEnabled = enabled
                            LogConfig.setAutoBugDetectorEnabled(enabled)
                        },
                        position = pos,
                    )
                },
                { pos ->
                    SettingsToggleCard(
                        icon = Icons.Filled.Terminal,
                        iconContainer = MaterialTheme.colorScheme.secondaryContainer,
                        iconTint = MaterialTheme.colorScheme.onSecondaryContainer,
                        title = "Verbose Disk Logging",
                        subtitle = "Persists full debug-level operational logs alongside the action flight recorder",
                        checked = verboseEnabled,
                        onCheckedChange = { enabled ->
                            verboseEnabled = enabled
                            LogConfig.setVerboseEnabled(enabled)
                        },
                        position = pos,
                    )
                },
            )
            SettingsGroup(rowCount = toggleRows.size) { index, pos -> toggleRows[index](pos) }
        }

        // 3. Auto-Detected Bugs Panel
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                SectionLabel("Auto-Detected Issues (${detectedBugs.size})")
                if (detectedBugs.isNotEmpty()) {
                    TextButton(onClick = {
                        FlightRecorder.clearAll()
                        AutoBugDetector.clearAll()
                    }) {
                        Icon(Icons.Filled.Delete, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("Clear")
                    }
                }
            }
            if (detectedBugs.isEmpty()) {
                Surface(
                    shape = RoundedCornerShape(20.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = "No bugs detected yet. Any unresponsive tap, playback stall, import failure, crash, or network error storm will appear here automatically.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(16.dp),
                    )
                }
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    detectedBugs.take(15).forEach { bug ->
                        DetectedBugCard(bug = bug, timeText = timeFmt.format(Date(bug.tsMs)))
                    }
                }
            }
        }

        // 4. Live Action & Response Timeline Preview
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                SectionLabel("Recent Activity (${recentEvents.size})")
                if (recentEvents.isNotEmpty()) {
                    TextButton(onClick = { FlightRecorder.clearAll() }) {
                        Text("Clear Timeline")
                    }
                }
            }
            Surface(
                shape = RoundedCornerShape(20.dp),
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                modifier = Modifier.fillMaxWidth(),
            ) {
                val preview = recentEvents.takeLast(30).reversed()
                if (preview.isEmpty()) {
                    Text(
                        text = "No activity captured yet.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(16.dp),
                    )
                } else {
                    Column(
                        modifier = Modifier.padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        preview.forEach { ev ->
                            val line = buildString {
                                append(timeFmt.format(Date(ev.tsMs)))
                                append(" [").append(ev.category).append("] ")
                                append(ev.action)
                                if (ev.target.isNotBlank()) append(" → ").append(ev.target)
                                if (ev.result.isNotBlank()) append(" [").append(ev.result).append("]")
                                if (ev.durationMs != null) append(" (").append(ev.durationMs).append("ms)")
                            }
                            Text(
                                text = line,
                                style = MaterialTheme.typography.labelSmall,
                                fontFamily = FontFamily.Monospace,
                                color = if (ev.category == FlightRecorder.CAT_ERROR || ev.result == "ERROR") {
                                    MaterialTheme.colorScheme.error
                                } else {
                                    MaterialTheme.colorScheme.onSurfaceVariant
                                },
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }
        }

        OutlinedButton(
            onClick = {
                FlightRecorder.clearAll()
                AutoBugDetector.clearAll()
                statusNote = "Cleared all recorded developer logs and detected bugs."
            },
            modifier = Modifier.fillMaxWidth(),
        ) {
            Icon(Icons.Filled.Delete, contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(8.dp))
            Text("Clear All Diagnostic Data")
        }

        Spacer(Modifier.height(8.dp))
    }
}

@Composable
private fun DetectedBugCard(
    bug: DetectedBug,
    timeText: String,
) {
    val container = when (bug.severity) {
        "CRITICAL", "HIGH" -> MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.65f)
        else -> MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.65f)
    }
    val tint = when (bug.severity) {
        "CRITICAL", "HIGH" -> MaterialTheme.colorScheme.onErrorContainer
        else -> MaterialTheme.colorScheme.onSecondaryContainer
    }
    Surface(
        shape = RoundedCornerShape(18.dp),
        color = container,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "[${bug.severity}] ${bug.title}",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold,
                    color = tint,
                    modifier = Modifier.weight(1f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = "$timeText • ${bug.screen}",
                    style = MaterialTheme.typography.labelSmall,
                    color = tint.copy(alpha = 0.8f),
                )
            }
            Text(
                text = bug.detail,
                style = MaterialTheme.typography.bodySmall,
                color = tint.copy(alpha = 0.92f),
                maxLines = 4,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}
