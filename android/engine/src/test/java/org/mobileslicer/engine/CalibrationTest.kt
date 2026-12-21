// SPDX-License-Identifier: AGPL-3.0-or-later
package org.mobileslicer.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.mobileslicer.engine.settings.Py
import org.mobileslicer.engine.settings.SettingsCatalog
import org.mobileslicer.engine.settings.SettingsResolver
import java.io.File

/**
 * M11 exit test on a desktop: each calibration job is sliced with the desktop engine through the
 * app's own command line, post-processed, and checked; each pick maps back to a profile that works.
 */
class CalibrationTest {
    private val catalog = SettingsCatalog.parse(File("src/main/assets/settings/elegoo_neptune_4pro.json").readText())
    private val preset = catalog.preset("normal", "pla")!!
    private val work = File(System.getenv("WORK") ?: "${System.getProperty("user.home")}/mobileslicer-build")
    private val engine = File(work, "host/bin/CuraEngine")
    private val defs = File(work, "src/cura/resources/definitions")
    private val dir = File("build/m11").apply { mkdirs() }

    private fun box(f: File): FloatArray {
        val b = java.nio.ByteBuffer.wrap(f.readBytes()).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        val n = b.getInt(80)
        val out = floatArrayOf(Float.MAX_VALUE, Float.MAX_VALUE, Float.MAX_VALUE, -Float.MAX_VALUE, -Float.MAX_VALUE, -Float.MAX_VALUE)
        for (t in 0 until n) for (v in 0 until 3) for (k in 0 until 3) {
            val x = b.getFloat(84 + 50 * t + 12 + 12 * v + 4 * k)
            out[k] = minOf(out[k], x); out[k + 3] = maxOf(out[k + 3], x)
        }
        return out
    }

    private fun slice(c: Calibration): Pair<File, List<Int>> {
        val global = SettingsResolver(catalog, preset, Calibrations.jobChanges(c))
        val profile = global.profile()
        val models = Calibrations.models(c, File(dir, c.kind.name.lowercase()))
        val objects = models.mapIndexed { i, f ->
            PlacedObject(f, Transform(), 117.5f + (i - (models.size - 1) / 2f) * 30f, 115f,
                SettingsResolver.meshOverrides(global, Calibrations.objectChanges(c, i)))
        }
        val out = File(dir, "${c.kind.name.lowercase()}.gcode")
        val p = ProcessBuilder(EngineRunner.buildCommand(engine, defs, profile, objects, out))
            .redirectErrorStream(true).redirectOutput(File(dir, "${c.kind.name.lowercase()}.log")).start()
        assertEquals(0, p.waitFor())
        val starts = Calibrations.postProcess(out, c, profile.float("layer_height_0")!!.toDouble(), profile.float("layer_height")!!.toDouble())
        return out to starts
    }

    /** Lines between ;LAYER:[from] and ;LAYER:[to]. */
    private fun layers(g: File, from: Int, to: Int): List<String> {
        val out = ArrayList<String>(); var on = false
        val all = g.readLines()
        // Up to the end of the print: the end G-code follows the last layer's time stamp.
        val end = all.indexOfLast { it.startsWith(";TIME_ELAPSED:") }
        for (l in all.subList(0, end + 1)) {
            if (l == ";LAYER:$from") on = true
            if (l == ";LAYER:$to") on = false
            if (on) out += l
        }
        return out
    }

    @Test fun temperatureTower() {
        assumeTrue(engine.canExecute() && defs.isDirectory)
        val c = Calibration.suggested(CalibrationKind.TEMPERATURE, 200.0)
        assertEquals(listOf(210.0, 205.0, 200.0, 195.0, 190.0, 185.0), c.values)
        val (g, starts) = slice(c)
        assertEquals(6, starts.size)
        // Each segment's layers run at its temperature; nothing else sets the nozzle mid-print.
        for (k in 1 until 6) {
            val seg = layers(g, starts[k], if (k + 1 < 6) starts[k + 1] else 99999)
            val temps = seg.filter { it.startsWith("M104") || it.startsWith("M109") }.map { it.substring(6).trim().toDouble() }.toSet()
            assertEquals("segment $k", setOf(c.values[k]), temps)
        }
        val seg0 = layers(g, 1, starts[1]).filter { it.startsWith("M104") }
        assertEquals(listOf("M104 S210"), seg0.distinct())
        // Segments are 8 mm: at 0.15 mm layers they start every 53 or so layers.
        assertTrue(starts.zipWithNext().all { (a, b) -> b - a in 52..54 })
    }

    @Test fun retractionTest() {
        assumeTrue(engine.canExecute() && defs.isDirectory)
        val c = Calibration.suggested(CalibrationKind.RETRACTION, 0.5)
        val (g, starts) = slice(c)
        val text = g.readText()
        assertTrue(text.contains("\nM83"))
        for (k in 0 until 6) {
            val seg = layers(g, starts[k] + 1, if (k + 1 < 6) starts[k + 1] else 99999)
            val retracts = seg.filter { it.startsWith("G1 ") && it.contains(" E-") && !it.contains(" X") && !it.contains(" Y") && !it.contains(" Z") }
                .map { it.substringAfter(" E-").substringBefore(' ').toDouble() }.toSet()
            assertTrue("segment $k retracts: $retracts", retracts.isNotEmpty())
            assertEquals("segment $k", setOf(c.values[k]), retracts)
        }
        // The end G-code's own retracts are left as Elegoo wrote them.
        assertTrue(text.contains("G1 E-2 F2700 ;Retract a bit"))
    }

    @Test fun flowTest() {
        assumeTrue(engine.canExecute() && defs.isDirectory)
        val c = Calibration.suggested(CalibrationKind.FLOW, 100.0)
        val (g, _) = slice(c)
        // Filament per cube (absolute E): left to right, rising with flow.
        val e = DoubleArray(5)
        var last = 0.0; var x = 0.0
        for (l in g.readLines().dropWhile { it != ";LAYER:0" }) {
            if (l.startsWith("G92 E0")) last = 0.0
            if (!l.startsWith("G1") && !l.startsWith("G0")) continue
            val w = l.substringBefore(';').trim().split(' ').associate { it.first() to it.drop(1) }
            w['X']?.toDouble()?.let { x = it }
            val ne = w['E']?.toDouble() ?: continue
            if (ne > last && (w.containsKey('X') || w.containsKey('Y'))) {
                val i = Math.round((x - 117.5) / 30 + 2).toInt()
                if (i in 0..4) e[i] += ne - last
            }
            last = ne
        }
        println("flow test filament per cube: ${e.toList()}")
        for (i in 0 until 4) assertTrue(e.toList().toString(), e[i] < e[i + 1])
        assertEquals(110.0 / 90.0, e[4] / e[0], 0.04)
    }

    @Test fun pressureAdvanceTower() {
        assumeTrue(engine.canExecute() && defs.isDirectory)
        val c = Calibration.suggested(CalibrationKind.PRESSURE_ADVANCE, 0.0)
        val (g, starts) = slice(c)
        val pa = g.readLines().filter { it.startsWith("SET_PRESSURE_ADVANCE") }
        assertEquals(c.values.map { "SET_PRESSURE_ADVANCE ADVANCE=${c.label(it)}" }, pa)
        assertEquals(6, starts.size)
        assertFalse(layers(g, 20, 21).any { it == ";TYPE:WALL-INNER" || it == ";TYPE:FILL" })
    }

    @Test fun picksMapBackToTheProfile() {
        val r = SettingsResolver(catalog, preset)
        val start = Py.str(r.get("machine_start_gcode"))
        for ((kind, pick) in listOf(CalibrationKind.TEMPERATURE to 205.0, CalibrationKind.RETRACTION to 0.8,
            CalibrationKind.FLOW to 95.0, CalibrationKind.PRESSURE_ADVANCE to 0.04)) {
            val c = Calibration.suggested(kind, 0.0)
            val changes = Calibrations.resultChanges(c, pick, start)
            val p = SettingsResolver(catalog, preset, changes).profile()
            when (kind) {
                CalibrationKind.TEMPERATURE -> { assertEquals("205.0", p["material_print_temperature"]); assertEquals("205.0", p["cool_min_temperature"]) }
                CalibrationKind.RETRACTION -> assertEquals("0.8", p["retraction_amount"])
                CalibrationKind.FLOW -> { assertEquals("95.0", p["material_flow"]); assertEquals("95.0", p["wall_0_material_flow"]) }
                CalibrationKind.PRESSURE_ADVANCE -> {
                    assertTrue(p["machine_start_gcode"]!!.endsWith("SET_PRESSURE_ADVANCE ADVANCE=0.04 ; MobileSlicer calibration"))
                    // Picking again replaces the line instead of adding another.
                    val again = Calibrations.resultChanges(c, 0.06, p["machine_start_gcode"]!!)["machine_start_gcode"] as String
                    assertEquals(1, again.lines().count { it.startsWith("SET_PRESSURE_ADVANCE") })
                }
                else -> {}
            }
        }
    }
}
