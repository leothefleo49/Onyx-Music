package com.lastwave.app.ui.update

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.lastwave.app.data.update.AppUpdateManager
import com.lastwave.app.data.update.UpdateInfo
import com.lastwave.app.ui.common.OnyxBrandLogo
import dagger.hilt.android.lifecycle.HiltViewModel
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import javax.inject.Inject

@HiltViewModel
class AppUpdateDialogViewModel @Inject constructor(
    val manager: AppUpdateManager,
) : ViewModel() {
    val info = manager.updateInfo
}

/**
 * In-app update dialog hosted once at the app root. Handles reliable manual
 * Android/Samsung APK updates, pre-downloaded updates, and background auto-update toggle.
 */
@Composable
fun AppUpdateDialogHost(viewModel: AppUpdateDialogViewModel = hiltViewModel()) {
    val info by viewModel.info.collectAsStateWithLifecycle()
    // Finalize has been pressed: Android is preparing or showing its own
    // installer. Replace the tappable dialog with a blocking handoff surface
    // so the same button cannot flash back or be pressed twice.
    if (info.isInstallerHandoff) {
        InstallerHandoffDialog(info)
        return
    }
    val shouldShow = info.showDialog && (info.isUpdateAvailable || info.hasPendingConfirmation || info.isStagedReady)
    if (!shouldShow) return
    val context = LocalContext.current
    val manager = viewModel.manager
    AppUpdateDialog(
        info = info,
        onPrimaryAction = {
            when {
                info.hasPendingConfirmation -> manager.launchPendingConfirmation(context)
                info.isStagedReady -> manager.applyStagedUpdateNow(context)
                else -> manager.downloadAndInstall(context, silentBackground = false)
            }
        },
        onToggleAutoInstall = { enabled ->
            manager.setAutoInstallUpdates(enabled)
        },
        onOpenGitHub = { manager.openReleasePage(context) },
        onClose = { skipThisVersion ->
            if (skipThisVersion && info.latestVersion.isNotBlank()) {
                manager.dismissUpdate(info.latestVersion)
            }
            manager.hideDialog()
        },
    )
}

@Composable
private fun InstallerHandoffDialog(info: UpdateInfo) {
    Dialog(
        onDismissRequest = {},
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            dismissOnBackPress = false,
            dismissOnClickOutside = false,
        ),
    ) {
        BackHandler(enabled = true) { /* Android's installer owns this step. */ }
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black.copy(alpha = 0.62f)),
            contentAlignment = Alignment.Center,
        ) {
            Surface(
                shape = RoundedCornerShape(28.dp),
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 28.dp)
                    .widthIn(max = 420.dp),
            ) {
                Column(
                    modifier = Modifier.padding(horizontal = 24.dp, vertical = 28.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    val installingNow = info.installMessage
                        ?.contains("Installing", ignoreCase = true) == true
                    CircularProgressIndicator(modifier = Modifier.size(42.dp))
                    Text(
                        text = if (installingNow) "Installing update" else "Opening Android installer",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                    )
                    Text(
                        text = info.installMessage
                            ?.takeIf { it.isNotBlank() }
                            ?: "Confirm the update in Android. Onyx will continue automatically.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        text = if (installingNow) {
                            "No need to tap anything else \u2014 Onyx reopens on the new version automatically."
                        } else {
                            "This screen is locked until Android finishes."
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.78f),
                    )
                }
            }
        }
    }
}

@Composable
private fun AppUpdateDialog(
    info: UpdateInfo,
    onPrimaryAction: () -> Unit,
    onToggleAutoInstall: (Boolean) -> Unit,
    onOpenGitHub: () -> Unit,
    onClose: (skipThisVersion: Boolean) -> Unit,
) {
    var skipThisVersion by rememberSaveable { mutableStateOf(false) }
    val context = LocalContext.current
    Dialog(
        onDismissRequest = { onClose(skipThisVersion) },
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            dismissOnBackPress = true,
            dismissOnClickOutside = true,
        ),
    ) {
        // Explicit BackHandler guarantees system Back / predictive back gesture ALWAYS exits the
        // update popup cleanly on Samsung/Android 14-17 even when errors or downloads occur.
        BackHandler(enabled = true) {
            onClose(skipThisVersion)
        }
        Surface(
            shape = RoundedCornerShape(28.dp),
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp, vertical = 24.dp)
                .widthIn(max = 560.dp)
                .heightIn(max = 680.dp),
        ) {
            Column(Modifier.padding(24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    OnyxBrandLogo(size = 42.dp, shape = RoundedCornerShape(12.dp))
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Text(
                            text = when {
                                info.isInstalling -> "Updating Onyx Music"
                                info.hasPendingConfirmation -> "Finalize Update"
                                info.isStagedReady -> "Update Ready to Finalize"
                                else -> "Update Available"
                            },
                            style = MaterialTheme.typography.titleLarge,
                            fontWeight = FontWeight.Bold,
                        )
                        Text(
                            buildString {
                                if (info.latestVersion.isNotBlank()) append("v${info.latestVersion}")
                                if (info.currentVersion.isNotBlank()) {
                                    if (isNotEmpty()) append("  •  ")
                                    append("you have v${info.currentVersion}")
                                }
                                formatReleaseDate(info.publishedAt)?.let { append("  •  $it") }
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    IconButton(onClick = { onClose(skipThisVersion) }) {
                        Icon(
                            imageVector = Icons.Filled.Close,
                            contentDescription = "Close update dialog",
                        )
                    }
                }

                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f, fill = false)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !info.canInstallUnknownApps) {
                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.65f),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(
                                text = "Tap Finalize Update to allow 'Install unknown apps' once — Android's install prompt opens right when you press Back.",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSecondaryContainer,
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                            )
                        }
                    } else if (info.isStagedReady || info.hasPendingConfirmation) {
                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(
                                text = when {
                                    info.isInstalling -> "Downloading and verifying the update now. Keep Onyx open \u2014 nothing else to tap."
                                    info.hasPendingConfirmation -> "Downloaded and verified. Tap Authenticate & Install once to open Android's installer (keeps all your data)."
                                    else -> "Downloaded and verified. Tap Finalize Update to open Android's installer (keeps all your data)."
                                },
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onPrimaryContainer,
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                            )
                        }
                    }

                    if (info.releaseTitle.isNotBlank() && !info.releaseTitle.contains(info.latestVersion)) {
                        Text(info.releaseTitle, style = MaterialTheme.typography.titleSmall)
                    }

                    if (info.isUpdateAvailable) {
                        val linkColor = MaterialTheme.colorScheme.primary
                        val notes = remember(info.releaseNotes, linkColor) {
                            releaseNotesText(
                                info.releaseNotes.ifBlank { "No release notes were published for this version." },
                                linkColor,
                            )
                        }
                        Surface(
                            shape = RoundedCornerShape(16.dp),
                            color = MaterialTheme.colorScheme.surfaceContainer,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(
                                notes,
                                style = MaterialTheme.typography.bodyMedium,
                                modifier = Modifier.padding(16.dp),
                            )
                        }
                    }

                    info.downloadFileName?.let { name ->
                        Text(
                            if (info.downloadSizeBytes > 0) "$name  •  ${formatBytes(info.downloadSizeBytes)}" else name,
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }

                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(
                            checked = info.autoInstallUpdates,
                            onCheckedChange = onToggleAutoInstall,
                        )
                        Text(
                            "Pre-download updates in the background (only prompts inside Onyx when you tap Finalize)",
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }

                    if (info.isUpdateAvailable && !info.hasPendingConfirmation) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(checked = skipThisVersion, onCheckedChange = { skipThisVersion = it })
                            Text("Don't show again for this version", style = MaterialTheme.typography.bodyMedium)
                        }
                    }
                }

                if (info.isInstalling) {
                    LinearProgressIndicator(
                        progress = { info.installProgress.coerceIn(0f, 1f) },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Text(
                        info.installMessage ?: "Downloading update…",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else if (info.installMessage != null) {
                    val isError = info.installMessage.contains("failed", ignoreCase = true) ||
                        info.installMessage.startsWith("Enable ", ignoreCase = true)
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            info.installMessage,
                            style = MaterialTheme.typography.bodySmall,
                            color = if (isError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
                            modifier = Modifier.weight(1f),
                        )
                        if (isError) {
                            IconButton(
                                onClick = {
                                    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                                    cm?.setPrimaryClip(ClipData.newPlainText("Onyx Update Error", info.installMessage))
                                    Toast.makeText(context, "Error copied", Toast.LENGTH_SHORT).show()
                                },
                                modifier = Modifier.size(32.dp),
                            ) {
                                Icon(
                                    imageVector = Icons.Filled.ContentCopy,
                                    contentDescription = "Copy error message",
                                    modifier = Modifier.size(16.dp),
                                )
                            }
                        }
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(4.dp, Alignment.End),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (info.isUpdateAvailable) {
                        TextButton(onClick = onOpenGitHub) { Text("GitHub") }
                    }
                    TextButton(onClick = { onClose(skipThisVersion) }) { Text("Close") }
                    val primaryLabel = when {
                        info.isInstalling -> {
                            val msg = info.installMessage.orEmpty()
                            when {
                                msg.startsWith("Downloading", ignoreCase = true) -> "Downloading…"
                                msg.contains("Verifying", ignoreCase = true) -> "Verifying…"
                                msg.contains("Installing", ignoreCase = true) || msg.contains("Preparing", ignoreCase = true) -> "Installing…"
                                else -> "Working…"
                            }
                        }
                        info.hasPendingConfirmation -> "Authenticate & Install"
                        info.isStagedReady -> "Finalize Update"
                        else -> "Download & Update"
                    }
                    Button(
                        onClick = onPrimaryAction,
                        enabled = !info.isInstalling && !info.isInstallerHandoff,
                    ) {
                        Text(primaryLabel)
                    }
                }
            }
        }
    }
}

private fun formatBytes(bytes: Long): String = when {
    bytes >= 1024L * 1024L -> "%.1f MB".format(bytes / (1024.0 * 1024.0))
    bytes >= 1024L -> "%.0f KB".format(bytes / 1024.0)
    else -> "$bytes B"
}

private fun formatReleaseDate(isoInstant: String): String? = runCatching {
    Instant.parse(isoInstant)
        .atZone(ZoneId.systemDefault())
        .format(DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM))
}.getOrNull()
