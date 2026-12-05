// SPDX-License-Identifier: AGPL-3.0-or-later
package org.mobileslicer.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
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
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import org.mobileslicer.app.SliceState
import org.mobileslicer.app.SliceViewModel
import org.mobileslicer.app.UiState
import org.mobileslicer.engine.settings.Py
import org.mobileslicer.engine.settings.SettingDef
import org.mobileslicer.engine.settings.SettingsCatalog
import org.mobileslicer.engine.settings.SettingsResolver
import java.util.Locale

/** Categories that don't belong in the list: the printer itself, a second extruder, the engine's command line, UltiMaker reporting. */
private val HIDDEN_CATEGORIES = setOf("machine_settings", "dual", "command_line_settings", "ppr")

/** Types the list can edit; lists, extruder choices and file paths aren't. */
private val EDITABLE_TYPES = setOf("float", "int", "bool", "enum")

/** The settings the full list offers, in Cura's order. */
fun listedSettings(catalog: SettingsCatalog): List<SettingDef> = catalog.settings.values.filter { d ->
    d.category !in HIDDEN_CATEGORIES && d.type in EDITABLE_TYPES &&
        // Settings Cura never shows (enabled is plainly false).
        !(d.enabled is org.mobileslicer.engine.settings.Node.Const && !Py.truthy((d.enabled as org.mobileslicer.engine.settings.Node.Const).value))
}

/**
 * Every setting, by Cura's categories, with search (M8 custom mode). Settings Cura would hide
 * in this situation (their "enabled" formula is false) are left out unless changed.
 */
@Composable
fun AllSettingsCard(state: UiState, vm: SliceViewModel) = Section("All settings") {
    val catalog = vm.settings.catalog
    val r = vm.resolver(state)
    val running = state.slice is SliceState.Running
    val all = remember(catalog) { listedSettings(catalog) }
    var query by rememberSaveable { mutableStateOf("") }
    var changedOnly by rememberSaveable { mutableStateOf(false) }
    var open by rememberSaveable { mutableStateOf("") }  // the open category's key

    OutlinedTextField(
        value = query,
        onValueChange = { query = it },
        label = { Text("Search settings") },
        placeholder = { Text("e.g. retraction, ironing, z hop") },
        singleLine = true,
        trailingIcon = { if (query.isNotEmpty()) TextButton(onClick = { query = "" }) { Text("Clear") } },
        modifier = Modifier.fillMaxWidth(),
    )
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        FilterChip(selected = changedOnly, onClick = { changedOnly = !changedOnly }, label = { Text("Changed only (${state.changes.size})") })
        if (state.changes.isNotEmpty()) TextButton(onClick = vm::resetSettings, enabled = !running) { Text("Reset all") }
    }

    fun visible(d: SettingDef) = d.key in state.changes || (!changedOnly && r.enabled(d.key))
    val q = query.trim().lowercase(Locale.ROOT)
    if (q.isNotEmpty() || changedOnly) {
        // A flat list of matches, each with its category.
        val matches = all.filter { d ->
            visible(d) && (q.isEmpty() || d.label.lowercase(Locale.ROOT).contains(q) || d.key.contains(q) ||
                d.description.lowercase(Locale.ROOT).contains(q))
        }
        // Label matches first.
        val sorted = matches.sortedBy { if (it.label.lowercase(Locale.ROOT).contains(q)) 0 else 1 }
        if (sorted.isEmpty()) Text(if (changedOnly && q.isEmpty()) "No settings changed." else "No settings match \"$query\".")
        val shown = sorted.take(MAX_RESULTS)
        val target = globalTarget(state, vm)
        for (d in shown) {
            SettingItem(d, target, running, indent = false, category = catalog.categories.firstOrNull { it.key == d.category }?.label)
        }
        if (sorted.size > shown.size) Text("…and ${sorted.size - shown.size} more. Type more of the name to narrow it down.", style = MaterialTheme.typography.bodySmall)
        return@Section
    }

    for (cat in catalog.categories) {
        if (cat.key in HIDDEN_CATEGORIES) continue
        val items = all.filter { it.category == cat.key }
        if (items.isEmpty()) continue
        val changed = items.count { it.key in state.changes }
        val isOpen = open == cat.key
        HorizontalDivider()
        Row(
            Modifier.fillMaxWidth().clickable { open = if (isOpen) "" else cat.key }.padding(vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(cat.label, style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
            if (changed > 0) Text("$changed changed  ", color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.bodySmall)
            Text(if (isOpen) "▲" else "▼", style = MaterialTheme.typography.bodySmall)
        }
        if (isOpen) {
            val target = globalTarget(state, vm)
            for (d in items) if (visible(d)) SettingItem(d, target, running, indent = true, category = null)
        }
    }
}

private const val MAX_RESULTS = 60

/**
 * Where an edited setting goes: the print settings, or one object's own settings (M10).
 * [changes] are the changes made at this level, [base] gives a setting's value without them.
 */
class SettingTarget(
    val r: SettingsResolver,
    val changes: Map<String, Any?>,
    val set: (String, Any?) -> Unit,
    val base: (String) -> Any?,
)

fun globalTarget(state: UiState, vm: SliceViewModel): SettingTarget {
    val r = vm.resolver(state)
    return SettingTarget(r, state.changes, vm::setSetting) { r.withoutUser(it) }
}

/** One setting: label (tap for Cura's description), its editor, changed marker, reset and range note. */
@Composable
fun SettingItem(
    d: SettingDef,
    t: SettingTarget,
    running: Boolean,
    indent: Boolean,
    category: String?,
) {
    val r = t.r
    val changed = d.key in t.changes
    var showInfo by remember(d.key) { mutableStateOf(false) }
    val check = r.check(d.key)
    Column(
        Modifier.fillMaxWidth().padding(start = if (indent) (12 * d.depth).dp else 0.dp, top = 4.dp, bottom = 4.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (changed) {
                Box(Modifier.size(8.dp).background(MaterialTheme.colorScheme.primary, CircleShape))
                Box(Modifier.width(6.dp))
            }
            Column(Modifier.weight(1f).clickable { showInfo = !showInfo }) {
                if (category != null) Text(category, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text(d.label, style = MaterialTheme.typography.bodyMedium, fontWeight = if (changed) FontWeight.Bold else null)
                if (!r.enabled(d.key)) Text("Not used with the current settings", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Editor(d, t, running)
        }
        if (showInfo && d.description.isNotEmpty()) {
            Text(d.description, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (changed) {
            TextButton(onClick = { t.set(d.key, null) }, enabled = !running) { Text("Reset to ${display(d, t.base(d.key), r)}") }
        }
        if (check != null) {
            Text(
                "${if (check.error) "Can't slice: " else ""}${check.message}${if (d.unit.isNotEmpty()) " ${d.unit}" else ""}.",
                color = if (check.error) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.tertiary,
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }
}

@Composable
private fun Editor(d: SettingDef, t: SettingTarget, running: Boolean) {
    val r = t.r
    val value = r.get(d.key)
    when (d.type) {
        "bool" -> Switch(checked = Py.truthy(value), onCheckedChange = { t.set(d.key, it) }, enabled = !running)
        "enum" -> {
            var expanded by remember { mutableStateOf(false) }
            Box {
                OutlinedButton(onClick = { expanded = true }, enabled = !running) { Text(display(d, value, r)) }
                DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                    for ((v, label) in d.options) {
                        DropdownMenuItem(
                            text = { Text(label, fontWeight = if (v == Py.str(value)) FontWeight.Bold else null) },
                            onClick = { expanded = false; t.set(d.key, v) },
                        )
                    }
                }
            }
        }
        else -> {
            val current = number(value)
            var text by remember(d.key, current) { mutableStateOf(current) }
            val commit = {
                if (text != current) {
                    val v = r.catalog.parseUserValue(d.key, text)
                    if (v != null) t.set(d.key, v) else text = current
                }
            }
            OutlinedTextField(
                value = text,
                onValueChange = { text = it },
                suffix = { if (d.unit.isNotEmpty()) Text(d.unit) },
                singleLine = true,
                isError = r.check(d.key)?.error == true,
                enabled = !running,
                keyboardOptions = KeyboardOptions(
                    keyboardType = if (d.type == "int") KeyboardType.Number else KeyboardType.Decimal,
                    imeAction = ImeAction.Done,
                ),
                keyboardActions = KeyboardActions(onDone = { commit() }),
                modifier = Modifier.width(150.dp).onFocusChanged { if (!it.isFocused) commit() },
            )
        }
    }
}

/** A value as shown: enum labels, on/off, numbers to six significant digits. */
private fun display(d: SettingDef, v: Any?, r: SettingsResolver): String = when {
    v is Boolean -> if (v) "on" else "off"
    d.type == "enum" -> d.options.firstOrNull { it.first == Py.str(v) }?.second ?: Py.str(v)
    else -> number(v) + if (d.unit.isNotEmpty()) " ${d.unit}" else ""
}

private fun number(v: Any?): String = when (v) {
    is Double -> Py.g(v)
    else -> Py.str(v)
}
