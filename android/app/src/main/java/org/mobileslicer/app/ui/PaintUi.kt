// SPDX-License-Identifier: AGPL-3.0-or-later
package org.mobileslicer.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import org.mobileslicer.app.Brush
import org.mobileslicer.app.SliceState
import org.mobileslicer.app.SliceViewModel
import org.mobileslicer.app.UiState
import org.mobileslicer.app.scene.SceneObject
import java.util.Locale
import kotlin.math.roundToInt

/** Swatches matching the tints the viewport draws (ViewportRenderer's model shader). */
private fun swatch(b: Brush) = when (b) {
    Brush.BLOCK_SUPPORT -> Color(0xFFF2333F)
    Brush.FORCE_SUPPORT -> Color(0xFF3373FF)
    Brush.AVOID_SEAM -> Color(0xFFFFE026)
    Brush.PREFER_SEAM -> Color(0xFF40D959)
    Brush.ERASE -> Color(0xFFB0B0B0)
}

/** Painting on the selected object (M10): brushes, size, clear. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun PaintTools(o: SceneObject, state: UiState, vm: SliceViewModel) {
    val running = state.slice is SliceState.Running
    HorizontalDivider()
    Text("Paint", style = MaterialTheme.typography.titleSmall)
    val counts = o.paint?.let { p ->
        listOf(
            "blocked support" to (p.support?.count { it == org.mobileslicer.engine.PaintMaps.SUPPORT_BLOCK } ?: 0),
            "forced support" to (p.support?.count { it == org.mobileslicer.engine.PaintMaps.SUPPORT_FORCE } ?: 0),
            "seam avoided" to (p.seam?.count { it == org.mobileslicer.engine.PaintMaps.SEAM_AVOID } ?: 0),
            "seam preferred" to (p.seam?.count { it == org.mobileslicer.engine.PaintMaps.SEAM_PREFER } ?: 0),
        ).filter { it.second > 0 }
    }.orEmpty()
    if (!state.paintMode) {
        Text(
            if (counts.isEmpty()) "Paint where support must not go or must go, and where the seam should avoid or prefer. Support paint works when support is on (forced support works even when it's off)."
            else "Painted: " + counts.joinToString(" · ") { "%,d triangles %s".format(it.second, it.first) } + ".",
            style = MaterialTheme.typography.bodySmall,
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = { vm.setPaintMode(true) }, enabled = !running && state.busy == null) { Text("Paint") }
            if (o.paint != null) OutlinedButton(onClick = vm::clearPaint, enabled = !running) { Text("Clear paint") }
        }
        return
    }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        for (b in Brush.entries) {
            FilterChip(
                selected = state.brush == b,
                onClick = { vm.setBrush(b) },
                label = { Text(b.label) },
                leadingIcon = { Box(Modifier.size(12.dp).background(swatch(b), CircleShape)) },
            )
        }
    }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("Brush " + String.format(Locale.ROOT, if (state.brushMm < 1f) "%.1f mm" else "%.0f mm", state.brushMm),
            style = MaterialTheme.typography.bodyMedium)
        // Size on a square-root scale: fine control for small brushes.
        Slider(
            value = kotlin.math.sqrt(state.brushMm),
            onValueChange = { v -> vm.setBrushMm(((v * v) * 10f).roundToInt() / 10f) },
            valueRange = kotlin.math.sqrt(0.2f)..kotlin.math.sqrt(30f),
            modifier = Modifier.weight(1f),
        )
    }
    if (counts.isNotEmpty()) {
        Text("Painted: " + counts.joinToString(" · ") { "%,d %s".format(it.second, it.first) }, style = MaterialTheme.typography.bodySmall)
    }
    Text(
        "Each stroke is one Undo step. Paint is kept with the object (Duplicate copies it); Simplify, Fill holes and Split clear it, " +
            "because they change the triangles.",
        style = MaterialTheme.typography.bodySmall,
    )
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Button(onClick = { vm.setPaintMode(false) }) { Text("Done painting") }
        if (o.paint != null) OutlinedButton(onClick = vm::clearPaint, enabled = !running) { Text("Clear paint") }
    }
}
