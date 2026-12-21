// SPDX-License-Identifier: AGPL-3.0-or-later
package org.mobileslicer.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import org.mobileslicer.app.SliceState
import org.mobileslicer.app.SliceViewModel
import org.mobileslicer.app.UiState
import org.mobileslicer.engine.settings.Py
import org.mobileslicer.engine.settings.SettingsResolver
import kotlin.math.roundToInt

/** Quality preset plus the most used settings (M8 simple mode). Changed settings are marked and can be reset. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SettingsCard(state: UiState, vm: SliceViewModel) = Section("Print settings") {
    val p = vm.profile(state)
    val r = vm.resolver(state)
    val running = state.slice is SliceState.Running
    Text("${p.machine} · ${p.material} · applies to all objects (change one object's settings in its Selected card)", style = MaterialTheme.typography.bodySmall)

    Text("Material", style = MaterialTheme.typography.labelLarge)
    val material = vm.materialId(state)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        for ((key, name) in vm.settings.materials) {
            FilterChip(
                selected = key == material,
                onClick = { vm.selectMaterial(key) },
                label = { Text(name.removePrefix("Generic ")) },
                enabled = !running,
            )
        }
    }
    val temps = listOf("material_print_temperature", "material_print_temperature_layer_0", "material_bed_temperature", "material_bed_temperature_layer_0")
        .filter { it in state.changes }
    if (temps.isNotEmpty()) {
        Text(
            "Your changed temperatures apply to every material. Reset them to use each material's own.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.tertiary,
        )
    }

    Text("Quality", style = MaterialTheme.typography.labelLarge)
    val qualities = vm.qualityOptions(state)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        for (option in qualities) {
            FilterChip(
                selected = option.id == state.profileId,
                onClick = { vm.selectProfile(option.id) },
                label = { Text(option.name) },
                enabled = !running,
            )
        }
    }

    // Infill: a slider in 5% steps, applied when let go.
    SettingRow("infill_sparse_density", state, vm, r) {
        val current = Py.asDouble(r.get("infill_sparse_density")).toFloat()
        var dragging by remember(current) { mutableStateOf<Float?>(null) }
        val shown = dragging ?: current
        Text("${shown.roundToInt()}% · ${optionLabel(r, "infill_pattern")}", style = MaterialTheme.typography.bodySmall)
        Slider(
            value = shown.coerceIn(0f, 100f),
            onValueChange = { dragging = (it / 5f).roundToInt() * 5f },
            onValueChangeFinished = { dragging?.let { vm.setSetting("infill_sparse_density", it.toDouble()) }; dragging = null },
            valueRange = 0f..100f,
            steps = 19,
            enabled = !running,
        )
    }

    SettingRow("wall_line_count", state, vm, r) {
        val walls = (r.get("wall_line_count") as? Long) ?: 2L
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = { vm.setSetting("wall_line_count", walls - 1) }, enabled = !running && walls > 1) { Text("−") }
            Text("$walls", style = MaterialTheme.typography.titleMedium, modifier = Modifier.width(32.dp))
            OutlinedButton(onClick = { vm.setSetting("wall_line_count", walls + 1) }, enabled = !running && walls < 10) { Text("+") }
        }
    }

    SettingRow("support_enable", state, vm, r, trailing = {
        Switch(
            checked = Py.truthy(r.get("support_enable")),
            onCheckedChange = { vm.setSetting("support_enable", it) },
            enabled = !running,
        )
    }) {
        if (Py.truthy(r.get("support_enable"))) {
            Choices("support_structure", state, vm, r, running)
            Choices("support_type", state, vm, r, running)
        }
    }

    SettingRow("adhesion_type", state, vm, r) { Choices("adhesion_type", state, vm, r, running, showLabel = false) }

    SettingRow("z_seam_type", state, vm, r) {
        Choices("z_seam_type", state, vm, r, running, showLabel = false, rename = mapOf("back" to "Back", "sharpest_corner" to "Sharpest corner"))
    }

    FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        NumberSetting("material_print_temperature", "Nozzle", "°C", state, vm, r, running, Modifier.width(150.dp))
        NumberSetting("material_bed_temperature", "Bed", "°C", state, vm, r, running, Modifier.width(150.dp))
    }

    val changed = state.changes.size
    if (changed > 0) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                if (changed == 1) "1 setting changed from the preset" else "$changed settings changed from the preset",
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.weight(1f),
            )
            TextButton(onClick = vm::resetSettings, enabled = !running) { Text("Reset all") }
        }
    }
    Text(
        "From Cura 5.13's Elegoo Neptune 4 Pro profile. Changes are worked through Cura's own formulas, so settings that depend on them follow.",
        style = MaterialTheme.typography.bodySmall,
    )
}

/** A setting's label with a changed marker and Reset, its control, and any range problem. */
@Composable
private fun SettingRow(
    key: String,
    state: UiState,
    vm: SliceViewModel,
    r: SettingsResolver,
    trailing: @Composable () -> Unit = {},
    content: @Composable () -> Unit,
) {
    val def = vm.settings.catalog[key] ?: return
    val changed = key in state.changes
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (changed) {
                Box(Modifier.size(8.dp).background(MaterialTheme.colorScheme.primary, CircleShape))
                Box(Modifier.width(6.dp))
            }
            Text(
                def.label,
                style = MaterialTheme.typography.labelLarge,
                fontWeight = if (changed) FontWeight.Bold else null,
                modifier = Modifier.weight(1f),
            )
            if (changed) {
                TextButton(onClick = { vm.setSetting(key, null) }, enabled = state.slice !is SliceState.Running) {
                    Text("Reset to ${presetLabel(r, key)}")
                }
            }
            trailing()
        }
        content()
        r.check(key)?.let { c ->
            Text(
                "${def.label} is ${c.message}." + if (c.error) " Fix this to slice." else "",
                color = if (c.error) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.tertiary,
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }
}

/** An enum setting as chips; [rename] shortens Cura's labels. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Choices(
    key: String,
    state: UiState,
    vm: SliceViewModel,
    r: SettingsResolver,
    running: Boolean,
    showLabel: Boolean = true,
    rename: Map<String, String> = emptyMap(),
) {
    val def = vm.settings.catalog[key] ?: return
    val current = Py.str(r.get(key))
    if (showLabel) {
        Text(
            def.label + if (key in state.changes) " •" else "",
            style = MaterialTheme.typography.bodySmall,
            fontWeight = if (key in state.changes) FontWeight.Bold else null,
        )
    }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        for ((value, label) in def.options) {
            FilterChip(
                selected = value == current,
                onClick = { vm.setSetting(key, value) },
                label = { Text(rename[value] ?: label) },
                enabled = !running,
            )
        }
    }
}

/** A number typed in, applied on Done or when the field loses focus. */
@Composable
private fun NumberSetting(
    key: String,
    label: String,
    unit: String,
    state: UiState,
    vm: SliceViewModel,
    r: SettingsResolver,
    running: Boolean,
    modifier: Modifier,
) {
    val current = Py.str(r.get(key)).removeSuffix(".0")
    var text by remember(current) { mutableStateOf(current) }
    val changed = key in state.changes
    val commit = {
        if (text != current) {
            val v = vm.settings.catalog.parseUserValue(key, text)
            if (v != null) vm.setSetting(key, v) else text = current
        }
    }
    val check = r.check(key)
    OutlinedTextField(
        value = text,
        onValueChange = { text = it },
        label = { Text(if (changed) "$label •" else label) },
        suffix = { Text(unit) },
        singleLine = true,
        isError = check?.error == true,
        supportingText = when {
            check != null -> ({ Text(check.message) })
            changed -> ({ Text("Preset: ${presetLabel(r, key)}") })
            else -> null
        },
        enabled = !running,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal, imeAction = ImeAction.Done),
        keyboardActions = KeyboardActions(onDone = { commit() }),
        modifier = modifier.onFocusChanged { if (!it.isFocused) commit() },
    )
    if (changed) {
        TextButton(onClick = { vm.setSetting(key, null) }, enabled = !running) { Text("Reset ${label.lowercase()}") }
    }
}

/** The preset's value for [key], as shown to the user. */
private fun presetLabel(r: SettingsResolver, key: String): String {
    val v = r.withoutUser(key)
    return when {
        v is Boolean -> if (v) "on" else "off"
        r.catalog[key]?.type == "enum" -> optionLabel(r, key, Py.str(v))
        else -> Py.str(v).removeSuffix(".0") + (r.catalog[key]?.unit?.takeIf { it.isNotEmpty() }?.let { " $it" } ?: "")
    }
}

/** The label Cura shows for an enum value. */
private fun optionLabel(r: SettingsResolver, key: String, value: String = Py.str(r.get(key))): String =
    r.catalog[key]?.options?.firstOrNull { it.first == value }?.second ?: value
