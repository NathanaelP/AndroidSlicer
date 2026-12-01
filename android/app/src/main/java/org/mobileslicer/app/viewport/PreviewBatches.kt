// SPDX-License-Identifier: AGPL-3.0-or-later
package org.mobileslicer.app.viewport

import org.mobileslicer.engine.GcodePreview
import org.mobileslicer.engine.MoveType
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * The preview's moves regrouped for drawing: by move type, then by layer, so each type's visible
 * layers are one contiguous range and one instanced draw.
 *
 * That lets the renderer skip what can't be seen. Inner walls and infill sit inside the outer
 * wall, under the layers above them, so on every layer but the top one shown they are hidden
 * whenever the outer wall and top/bottom skin are drawn. On a large job they are about half of
 * all moves (47% on a 743,000-move job), so skipping them roughly halves the work per frame.
 */
class PreviewBatches(
    /** Segment records in type-then-layer order, ready to upload. */
    val segments: ByteBuffer,
    /** starts[t * (layers + 1) + l]: index of type t's first move on layer l; l = layers is the end. */
    private val starts: IntArray,
    val layerCount: Int,
) {
    /** Index of type [t]'s first move on [layer], or its end when [layer] == layerCount. */
    fun start(t: Int, layer: Int): Int = starts[t * (layerCount + 1) + layer]

    /** One draw: [count] moves starting at index [first] (of [segments]). */
    data class Draw(val type: MoveType, val first: Int, val count: Int)

    /**
     * Draws for layers [from]..[to] of the types in [visible] (by ordinal). Hidden-inside types
     * (inner walls, infill) are drawn for the top layer only when the outer wall and skin are
     * shown and more than one layer is: they can't be seen below it.
     */
    fun draws(from: Int, to: Int, visible: BooleanArray, skipHidden: Boolean = true): List<Draw> {
        if (layerCount == 0) return emptyList()
        val lo = from.coerceIn(0, layerCount - 1)
        val hi = to.coerceIn(lo, layerCount - 1)
        val covered = skipHidden && visible[MoveType.WALL_OUTER.ordinal] && visible[MoveType.SKIN.ordinal] && hi > lo
        val out = ArrayList<Draw>()
        for (t in MoveType.entries) {
            if (!visible[t.ordinal]) continue
            val first = if (covered && t in HIDDEN_INSIDE) hi else lo
            val a = start(t.ordinal, first)
            val b = start(t.ordinal, hi + 1)
            if (b > a) out += Draw(t, a, b - a)
        }
        return out
    }

    companion object {
        val HIDDEN_INSIDE = setOf(MoveType.WALL_INNER)

        /** Regroups [data]'s moves (counting sort by type, then layer; order within a layer is kept). */
        fun of(data: GcodePreview): PreviewBatches {
            val types = MoveType.entries.size
            val layers = data.layers.size
            val stride = GcodePreview.SEGMENT_FLOATS
            val src = data.segments.duplicate().order(ByteOrder.nativeOrder()).asFloatBuffer()
            // Layer of each move from the layer ranges, type from the record itself.
            val counts = IntArray(types * (layers + 1))
            val layerOf = IntArray(data.segmentCount)
            for ((l, layer) in data.layers.withIndex()) {
                for (i in layer.firstSegment until layer.firstSegment + layer.segmentCount) layerOf[i] = l
            }
            fun typeOf(i: Int) = src.get(i * stride + 7).toInt().coerceIn(0, types - 1)
            for (i in 0 until data.segmentCount) counts[typeOf(i) * (layers + 1) + layerOf[i]]++
            // Prefix sums: starts in type-major order; the extra slot per type holds its end.
            val starts = IntArray(types * (layers + 1))
            var acc = 0
            for (t in 0 until types) {
                for (l in 0 until layers) {
                    starts[t * (layers + 1) + l] = acc
                    acc += counts[t * (layers + 1) + l]
                }
                starts[t * (layers + 1) + layers] = acc
            }
            val next = IntArray(types * (layers + 1)).also { System.arraycopy(starts, 0, it, 0, it.size) }
            val out = ByteBuffer.allocateDirect(data.segmentCount * GcodePreview.SEGMENT_BYTES).order(ByteOrder.nativeOrder())
            val dst = out.asFloatBuffer()
            val record = FloatArray(stride)
            for (i in 0 until data.segmentCount) {
                val slot = typeOf(i) * (layers + 1) + layerOf[i]
                src.position(i * stride); src.get(record)
                dst.position(next[slot]++ * stride); dst.put(record)
            }
            return PreviewBatches(out, starts, layers)
        }
    }
}
