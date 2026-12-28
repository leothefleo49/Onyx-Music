package com.lastwave.app.ui.settings

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.lastwave.app.data.local.MiscSettings

@Composable
internal fun ColorFlowSettingsDialog(
    settings: MiscSettings,
    onStyle: (String) -> Unit,
    onResponse: (Float, Float, Float, Float) -> Unit,
    onBeatSync: (Boolean) -> Unit,
    onDismiss: () -> Unit,
) {
    var sensitivity by remember { mutableFloatStateOf(settings.flowSensitivity) }
    var bass by remember { mutableFloatStateOf(settings.flowBass) }
    var mids by remember { mutableFloatStateOf(settings.flowMids) }
    var treble by remember { mutableFloatStateOf(settings.flowTreble) }
    val finish = {
        onResponse(sensitivity, bass, mids, treble)
        onDismiss()
    }
    AlertDialog(
        onDismissRequest = finish,
        title = { Text("Player background") },
        text = {
            Column(
                Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                listOf(
                    "color_flow" to "Color flow",
                    "artwork" to "Artwork and classic fluid",
                    "plain" to "Plain",
                ).forEach { (id, label) ->
                    Row(
                        Modifier.fillMaxWidth().clickable { onStyle(id) },
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        RadioButton(selected = settings.playerBackdropStyle == id, onClick = { onStyle(id) })
                        Text(label, style = MaterialTheme.typography.bodyMedium)
                    }
                }
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text("React to beats", Modifier.weight(1f))
                    Switch(checked = settings.fluidBeatSyncEnabled, onCheckedChange = onBeatSync)
                }
                Text("Color flow response", style = MaterialTheme.typography.titleSmall)
                FlowSlider("Sensitivity", sensitivity, 0.25f..2f) { sensitivity = it }
                FlowSlider("Bass", bass, 0f..2f) { bass = it }
                FlowSlider("Mids", mids, 0f..2f) { mids = it }
                FlowSlider("Treble", treble, 0f..2f) { treble = it }
                TextButton(onClick = {
                    sensitivity = 1f
                    bass = 1f
                    mids = 1f
                    treble = 1f
                }) { Text("Reset response") }
            }
        },
        confirmButton = { TextButton(onClick = finish) { Text("Done") } },
    )
}

@Composable
private fun FlowSlider(label: String, value: Float, range: ClosedFloatingPointRange<Float>, onChange: (Float) -> Unit) {
    Text("$label: ${(value * 100).toInt()}%", style = MaterialTheme.typography.labelLarge)
    Slider(value = value, onValueChange = onChange, valueRange = range)
}
