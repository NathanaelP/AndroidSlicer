// SPDX-License-Identifier: AGPL-3.0-or-later
package org.mobileslicer.app.viewport

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mobileslicer.engine.GcodePreview
import org.mobileslicer.engine.MoveType
import java.io.File
import java.nio.ByteOrder

class PreviewBatchesTest {
    private val data = GcodePreview.read(File("../engine/src/test/resources/cube20-normal.gcode"), 1.75f)
    private val batches = PreviewBatches.of(data)
    private val all = BooleanArray(MoveType.entries.size) { true }

    private fun records(buf: java.nio.ByteBuffer, n: Int): List<List<Float>> {
        val f = buf.duplicate().order(ByteOrder.nativeOrder()).asFloatBuffer()
        return List(n) { i -> List(GcodePreview.SEGMENT_FLOATS) { f.get(i * GcodePreview.SEGMENT_FLOATS + it) } }
    }

    @Test fun regroupsEveryMoveOnceByTypeThenLayer() {
        val before = records(data.segments, data.segmentCount)
        val after = records(batches.segments, data.segmentCount)
        assertEquals(before.sortedBy { it.toString() }, after.sortedBy { it.toString() })
        // Each (type, layer) range holds exactly that type on that layer.
        for (t in MoveType.entries) for (l in data.layers.indices) {
            for (i in batches.start(t.ordinal, l) until batches.start(t.ordinal, l + 1)) {
                assertEquals(t.ordinal.toFloat(), after[i][7])
                assertEquals(data.layers[l].z, after[i][4], 1e-4f)
            }
        }
    }

    @Test fun skipsInnerWallsBelowTheTopLayerOnly() {
        val top = data.layers.lastIndex
        val full = batches.draws(0, top, all, skipHidden = false).sumOf { it.count }
        assertEquals(data.segmentCount, full)
        val draws = batches.draws(0, top, all)
        val inner = draws.single { it.type == MoveType.WALL_INNER }
        assertEquals(batches.start(MoveType.WALL_INNER.ordinal, top), inner.first)
        // Infill is still drawn on every layer: it shows through the top layer's gaps.
        assertEquals(batches.start(MoveType.FILL.ordinal, 0), draws.single { it.type == MoveType.FILL }.first)
        // Not skipped when the outer wall is hidden, or for a single layer.
        val noOuter = all.copyOf().also { it[MoveType.WALL_OUTER.ordinal] = false }
        assertEquals(batches.start(MoveType.WALL_INNER.ordinal, 0), batches.draws(0, top, noOuter).single { it.type == MoveType.WALL_INNER }.first)
        assertTrue(batches.draws(40, 40, all).sumOf { it.count } == data.layers[40].segmentCount)
    }
}
