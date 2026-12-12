package com.lastwave.app.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.CloudSync
import androidx.compose.material.icons.filled.Devices
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.Person
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.lastwave.app.data.onyx.OnyxAccountState
import com.lastwave.app.data.onyx.OnyxDeviceDto
import com.lastwave.app.data.onyx.OnyxSyncStatus
import com.lastwave.app.ui.common.safeDrawingBottomPadding
import com.lastwave.app.ui.jam.LastWaveJamSheet
import com.lastwave.app.ui.jam.LastWaveJamViewModel
import com.lastwave.app.ui.player.LocalMiniPlayerScrollClearance
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun OnyxAccountScreen(
    onBack: () -> Unit,
    viewModel: OnyxAccountViewModel = hiltViewModel(),
    jamViewModel: LastWaveJamViewModel = hiltViewModel(),
) {
    val account by viewModel.account.collectAsStateWithLifecycle()
    val status by viewModel.syncStatus.collectAsStateWithLifecycle()
    val ui by viewModel.ui.collectAsStateWithLifecycle()
    val pairInfo by viewModel.pairInfo.collectAsStateWithLifecycle()

    var server by rememberSaveable { mutableStateOf("") }
    var username by rememberSaveable { mutableStateOf("") }
    var password by rememberSaveable { mutableStateOf("") }
    var displayName by rememberSaveable { mutableStateOf("") }
    var createAccount by rememberSaveable { mutableStateOf(false) }
    // Pairing is the primary setup path. Opening on the password form made a
    // fresh install look like it required an account even though pairing is
    // all a device needs.
    var pairMode by rememberSaveable { mutableStateOf(true) }
    var pairCode by rememberSaveable { mutableStateOf("") }
    var showJamSheet by remember { mutableStateOf(false) }

    LaunchedEffect(account.baseUrl) {
        if (server.isBlank() && account.baseUrl.isNotBlank()) server = account.baseUrl
    }
    LaunchedEffect(account.isSignedIn) {
        if (account.isSignedIn) password = ""
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Onyx Account & Sync") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                },
            )
        },
    ) { padding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().imePadding(),
            contentPadding = PaddingValues(
                start = 18.dp,
                end = 18.dp,
                top = padding.calculateTopPadding() + 12.dp,
                bottom = padding.calculateBottomPadding() +
                    LocalMiniPlayerScrollClearance.current +
                    safeDrawingBottomPadding() +
                    48.dp,
            ),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            item {
                Card(
                    shape = RoundedCornerShape(24.dp),
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.primaryContainer,
                    ),
                ) {
                    Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(
                                Icons.Filled.CloudSync,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onPrimaryContainer,
                            )
                            Spacer(Modifier.width(10.dp))
                            Text(
                                "One library, everywhere",
                                style = MaterialTheme.typography.titleLarge,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.onPrimaryContainer,
                            )
                        }
                        Text(
                            "Onyx Hub runs on your Windows PC. Playlists, likes, settings, stats and downloaded music stay yours and sync directly between your devices — no subscription and no cloud account.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onPrimaryContainer,
                        )
                    }
                }
            }

            if (ui.notice != null) {
                item {
                    Text(
                        text = ui.notice.orEmpty(),
                        color = MaterialTheme.colorScheme.primary,
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
            }
            if (ui.error != null) {
                item {
                    Card(
                        colors = CardDefaults.cardColors(
                            containerColor = MaterialTheme.colorScheme.errorContainer,
                        ),
                        shape = RoundedCornerShape(16.dp),
                    ) {
                        Text(
                            text = ui.error.orEmpty(),
                            modifier = Modifier.padding(14.dp),
                            color = MaterialTheme.colorScheme.onErrorContainer,
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    }
                }
            }

            if (!account.isSignedIn) {
                item {
                    SignInCard(
                        server = server,
                        username = username,
                        password = password,
                        displayName = displayName,
                        createAccount = createAccount,
                        pairMode = pairMode,
                        pairCode = pairCode,
                        busy = ui.busy,
                        onServerChange = { server = it },
                        onUsernameChange = { username = it },
                        onPasswordChange = { password = it },
                        onDisplayNameChange = { displayName = it },
                        onCreateChange = { createAccount = it },
                        onPairModeChange = {
                            pairMode = it
                            viewModel.clearMessage()
                        },
                        onPairCodeChange = { pairCode = it.filter(Char::isDigit).take(8) },
                        onSubmit = {
                            viewModel.clearMessage()
                            viewModel.signIn(server, username, password, createAccount, displayName)
                        },
                        onPair = {
                            viewModel.clearMessage()
                            viewModel.pair(server, pairCode)
                        },
                        onQuickPair = {
                            viewModel.clearMessage()
                            viewModel.quickPair()
                        },
                    )
                }
            } else {
                item { AccountCard(account) }
                item { SyncCard(account, status, onSyncNow = viewModel::syncNow, onUpload = viewModel::uploadMusicNow) }
                item {
                    SyncOptionsCard(
                        account = account,
                        onEnabled = viewModel::setSyncEnabled,
                        onSyncMusic = viewModel::setSyncMusic,
                        onWifiOnly = viewModel::setWifiOnly,
                    )
                }
                item { PlaybackModesCard(onOpenJam = { showJamSheet = true }) }
                item {
                    PairAnotherDeviceCard(
                        info = pairInfo,
                        busy = ui.busy,
                        onCreate = viewModel::createPairCode,
                        onClear = viewModel::clearPairCode,
                    )
                }
                item {
                    DevicesCard(account.session?.devices.orEmpty(), account.session?.device?.id.orEmpty())
                }
                item {
                    OutlinedButton(
                        onClick = {
                            viewModel.clearMessage()
                            viewModel.signOut()
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text("Sign out of Onyx Hub")
                    }
                }
            }
        }
    }

    if (showJamSheet) {
        LastWaveJamSheet(
            viewModel = jamViewModel,
            onDismiss = { showJamSheet = false },
        )
    }
}

@Composable
private fun PlaybackModesCard(onOpenJam: () -> Unit) {
    Card(shape = RoundedCornerShape(24.dp)) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(
                "Playback across devices",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
            )
            Text(
                "Library sync is always on. Choose how the sound comes out:",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                "• Independent — each device plays its own queue and song.",
                style = MaterialTheme.typography.bodyMedium,
            )
            Text(
                "• Together — both devices play the same song, in sync.",
                style = MaterialTheme.typography.bodyMedium,
            )
            Text(
                "• One output — stay in sync, but mute one device's speaker.",
                style = MaterialTheme.typography.bodyMedium,
            )
            Text(
                "Open Onyx Jam, then use “Play sound on this device” to choose one output or both.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Button(
                onClick = onOpenJam,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Icon(Icons.Filled.Devices, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text("Open Onyx Jam")
            }
        }
    }
}

@Composable
private fun SignInCard(
    server: String,
    username: String,
    password: String,
    displayName: String,
    createAccount: Boolean,
    pairMode: Boolean,
    pairCode: String,
    busy: Boolean,
    onServerChange: (String) -> Unit,
    onUsernameChange: (String) -> Unit,
    onPasswordChange: (String) -> Unit,
    onDisplayNameChange: (String) -> Unit,
    onCreateChange: (Boolean) -> Unit,
    onPairModeChange: (Boolean) -> Unit,
    onPairCodeChange: (String) -> Unit,
    onSubmit: () -> Unit,
    onPair: () -> Unit,
    onQuickPair: () -> Unit,
) {
    Card(shape = RoundedCornerShape(24.dp)) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(
                if (pairMode) "Pair this phone" else if (createAccount) "Create your Onyx account" else "Sign in to Onyx Hub",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
            )
            Text(
                if (pairMode) {
                    "Enter the 8-digit code from Onyx Desktop → Settings → Integrations → Onyx Account & Sync. Leave the address blank and Onyx finds your Hub automatically — on this Wi-Fi or anywhere else."
                } else {
                    "Advanced: use the Hub username and password only if you set them up yourself. Pairing is the normal setup path."
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Button(
                onClick = onQuickPair,
                enabled = !busy,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Icon(Icons.Filled.CloudSync, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text("Quick pair on this Wi-Fi")
            }
            Text(
                "On the same Wi-Fi, Quick pair is one tap. Away from home, use the 8-digit code: the phone looks up the Hub's public HTTPS address automatically.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            HorizontalDivider()
            OutlinedTextField(
                value = server,
                onValueChange = onServerChange,
                label = { Text("Hub address (optional)") },
                placeholder = { Text("Leave blank to find automatically") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                modifier = Modifier.fillMaxWidth(),
            )
            if (pairMode) {
                OutlinedTextField(
                    value = pairCode,
                    onValueChange = onPairCodeChange,
                    label = { Text("8-digit pairing code") },
                    placeholder = { Text("12345678") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
                    leadingIcon = { Icon(Icons.Filled.Lock, contentDescription = null) },
                    modifier = Modifier.fillMaxWidth(),
                )
                Button(
                    onClick = onPair,
                    enabled = !busy && pairCode.length == 8,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    if (busy) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(18.dp),
                            strokeWidth = 2.dp,
                            color = MaterialTheme.colorScheme.onPrimary,
                        )
                        Spacer(Modifier.width(10.dp))
                    }
                    Text("Pair this phone")
                }
                TextButton(onClick = { onPairModeChange(false) }) {
                    Text("Sign in with username and password instead")
                }
            } else {
                OutlinedTextField(
                    value = username,
                    onValueChange = onUsernameChange,
                    label = { Text("Username") },
                    singleLine = true,
                    leadingIcon = { Icon(Icons.Filled.Person, contentDescription = null) },
                    modifier = Modifier.fillMaxWidth(),
                )
                if (createAccount) {
                    OutlinedTextField(
                        value = displayName,
                        onValueChange = onDisplayNameChange,
                        label = { Text("Display name") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                OutlinedTextField(
                    value = password,
                    onValueChange = onPasswordChange,
                    label = { Text("Password") },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    leadingIcon = { Icon(Icons.Filled.Lock, contentDescription = null) },
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    TextButton(onClick = { onCreateChange(!createAccount) }) {
                        Text(if (createAccount) "I already have an account" else "Create an account")
                    }
                    TextButton(onClick = { onPairModeChange(true) }) {
                        Text("Pair with code")
                    }
                }
                Button(
                    onClick = onSubmit,
                    enabled = !busy,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    if (busy) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(18.dp),
                            strokeWidth = 2.dp,
                            color = MaterialTheme.colorScheme.onPrimary,
                        )
                        Spacer(Modifier.width(10.dp))
                    }
                    Text(if (createAccount) "Create account" else "Sign in")
                }
            }
        }
    }
}

@Composable
private fun AccountCard(account: OnyxAccountState) {
    Card(shape = RoundedCornerShape(24.dp)) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(
                account.accountName.ifBlank { account.username },
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold,
            )
            Text(
                "@${account.username} • ${account.baseUrl}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(4.dp))
            Text(
                "This device: ${account.session?.device?.name.orEmpty()}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun SyncCard(
    account: OnyxAccountState,
    status: OnyxSyncStatus,
    onSyncNow: () -> Unit,
    onUpload: () -> Unit,
) {
    var showTailscaleHelp by remember { mutableStateOf(false) }
    Card(shape = RoundedCornerShape(24.dp)) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Filled.CloudSync, contentDescription = null)
                Spacer(Modifier.width(10.dp))
                Text("Sync", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                Spacer(Modifier.weight(1f))
                if (status.syncing) {
                    CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                }
            }
            Text(
                status.message.ifBlank {
                    if (account.lastSyncAt > 0) "Last synced ${onyxRelativeTime(account.lastSyncAt)}" else "Ready to sync"
                },
                style = MaterialTheme.typography.bodyMedium,
            )
            if (status.lastError != null) {
                Text(
                    status.lastError.orEmpty(),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
            Text(
                "Away from home: turn on Tailscale on this phone. Onyx automatically falls back to the PC's Tailscale address when the home Wi-Fi address is unreachable.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            TextButton(
                onClick = { showTailscaleHelp = true },
                contentPadding = androidx.compose.foundation.layout.PaddingValues(0.dp),
            ) {
                Text("How to set up remote sync (Tailscale)")
            }
            if (showTailscaleHelp) {
                androidx.compose.material3.AlertDialog(
                    onDismissRequest = { showTailscaleHelp = false },
                    title = { Text("Remote sync with Tailscale") },
                    text = {
                        Text(
                            "1. Install Tailscale on the PC and this phone, and sign in to the same tailnet.\n\n" +
                                "2. On the PC, run 'tailscale ip -4' and copy the 100.x address.\n\n" +
                                "3. Keep Onyx Desktop running, then pair this phone with that 100.x address and the short code from Settings → Integrations → Onyx Account & Sync → Pair another device.\n\n" +
                                "4. Away from home, leave Tailscale connected. Onyx tries your home Wi-Fi first and falls back to the 100.x address.\n\n" +
                                "No port forwarding is needed. If it still cannot connect, check that both devices show Connected in Tailscale and that the PC firewall allows the Onyx Hub port on the Tailscale adapter.",
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    },
                    confirmButton = {
                        TextButton(onClick = { showTailscaleHelp = false }) { Text("Got it") }
                    },
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Button(onClick = onSyncNow, modifier = Modifier.weight(1f)) {
                    Text("Sync now")
                }
                OutlinedButton(onClick = onUpload, modifier = Modifier.weight(1f)) {
                    Icon(Icons.Filled.MusicNote, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Upload music")
                }
            }
        }
    }
}

@Composable
private fun SyncOptionsCard(
    account: OnyxAccountState,
    onEnabled: (Boolean) -> Unit,
    onSyncMusic: (Boolean) -> Unit,
    onWifiOnly: (Boolean) -> Unit,
) {
    Card(shape = RoundedCornerShape(24.dp)) {
        Column(Modifier.padding(vertical = 6.dp)) {
            OptionRow(
                title = "Sync this device",
                subtitle = "Keep playlists, settings and stats in step",
                checked = account.enabled,
                onCheckedChange = onEnabled,
            )
            HorizontalDivider(Modifier.padding(horizontal = 18.dp))
            OptionRow(
                title = "Sync music files",
                subtitle = "Upload downloads/local music and fetch music from your other devices",
                checked = account.syncMusic,
                onCheckedChange = onSyncMusic,
            )
            HorizontalDivider(Modifier.padding(horizontal = 18.dp))
            OptionRow(
                title = "Wi-Fi only",
                subtitle = "Never use mobile data for the Hub or music uploads",
                checked = account.wifiOnly,
                onCheckedChange = onWifiOnly,
            )
        }
    }
}

@Composable
private fun OptionRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.SemiBold)
            Text(
                subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}

@Composable
private fun PairAnotherDeviceCard(
    info: com.lastwave.app.data.onyx.OnyxPairCodeResponse?,
    busy: Boolean,
    onCreate: () -> Unit,
    onClear: () -> Unit,
) {
    val clipboard = LocalClipboardManager.current
    Card(shape = RoundedCornerShape(24.dp)) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("Pair another device", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
            Text(
                "Generate a code here, then use Pair with code on a PC, Quest, or Android. If the other device is on this Wi-Fi, Quick pair is faster.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (info == null) {
                Button(onClick = onCreate, enabled = !busy, modifier = Modifier.fillMaxWidth()) {
                    Text("Generate pairing code")
                }
            } else {
                Text(
                    info.code,
                    style = MaterialTheme.typography.displaySmall,
                    fontWeight = FontWeight.Bold,
                )
                Text(
                    "Valid for 10 minutes. On the other device open Onyx Account & Sync → Pair with code.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                info.urls.forEach { url ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            url,
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.weight(1f),
                        )
                        TextButton(onClick = { clipboard.setText(AnnotatedString(url)) }) {
                            Text("Copy")
                        }
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(
                        onClick = { clipboard.setText(AnnotatedString(info.code)) },
                        modifier = Modifier.weight(1f),
                    ) { Text("Copy code") }
                    OutlinedButton(onClick = onClear, modifier = Modifier.weight(1f)) {
                        Text("Done")
                    }
                }
            }
        }
    }
}

@Composable
private fun DevicesCard(devices: List<OnyxDeviceDto>, currentDeviceId: String) {
    Card(shape = RoundedCornerShape(24.dp)) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Filled.Devices, contentDescription = null)
                Spacer(Modifier.width(10.dp))
                Text("Devices", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
            }
            if (devices.isEmpty()) {
                Text(
                    "No devices reported yet.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            devices.forEach { device ->
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            device.name + if (device.id == currentDeviceId) " (this device)" else "",
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Text(
                            "${device.platform} • ${onyxRelativeTime(device.lastSeenAt)}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }
    }
}

private fun onyxRelativeTime(epochMillis: Long): String {
    if (epochMillis <= 0) return "never"
    val delta = System.currentTimeMillis() - epochMillis
    return when {
        delta < 60_000 -> "just now"
        delta < 3_600_000 -> "${delta / 60_000}m ago"
        delta < 86_400_000 -> "${delta / 3_600_000}h ago"
        else -> SimpleDateFormat("MMM d, HH:mm", Locale.getDefault()).format(Date(epochMillis))
    }
}
