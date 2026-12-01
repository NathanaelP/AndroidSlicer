// SPDX-License-Identifier: AGPL-3.0-or-later
package org.mobileslicer.app.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import org.mobileslicer.app.SliceState
import org.mobileslicer.app.SliceViewModel
import org.mobileslicer.app.UiState
import org.mobileslicer.engine.settings.Py

/** The user's own profiles (M9): use, save as, rename, delete, export, import. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ProfilesCard(state: UiState, vm: SliceViewModel, onExport: (String) -> Unit, onImport: () -> Unit) = Section("Profiles") {
    val running = state.slice is SliceState.Running
    val active = state.userProfiles.firstOrNull { it.id == state.activeProfile }
    var dialog by remember { mutableStateOf<String?>(null) }  // "save", "rename", "delete"

    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        FilterChip(selected = active == null, onClick = { vm.useProfile(null) }, label = { Text("Elegoo presets") }, enabled = !running)
        for (p in state.userProfiles) {
            FilterChip(selected = p.id == state.activeProfile, onClick = { vm.useProfile(p.id) }, label = { Text(p.name) }, enabled = !running)
        }
    }
    Text(
        when {
            active != null -> "Changes you make now are saved to \"${active.name}\"."
            state.changes.isEmpty() -> "Elegoo's presets as they come. Save a profile to keep a set of changes under a name."
            else -> "${state.changes.size} change${if (state.changes.size == 1) "" else "s"} on Elegoo's presets, not in a profile yet."
        },
        style = MaterialTheme.typography.bodySmall,
    )
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Button(onClick = { dialog = "save" }, enabled = !running) { Text(if (active == null) "Save as profile" else "Duplicate") }
        if (active != null) {
            OutlinedButton(onClick = { dialog = "rename" }, enabled = !running) { Text("Rename") }
            OutlinedButton(onClick = { onExport(active.id) }) { Text("Export") }
            OutlinedButton(onClick = { dialog = "delete" }, enabled = !running) { Text("Delete") }
        }
        OutlinedButton(onClick = onImport, enabled = !running) { Text("Import") }
    }

    when (dialog) {
        "save", "rename" -> {
            val material = vm.settings.materials.firstOrNull { it.first == vm.materialId(state) }?.second?.removePrefix("Generic ") ?: ""
            var name by remember {
                mutableStateOf(
                    if (dialog == "rename") active?.name.orEmpty()
                    else active?.let { "${it.name} copy" } ?: "My $material ${vm.profile(state).quality}"
                )
            }
            AlertDialog(
                onDismissRequest = { dialog = null },
                title = { Text(if (dialog == "rename") "Rename profile" else if (active == null) "Save as profile" else "Duplicate profile") },
                text = {
                    OutlinedTextField(value = name, onValueChange = { name = it.take(60) }, label = { Text("Name") }, singleLine = true)
                },
                confirmButton = {
                    TextButton(onClick = {
                        if (dialog == "rename") active?.let { vm.renameProfile(it.id, name) } else vm.saveAsProfile(name)
                        dialog = null
                    }, enabled = name.isNotBlank()) { Text(if (dialog == "rename") "Rename" else "Save") }
                },
                dismissButton = { TextButton(onClick = { dialog = null }) { Text("Cancel") } },
            )
        }
        "delete" -> AlertDialog(
            onDismissRequest = { dialog = null },
            title = { Text("Delete \"${active?.name}\"?") },
            text = { Text("The profile and its changes are removed from this device. Export it first if you want to keep a copy.") },
            confirmButton = { TextButton(onClick = { active?.let { vm.deleteProfile(it.id) }; dialog = null }) { Text("Delete") } },
            dismissButton = { TextButton(onClick = { dialog = null }) { Text("Keep") } },
        )
    }
}

/** Start and end G-code, editable (M9). Placeholders like {material_print_temperature} are filled in when slicing. */
@Composable
fun GcodeCard(state: UiState, vm: SliceViewModel) = Section("Start and end G-code") {
    val r = vm.resolver(state)
    val running = state.slice is SliceState.Running
    Text(
        "Sent before and after every print. Settings in braces are filled in when slicing, such as " +
            "{material_print_temperature_layer_0} or {material_bed_temperature}; simple sums like {machine_depth - 5} work too.",
        style = MaterialTheme.typography.bodySmall,
    )
    for ((key, label) in listOf("machine_start_gcode" to "Start G-code", "machine_end_gcode" to "End G-code")) {
        val current = Py.str(r.get(key))
        var text by remember(key, current) { mutableStateOf(current) }
        val changed = key in state.changes
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(label + if (changed) " •" else "", style = MaterialTheme.typography.labelLarge,
                fontWeight = if (changed) FontWeight.Bold else null, modifier = Modifier.weight(1f))
            if (changed) TextButton(onClick = { vm.setSetting(key, null) }, enabled = !running) { Text("Reset to Elegoo's") }
        }
        OutlinedTextField(
            value = text,
            onValueChange = { text = it },
            textStyle = TextStyle(fontFamily = FontFamily.Monospace, fontSize = MaterialTheme.typography.bodySmall.fontSize),
            enabled = !running,
            modifier = Modifier.fillMaxWidth().heightIn(min = 120.dp, max = 320.dp),
        )
        if (text != current) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = { vm.setSetting(key, text) }, enabled = !running) { Text("Apply") }
                TextButton(onClick = { text = current }) { Text("Undo edits") }
            }
        }
    }
}
