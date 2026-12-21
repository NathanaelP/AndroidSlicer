// SPDX-License-Identifier: AGPL-3.0-or-later
package org.mobileslicer.app.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.KeyboardOptions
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
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import org.mobileslicer.app.SliceState
import org.mobileslicer.app.SliceViewModel
import org.mobileslicer.app.UiState
import org.mobileslicer.app.printer.Link
import org.mobileslicer.app.printer.PrinterUiState
import org.mobileslicer.engine.Calibration
import org.mobileslicer.engine.CalibrationKind
import java.util.Locale

private fun what(kind: CalibrationKind) = when (kind) {
    CalibrationKind.TEMPERATURE -> "A tower with a bridge and pillars per segment, each printed at its own nozzle temperature, hottest at the bottom. Pick the segment with the cleanest bridge, least stringing and good layer bonding."
    CalibrationKind.RETRACTION -> "Two pillars, so the nozzle travels between them every layer; each segment retracts by its own distance. Pick the lowest segment with no strings between the pillars."
    CalibrationKind.FLOW -> "Five flat squares, each with its own flow. Pick the one whose top surface is smooth and closed, with no ridges or gaps."
    CalibrationKind.PRESSURE_ADVANCE -> "A thin-walled square tower printed fast; each segment sets Klipper's pressure advance. Pick the segment whose corners are sharpest without bulges or gaps."
}

/** Calibration prints (M11): set one up, slice and print it, then use the best segment's value. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun CalibrationCard(state: UiState, vm: SliceViewModel, printer: PrinterUiState) = Section("Calibrate") {
    val running = state.slice is SliceState.Running
    val active = state.calibration
    if (active != null) {
        Text(active.kind.title, style = MaterialTheme.typography.titleSmall)
        Text(
            "Slice and print it, then tap the value that printed best. It goes into the print settings" +
                (state.userProfiles.firstOrNull { it.id == state.activeProfile }?.let { " of \"${it.name}\"" } ?: "") + ".",
            style = MaterialTheme.typography.bodySmall,
        )
        if (active.kind == CalibrationKind.PRESSURE_ADVANCE) PaCheck(printer)
        for ((i, v) in active.values.withIndex()) {
            val where = if (active.isTower) {
                val z0 = i * active.segmentMm; val z1 = z0 + active.segmentMm
                "Segment ${i + 1}${if (i == 0) " (bottom)" else if (i == active.values.lastIndex) " (top)" else ""}, " +
                    String.format(Locale.ROOT, "%.0f–%.0f mm", z0, z1)
            } else "Square ${i + 1} from the left"
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("$where: ${active.label(v)}${if (active.kind.unit.isEmpty()) "" else " ${active.kind.unit}"}",
                    modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                TextButton(onClick = { vm.applyCalibration(i) }, enabled = !running) { Text("Use this") }
            }
        }
        Text(
            when (active.kind) {
                CalibrationKind.RETRACTION -> "For this print only: relative extrusion, no Z hop, a skirt instead of the brim."
                CalibrationKind.PRESSURE_ADVANCE -> "For this print only: one wall, no infill or top, outer wall at 100 mm/s, a skirt. Klipper keeps the last value until it restarts."
                CalibrationKind.FLOW -> "For this print only: 4 top layers and a skirt. Each square's flow is one of its own settings."
                CalibrationKind.TEMPERATURE -> "For this print only: a skirt instead of the brim. The first layer keeps its usual temperature."
            },
            style = MaterialTheme.typography.bodySmall,
        )
        OutlinedButton(onClick = vm::endCalibration, enabled = !running) { Text("End calibration") }
        return@Section
    }

    var kind by remember { mutableStateOf<CalibrationKind?>(null) }
    Text("Print a test to find the best value for your filament and printer, then use it with one tap.", style = MaterialTheme.typography.bodySmall)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        for (k in CalibrationKind.entries) FilterChip(selected = kind == k, onClick = { kind = if (kind == k) null else k }, label = { Text(k.title) })
    }
    val k = kind ?: return@Section
    val suggested = remember(k, state.profileId, state.changes) { Calibration.suggested(k, vm.calibrationCurrent(k, state)) }
    var startText by remember(suggested) { mutableStateOf(suggested.label(suggested.values.first())) }
    var stepText by remember(suggested) { mutableStateOf(suggested.label(suggested.values[1] - suggested.values[0])) }
    Text(what(k), style = MaterialTheme.typography.bodySmall)
    if (k == CalibrationKind.PRESSURE_ADVANCE) PaCheck(printer)
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        OutlinedTextField(startText, { startText = it }, label = { Text(if (k == CalibrationKind.FLOW) "First" else "Bottom") },
            singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal), modifier = Modifier.width(140.dp))
        OutlinedTextField(stepText, { stepText = it }, label = { Text("Step") },
            singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal), modifier = Modifier.width(140.dp))
    }
    val start = startText.replace(',', '.').toDoubleOrNull()
    val step = stepText.replace(',', '.').toDoubleOrNull()
    val c = if (start != null && step != null) suggested.copy(values = suggested.values.indices.map { start + step * it }.map { Math.round(it * 1000) / 1000.0 }) else null
    val bad = c == null || when (k) {
        CalibrationKind.TEMPERATURE -> c.values.any { it < 150 || it > 300 }
        CalibrationKind.RETRACTION -> c.values.any { it < 0 || it > 10 }
        CalibrationKind.FLOW -> c.values.any { it < 50 || it > 150 }
        CalibrationKind.PRESSURE_ADVANCE -> c.values.any { it < 0 || it > 2 }
    }
    if (c != null) Text("Values: " + c.values.joinToString(", ") { c.label(it) } + if (k.unit.isEmpty()) "" else " ${k.unit}",
        style = MaterialTheme.typography.bodySmall, color = if (bad) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface)
    if (state.scene.objects.isNotEmpty()) Text("This replaces the models on the bed; Undo brings them back.", style = MaterialTheme.typography.bodySmall)
    Button(onClick = { c?.let(vm::startCalibration) }, enabled = !running && !bad && state.busy == null) { Text("Put it on the bed") }
}

@Composable
private fun PaCheck(printer: PrinterUiState) {
    val online = printer.link is Link.Online
    val cmds = printer.commands
    val (text, ok) = when {
        !online -> "Connect the printer (Printer card) to check it supports SET_PRESSURE_ADVANCE. Klipper does; this sends nothing to the printer now." to null
        cmds == null -> "Couldn't read the printer's command list to check SET_PRESSURE_ADVANCE." to null
        "SET_PRESSURE_ADVANCE" in cmds -> "This printer supports SET_PRESSURE_ADVANCE." to true
        else -> "This printer doesn't list SET_PRESSURE_ADVANCE, so this test won't change anything on it." to false
    }
    Text(text, style = MaterialTheme.typography.bodySmall,
        color = when (ok) { true -> MaterialTheme.colorScheme.primary; false -> MaterialTheme.colorScheme.error; null -> MaterialTheme.colorScheme.onSurfaceVariant })
}
