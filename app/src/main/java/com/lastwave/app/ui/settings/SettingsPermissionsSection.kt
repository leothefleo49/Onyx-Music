package com.lastwave.app.ui.settings

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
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
import androidx.compose.material.icons.filled.AudioFile
import androidx.compose.material.icons.filled.BatteryChargingFull
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Contacts
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.NotificationsActive
import androidx.compose.material.icons.filled.Security
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.SystemUpdate
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LifecycleResumeEffect
import com.lastwave.app.data.download.TrackDownloadManager
import com.lastwave.app.data.scrobble.OnyxNotificationScrobblerService
import com.lastwave.app.data.update.UpdateInfo
import com.lastwave.app.util.BatteryOptimizationHelper

/**
 * Always-available 24/7 Permissions & System Access overview in Settings.
 *
 * Inline permission prompts across feature screens disappear automatically once
 * granted, while this dedicated hub shows live status and 1-tap management for
 * every special Android access and runtime permission Onyx uses.
 */
@Composable
internal fun SettingsPermissionsContent(
    updateInfo: UpdateInfo,
    onClaimSilentUpdates: (Context) -> Unit,
) {
    val context = LocalContext.current
    var refreshTick by remember { mutableIntStateOf(0) }

    LifecycleResumeEffect(Unit) {
        refreshTick++
        onPauseOrDispose { }
    }

    val runtimePermLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) {
        refreshTick++
    }

    val notificationAccessGranted = remember(refreshTick) {
        OnyxNotificationScrobblerService.isNotificationAccessGranted(context)
    }
    val notificationsGranted = remember(refreshTick) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
                PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
    }
    val batteryUnrestricted = remember(refreshTick) {
        BatteryOptimizationHelper.isIgnoringBatteryOptimizations(context)
    }
    val installUnknownAllowed = remember(refreshTick, updateInfo.canInstallUnknownApps) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            runCatching { context.packageManager.canRequestPackageInstalls() }.getOrDefault(updateInfo.canInstallUnknownApps)
        } else {
            true
        }
    }
    val micGranted = remember(refreshTick) {
        ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
    }
    val audioFilesPermission = remember { TrackDownloadManager.getRequiredAudioPermission() }
    val audioFilesGranted = remember(refreshTick) {
        ContextCompat.checkSelfPermission(context, audioFilesPermission) ==
            PackageManager.PERMISSION_GRANTED
    }
    val contactsGranted = remember(refreshTick) {
        ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CONTACTS) ==
            PackageManager.PERMISSION_GRANTED
    }

    val grantedCount = listOf(
        notificationAccessGranted,
        notificationsGranted,
        batteryUnrestricted,
        installUnknownAllowed,
        micGranted,
        audioFilesGranted,
        contactsGranted,
    ).count { it }

    fun openAppInfo() {
        runCatching {
            context.startActivity(
                Intent(
                    Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.fromParts("package", context.packageName, null),
                ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        }
    }

    fun openNotificationSettings() {
        runCatching {
            val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
                    putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            } else {
                Intent(
                    Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.fromParts("package", context.packageName, null),
                ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
        }
    }

    fun openUnknownSourcesSettings() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            runCatching {
                context.startActivity(
                    Intent(
                        Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:${context.packageName}"),
                    ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                )
            }.onFailure { openAppInfo() }
        } else {
            openAppInfo()
        }
    }

    Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
        // Overview header summary card
        Surface(
            shape = RoundedCornerShape(24.dp),
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Row(
                modifier = Modifier.padding(18.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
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
                            imageVector = Icons.Filled.Security,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onPrimaryContainer,
                            modifier = Modifier.size(22.dp),
                        )
                    }
                }
                Spacer(Modifier.width(14.dp))
                Column(Modifier.weight(1f)) {
                    Text(
                        text = "$grantedCount of 7 Permissions Active",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                    )
                    Text(
                        text = "Manage all Android permissions and special system accesses in one place. Feature pages stay clutter-free once enabled.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }

        // Section 1: Special System Access
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            SectionLabel("Special System Access")
            val specialRows = listOf<@Composable (GroupPosition) -> Unit>(
                { pos ->
                    PermissionRowCard(
                        icon = Icons.Filled.NotificationsActive,
                        title = "Notification Access (Scrobbler & External Media)",
                        subtitle = if (notificationAccessGranted) {
                            "Enabled • Detects plays from Spotify, YT Music & other apps, plus DRM screen-audio fallback"
                        } else {
                            "Not enabled • Required for system scrobbling and external media detection"
                        },
                        granted = notificationAccessGranted,
                        position = pos,
                        onClick = {
                            runCatching {
                                context.startActivity(
                                    OnyxNotificationScrobblerService.notificationListenerSettingsIntent()
                                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                                )
                            }
                        },
                    )
                },
                { pos ->
                    PermissionRowCard(
                        icon = Icons.Filled.BatteryChargingFull,
                        title = "Unrestricted Background Battery",
                        subtitle = if (batteryUnrestricted) {
                            "Unrestricted • Keeps background playback, live sync & scrobbling uninterrupted"
                        } else {
                            "Optimized • Android may pause background playback or sync when screen is off"
                        },
                        granted = batteryUnrestricted,
                        position = pos,
                        onClick = { BatteryOptimizationHelper.openBatteryOptimizationSettings(context) },
                    )
                },
                { pos ->
                    val zeroTap = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                        installUnknownAllowed && updateInfo.isSelfOwnedInstaller
                    PermissionRowCard(
                        icon = Icons.Filled.SystemUpdate,
                        title = "Install Unknown Apps & Silent Updates",
                        subtitle = when {
                            zeroTap -> "Active • Onyx owns its updates and installs new releases silently"
                            installUnknownAllowed && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S ->
                                "Allowed • Tap to claim silent update ownership"
                            installUnknownAllowed -> "Allowed • Manual in-app APK updates enabled"
                            else -> "Not allowed • Needed for automatic GitHub release updates"
                        },
                        granted = installUnknownAllowed,
                        position = pos,
                        onClick = {
                            if (installUnknownAllowed && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && !updateInfo.isSelfOwnedInstaller) {
                                onClaimSilentUpdates(context)
                            } else {
                                openUnknownSourcesSettings()
                            }
                        },
                    )
                },
            )
            SettingsGroup(rowCount = specialRows.size) { index, pos -> specialRows[index](pos) }
        }

        // Section 2: App Runtime Permissions
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            SectionLabel("App Permissions")
            val runtimeRows = listOf<@Composable (GroupPosition) -> Unit>(
                { pos ->
                    PermissionRowCard(
                        icon = Icons.Filled.NotificationsActive,
                        title = "Notifications",
                        subtitle = if (notificationsGranted) {
                            "Allowed • Playback controls, downloads & recognized song alerts"
                        } else {
                            "Denied • Tap to allow notifications"
                        },
                        granted = notificationsGranted,
                        position = pos,
                        onClick = {
                            if (!notificationsGranted && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                                runtimePermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                            } else {
                                openNotificationSettings()
                            }
                        },
                    )
                },
                { pos ->
                    PermissionRowCard(
                        icon = Icons.Filled.Mic,
                        title = "Microphone (Song & Screen Audio Detector)",
                        subtitle = if (micGranted) {
                            "Allowed • Instant song ID, lyrics voice search & screen/Bluetooth audio capture"
                        } else {
                            "Not granted • Required for Shazam-speed song detection & screen audio ID"
                        },
                        granted = micGranted,
                        position = pos,
                        onClick = {
                            if (!micGranted) runtimePermLauncher.launch(Manifest.permission.RECORD_AUDIO)
                            else openAppInfo()
                        },
                    )
                },
                { pos ->
                    PermissionRowCard(
                        icon = Icons.Filled.AudioFile,
                        title = "Local Audio & Music Files",
                        subtitle = if (audioFilesGranted) {
                            "Allowed • Plays local files and restores saved downloads"
                        } else {
                            "Not granted • Tap to access local audio files on this device"
                        },
                        granted = audioFilesGranted,
                        position = pos,
                        onClick = {
                            if (!audioFilesGranted) runtimePermLauncher.launch(audioFilesPermission)
                            else openAppInfo()
                        },
                    )
                },
                { pos ->
                    PermissionRowCard(
                        icon = Icons.Filled.Contacts,
                        title = "Contacts (Find Friends on Onyx)",
                        subtitle = if (contactsGranted) {
                            "Allowed • Optional local privacy-hashed friend discovery"
                        } else {
                            "Optional • Tap to allow finding contacts who also use Onyx"
                        },
                        granted = contactsGranted,
                        position = pos,
                        onClick = {
                            if (!contactsGranted) runtimePermLauncher.launch(Manifest.permission.READ_CONTACTS)
                            else openAppInfo()
                        },
                    )
                },
                { pos ->
                    SettingsActionCard(
                        icon = Icons.Filled.Settings,
                        iconContainer = MaterialTheme.colorScheme.secondaryContainer,
                        iconTint = MaterialTheme.colorScheme.onSecondaryContainer,
                        title = "Open Android App Info",
                        subtitle = "Manage all OS-level permissions, defaults, and links",
                        onClick = ::openAppInfo,
                        position = pos,
                    )
                },
            )
            SettingsGroup(rowCount = runtimeRows.size) { index, pos -> runtimeRows[index](pos) }
        }
        Spacer(Modifier.height(8.dp))
    }
}

@Composable
private fun PermissionRowCard(
    icon: ImageVector,
    title: String,
    subtitle: String,
    granted: Boolean,
    position: GroupPosition,
    onClick: () -> Unit,
) {
    SettingsActionCard(
        icon = if (granted) Icons.Filled.CheckCircle else icon,
        iconContainer = if (granted) {
            MaterialTheme.colorScheme.primaryContainer
        } else {
            MaterialTheme.colorScheme.errorContainer
        },
        iconTint = if (granted) {
            MaterialTheme.colorScheme.primary
        } else {
            MaterialTheme.colorScheme.onErrorContainer
        },
        title = title,
        subtitle = subtitle,
        onClick = onClick,
        position = position,
    )
}
