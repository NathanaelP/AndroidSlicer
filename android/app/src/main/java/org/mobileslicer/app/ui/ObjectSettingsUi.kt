// SPDX-License-Identifier: AGPL-3.0-or-later
package org.mobileslicer.app.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.AssistChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import org.mobileslicer.app.SliceState
import org.mobileslicer.app.SliceViewModel
import org.mobileslicer.app.UiState
import org.mobileslicer.app.scene.SceneObject
import org.mobileslicer.engine.settings.SettingsResolver
import java.util.Locale

/** Settings most often changed for one object; shown as quick picks. */
private val QUICK = listOf("infill_sparse_density", "wall_line_count", "top_layers", "bottom_layers", "infill_pattern", "support_enable")

/**
 * The selected object's own settings (M10): any of the settings Cura allows per object, on top of
 * the print settings for this object only. Changes are part of the scene, so Undo covers them.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ObjectSettings(o: SceneObject, state: UiState, vm: SliceViewModel) {
    val running = state.slice is SliceState.Running
    val catalog = vm.settings.catalog
    val perObject = remember(catalog) { listedSettings(catalog).filter { it.perMesh } }
    val r = vm.objectResolver(o, state)
    val target = SettingTarget(r, o.settings, { k, v -> vm.setObjectSetting(o.id, k, v) }) { key ->
        SettingsResolver(catalog, r.preset, state.changes + (o.settings - key)).get(key)
    }
    // Settings picked to edit (stay listed while this object is selected), plus those already changed.
    var picked by remember(o.id) { mutableStateOf(listOf<String>()) }
    var query by rememberSaveable(o.id) { mutableStateOf("") }

    HorizontalDivider()
    Text("Only for \"${o.name}\"", style = MaterialTheme.typography.titleSmall)
    Text(
        if (o.settings.isEmpty()) "This object prints with the print settings. Settings changed here apply to this object alone, such as more walls or denser infill."
        else "${o.settings.size} setting${if (o.settings.size == 1) "" else "s"} differ from the print settings for this object.",
        style = MaterialTheme.typography.bodySmall,
    )
    val shown = (o.settings.keys.toList() + picked).distinct().mapNotNull { catalog[it] }
    for (d in shown) SettingItem(d, target, running, indent = false, category = null)
    if (o.settings.isNotEmpty()) {
        TextButton(onClick = { o.settings.keys.forEach { vm.setObjectSetting(o.id, it, null) } }, enabled = !running) {
            Text("Use the print settings for everything")
        }
    }

    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        for (key in QUICK) {
            if (key in shown.map { it.key }) continue
            val d = catalog[key] ?: continue
            AssistChip(onClick = { picked = picked + key }, label = { Text(d.label) }, enabled = !running)
        }
    }
    OutlinedTextField(
        value = query,
        onValueChange = { query = it },
        label = { Text("Find a setting for this object") },
        singleLine = true,
        modifier = Modifier.fillMaxWidth(),
    )
    val q = query.trim().lowercase(Locale.ROOT)
    if (q.isNotEmpty()) {
        val matches = perObject.filter { d ->
            d.key !in shown.map { it.key } && (d.label.lowercase(Locale.ROOT).contains(q) || d.key.contains(q))
        }.take(12)
        if (matches.isEmpty()) Text("No per-object setting matches \"$query\".", style = MaterialTheme.typography.bodySmall)
        for (d in matches) {
            TextButton(onClick = { picked = picked + d.key; query = "" }) {
                Text("${d.label} · ${catalog.categories.firstOrNull { it.key == d.category }?.label ?: ""}", fontWeight = FontWeight.Normal)
            }
        }
    }
}

private val Int.dp get() = androidx.compose.ui.unit.Dp(this.toFloat())
