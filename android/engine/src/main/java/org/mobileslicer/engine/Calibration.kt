// SPDX-License-Identifier: AGPL-3.0-or-later
package org.mobileslicer.engine

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import kotlin.math.floor
import kotlin.math.roundToInt

/** The calibration prints (M11). */
enum class CalibrationKind(val title: String, val unit: String) {
    TEMPERATURE("Temperature tower", "°C"),
    RETRACTION("Retraction test", "mm"),
    FLOW("Flow test", "%"),
    PRESSURE_ADVANCE("Pressure advance tower", ""),
}

/**
 * One calibration job: what's tested, the value for each segment (towers, bottom first) or each
 * piece (flow), and how tall each segment is.
 */
data class Calibration(val kind: CalibrationKind, val values: List<Double>, val segmentMm: Double = SEGMENT_MM) {
    val isTower get() = kind != CalibrationKind.FLOW

    /** Which segment a layer whose top is at [z] belongs to. */
    fun segmentAt(z: Double): Int = floor((z - 1e-6) / segmentMm).toInt().coerceIn(0, values.size - 1)

    /** A value as shown and as written to G-code. */
    fun label(v: Double): String = when (kind) {
        CalibrationKind.TEMPERATURE -> v.roundToInt().toString()
        CalibrationKind.FLOW -> v.roundToInt().toString()
        CalibrationKind.RETRACTION -> String.format(Locale.ROOT, "%.2f", v).trimEnd('0').trimEnd('.')
        CalibrationKind.PRESSURE_ADVANCE -> String.format(Locale.ROOT, "%.3f", v).trimEnd('0').trimEnd('.').ifEmpty { "0" }
    }

    companion object {
        const val SEGMENT_MM = 8.0

        /** Usual starting points, from the profile's current value. */
        fun suggested(kind: CalibrationKind, current: Double): Calibration = when (kind) {
            // Hottest at the bottom: 10 above to 15 below in 5-degree steps.
            CalibrationKind.TEMPERATURE -> Calibration(kind, (0 until 6).map { (Math.round(current / 5.0) * 5.0) + 10 - 5 * it })
            // Direct drive (the Neptune 4): 0.2 to 1.2 mm.
            CalibrationKind.RETRACTION -> Calibration(kind, (0 until 6).map { (2 + 2 * it) / 10.0 })
            CalibrationKind.FLOW -> Calibration(kind, listOf(90.0, 95.0, 100.0, 105.0, 110.0))
            // Klipper's guide for direct drive: 0 to 0.1.
            CalibrationKind.PRESSURE_ADVANCE -> Calibration(kind, (0 until 6).map { (2 * it) / 100.0 }, 5.0)
        }
    }
}

/**
 * Builds the models and G-code changes for calibration prints, and turns the user's pick back
 * into profile changes. Only plain G-code is added, except pressure advance, which needs
 * Klipper's SET_PRESSURE_ADVANCE (check the printer has it: see Moonraker.gcodeHelp).
 */
object Calibrations {
    /** The models: one tower, or one cube per flow value. Each STL is in its own model coordinates. */
    fun models(c: Calibration, dir: File): List<File> {
        dir.mkdirs()
        val h = c.segmentMm.toFloat()
        return when (c.kind) {
            CalibrationKind.TEMPERATURE -> listOf(File(dir, "temperature-tower.stl").also { f ->
                // Each segment: a plate, two pillars and a 14 mm bridge between them.
                val boxes = ArrayList<FloatArray>()
                for (k in c.values.indices) {
                    val z = k * h
                    boxes += floatArrayOf(0f, 0f, z, 24f, 10f, z + 1f)
                    boxes += floatArrayOf(0f, 0f, z + 1f, 5f, 10f, z + h - 1.5f)
                    boxes += floatArrayOf(19f, 0f, z + 1f, 24f, 10f, z + h - 1.5f)
                    boxes += floatArrayOf(0f, 0f, z + h - 1.5f, 24f, 10f, z + h)
                }
                writeBoxes(f, boxes)
            })
            CalibrationKind.RETRACTION -> listOf(File(dir, "retraction-test.stl").also { f ->
                // Two 6 mm pillars 24 mm apart on a thin base; a narrow ring marks each segment's top.
                val boxes = ArrayList<FloatArray>()
                boxes += floatArrayOf(0f, 0f, 0f, 36f, 6f, 0.6f)
                for (k in c.values.indices) for (x0 in listOf(0f, 30f)) {
                    val z = k * h + if (k == 0) 0.6f else 0f
                    val top = (k + 1) * h
                    boxes += floatArrayOf(x0, 0f, z, x0 + 6f, 6f, top - 0.6f)
                    boxes += floatArrayOf(x0 + 0.5f, 0.5f, top - 0.6f, x0 + 5.5f, 5.5f, top)
                }
                writeBoxes(f, boxes)
            })
            CalibrationKind.FLOW -> c.values.indices.map { i ->
                File(dir, "flow-$i.stl").also { writeBoxes(it, listOf(floatArrayOf(0f, 0f, 0f, 18f, 18f, 3f))) }
            }
            CalibrationKind.PRESSURE_ADVANCE -> listOf(File(dir, "pressure-advance-tower.stl").also { f ->
                writeBoxes(f, listOf(floatArrayOf(0f, 0f, 0f, 40f, 40f, (c.values.size * c.segmentMm).toFloat())))
            })
        }
    }

    /** Print settings for the whole job, on top of the user's. */
    fun jobChanges(c: Calibration): Map<String, Any?> = when (c.kind) {
        // Plain relative E moves, so each retraction can be set per segment.
        CalibrationKind.RETRACTION -> mapOf("relative_extrusion" to true, "retraction_hop_enabled" to false, "adhesion_type" to "skirt")
        // Klipper's pressure-advance tower: one wall, no infill or top, a fast outer wall.
        CalibrationKind.PRESSURE_ADVANCE -> mapOf(
            "wall_line_count" to 1L, "infill_sparse_density" to 0.0, "top_layers" to 0L, "bottom_layers" to 1L,
            "speed_wall_0" to 100.0, "speed_wall_x" to 100.0, "adhesion_type" to "skirt",
        )
        CalibrationKind.TEMPERATURE -> mapOf("adhesion_type" to "skirt")
        CalibrationKind.FLOW -> mapOf("adhesion_type" to "skirt", "top_layers" to 4L)
    }

    /** Settings for piece [i] (flow: its flow rate). */
    fun objectChanges(c: Calibration, i: Int): Map<String, Any?> =
        if (c.kind == CalibrationKind.FLOW) mapOf("material_flow" to c.values[i]) else emptyMap()

    /**
     * Rewrites [gcode] in place: at the first layer of each segment, sets that segment's value.
     * Layer tops are worked out from [firstLayerMm] and [layerMm]. Temperature also replaces the
     * engine's own M104/M109 after the first layer; retraction rewrites the relative E-only moves.
     * Returns the layer each segment starts on.
     */
    fun postProcess(gcode: File, c: Calibration, firstLayerMm: Double, layerMm: Double): List<Int> {
        if (!c.isTower) return emptyList()
        val starts = ArrayList<Int>()
        // The end G-code follows the last layer's time stamp; it is left as it is.
        var lastStamp = -1
        gcode.bufferedReader().useLines { lines -> lines.forEachIndexed { i, l -> if (l.startsWith(";TIME_ELAPSED:")) lastStamp = i } }
        var lineNo = -1
        val tmp = File(gcode.parentFile, gcode.name + ".cal")
        var layer = -1
        var segment = -1
        var inPrint = false
        var retracted = false
        gcode.bufferedReader().use { input ->
            tmp.bufferedWriter().use { out ->
                while (true) {
                    val line = input.readLine() ?: break
                    lineNo++
                    if (lineNo > lastStamp && lastStamp >= 0) inPrint = false
                    if (line.startsWith(";LAYER:")) {
                        layer = line.substring(7).trim().toIntOrNull() ?: layer
                        inPrint = true
                        val z = firstLayerMm + layer * layerMm
                        val seg = c.segmentAt(z)
                        out.write(line); out.newLine()
                        val changed = seg != segment
                        if (changed) {
                            segment = seg
                            starts += layer
                            val v = c.values[seg]
                            out.write(";CALIBRATION ${c.kind.name} segment ${seg + 1} of ${c.values.size}: ${c.label(v)}${c.kind.unit}"); out.newLine()
                            if (c.kind == CalibrationKind.PRESSURE_ADVANCE) { out.write("SET_PRESSURE_ADVANCE ADVANCE=${c.label(v)}"); out.newLine() }
                        }
                        // The first layer keeps its own (hotter) temperature; from layer 1 each segment sets its own.
                        if (c.kind == CalibrationKind.TEMPERATURE && layer > 0 && (changed || layer == 1)) {
                            out.write("M104 S${c.label(c.values[segment])}"); out.newLine()
                        }
                        continue
                    }
                    var out2 = line
                    if (inPrint && segment >= 0) {
                        when (c.kind) {
                            CalibrationKind.TEMPERATURE -> if (layer > 0 && (line.startsWith("M104 S") || line.startsWith("M109 S"))) {
                                out2 = line.substring(0, 6) + c.label(c.values[segment])
                            }
                            CalibrationKind.RETRACTION -> {
                                val e = eOnlyMove(line)
                                if (e != null) {
                                    val r = c.values[segment]
                                    if (e < 0) { out2 = replaceE(line, -r); retracted = true }
                                    else if (retracted) { out2 = replaceE(line, r); retracted = false }
                                }
                            }
                            else -> {}
                        }
                    }
                    out.write(out2); out.newLine()
                }
            }
        }
        if (!tmp.renameTo(gcode)) { tmp.copyTo(gcode, overwrite = true); tmp.delete() }
        return starts
    }

    /** The E of a G1 move with only F and E (a retract or unretract), else null. */
    private fun eOnlyMove(line: String): Double? {
        if (!line.startsWith("G1 ") && !line.startsWith("G0 ")) return null
        var e: Double? = null
        for (w in line.substringBefore(';').trim().split(' ').drop(1)) {
            if (w.isEmpty()) continue
            when (w[0]) {
                'E' -> e = w.substring(1).toDoubleOrNull()
                'F' -> {}
                else -> return null
            }
        }
        return e
    }

    private fun replaceE(line: String, e: Double): String =
        line.substringBefore(';').trim().split(' ').joinToString(" ") { w ->
            if (w.startsWith("E")) "E" + String.format(Locale.ROOT, "%.5f", e).trimEnd('0').trimEnd('.') else w
        }

    /**
     * The profile changes for the user's pick [value]. Pressure advance isn't a Cura setting, so it
     * goes into the start G-code ([startGcode] is the current template), replacing an earlier one.
     */
    fun resultChanges(c: Calibration, value: Double, startGcode: String): Map<String, Any?> = when (c.kind) {
        CalibrationKind.TEMPERATURE -> mapOf("material_print_temperature" to value)
        CalibrationKind.RETRACTION -> mapOf("retraction_amount" to value)
        CalibrationKind.FLOW -> mapOf("material_flow" to value)
        CalibrationKind.PRESSURE_ADVANCE -> {
            val line = "SET_PRESSURE_ADVANCE ADVANCE=${c.label(value)} ; MobileSlicer calibration"
            val kept = startGcode.lines().filterNot { it.trimStart().startsWith("SET_PRESSURE_ADVANCE") }
            mapOf("machine_start_gcode" to (kept + line).joinToString("\n"))
        }
    }

    /** Axis-aligned boxes (min x, y, z, max x, y, z) as one STL; touching boxes are merged by the engine. */
    fun writeBoxes(f: File, boxes: List<FloatArray>) {
        val tris = ArrayList<FloatArray>()
        for (b in boxes) {
            val (x0, y0, z0) = Triple(b[0], b[1], b[2]); val (x1, y1, z1) = Triple(b[3], b[4], b[5])
            val v = arrayOf(
                floatArrayOf(x0, y0, z0), floatArrayOf(x1, y0, z0), floatArrayOf(x1, y1, z0), floatArrayOf(x0, y1, z0),
                floatArrayOf(x0, y0, z1), floatArrayOf(x1, y0, z1), floatArrayOf(x1, y1, z1), floatArrayOf(x0, y1, z1),
            )
            val quads = arrayOf(intArrayOf(0, 3, 2, 1), intArrayOf(4, 5, 6, 7), intArrayOf(0, 1, 5, 4), intArrayOf(1, 2, 6, 5), intArrayOf(2, 3, 7, 6), intArrayOf(3, 0, 4, 7))
            for (q in quads) {
                tris += floatArrayOf(*v[q[0]], *v[q[1]], *v[q[2]])
                tris += floatArrayOf(*v[q[0]], *v[q[2]], *v[q[3]])
            }
        }
        val buf = ByteBuffer.allocate(84 + 50 * tris.size).order(ByteOrder.LITTLE_ENDIAN)
        buf.position(80); buf.putInt(tris.size)
        for (t in tris) {
            repeat(3) { buf.putFloat(0f) }
            for (x in t) buf.putFloat(x)
            buf.putShort(0)
        }
        f.writeBytes(buf.array())
    }
}
