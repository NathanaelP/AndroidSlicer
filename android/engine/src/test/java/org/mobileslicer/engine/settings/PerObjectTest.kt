// SPDX-License-Identifier: AGPL-3.0-or-later
package org.mobileslicer.engine.settings

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.mobileslicer.engine.EngineRunner
import org.mobileslicer.engine.PlacedObject
import org.mobileslicer.engine.Transform
import java.io.DataOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

class PerObjectTest {
    private val catalog = SettingsCatalog.parse(File("src/main/assets/settings/elegoo_neptune_4pro.json").readText())
    private val global = SettingsResolver(catalog, catalog.preset("normal", "pla")!!)

    @Test fun overridesIncludeWhatFollows() {
        val o = SettingsResolver.meshOverrides(global, mapOf("infill_sparse_density" to 40.0, "wall_line_count" to 4L))
        assertEquals("40.0", o["infill_sparse_density"])
        assertEquals("4", o["wall_line_count"])
        // Followers, worked out for this object: lines above 35% on this printer, and their spacing.
        assertEquals("lines", o["infill_pattern"])
        assertEquals("1.175", o["infill_line_distance"])
        assertTrue(o.keys.all { catalog[it]!!.perMesh })
        assertTrue(SettingsResolver.meshOverrides(global, emptyMap()).isEmpty())
    }

    /**
     * M10 exit test for per-object settings: two pillars, the left one with 4 walls and 40% infill,
     * sliced with the desktop engine through the app's own command line. Skipped without the
     * desktop engine (engine/build-desktop.sh).
     */
    @Test fun twoObjectsSliceDifferently() {
        val work = File(System.getenv("WORK") ?: "${System.getProperty("user.home")}/mobileslicer-build")
        val engine = File(work, "host/bin/CuraEngine")
        val defs = File(work, "src/cura/resources/definitions")
        assumeTrue(engine.canExecute() && defs.isDirectory)
        val dir = File("build/m10-exit").apply { mkdirs() }
        val box = File(dir, "pillar.stl").also { writeBox(it, 12f, 12f, 15f) }
        val profile = global.profile()
        val own = SettingsResolver.meshOverrides(global, mapOf("wall_line_count" to 4L, "infill_sparse_density" to 40.0))
        val objects = listOf(
            PlacedObject(box, Transform(), 97.5f, 115f, own),
            PlacedObject(box, Transform(), 137.5f, 115f),
        )
        val out = File(dir, "two.gcode")
        val cmd = EngineRunner.buildCommand(engine, defs, profile, objects, out)
        val p = ProcessBuilder(cmd).redirectErrorStream(true).redirectOutput(File(dir, "engine.log")).start()
        assertEquals(0, p.waitFor())

        // On a mid layer, per object (left: x < 117.5): inner wall loops and infill length.
        val loops = IntArray(2); val fill = DoubleArray(2)
        var layer = -1; var type = ""; var x = 0.0; var y = 0.0; var e = 0.0
        for (line in out.readLines()) {
            if (line.startsWith(";LAYER:")) { layer = line.substring(7).toInt(); continue }
            if (line.startsWith(";TYPE:")) { type = line.substring(6); continue }
            if (layer != 50 || !(line.startsWith("G0") || line.startsWith("G1"))) continue
            val w = line.split(' ').associate { it.first() to it.drop(1) }
            val nx = w['X']?.toDouble() ?: x; val ny = w['Y']?.toDouble() ?: y
            val side = if ((x + nx) / 2 < 117.5) 0 else 1
            if (line.startsWith("G0 ") && type == "WALL-INNER" && w.containsKey('X')) loops[side]++
            val ne = w['E']?.toDouble()
            if (ne != null && ne > e && type == "FILL") fill[side] += Math.hypot(nx - x, ny - y)
            if (ne != null) e = ne
            x = nx; y = ny
        }
        println("inner-wall moves ${loops.toList()}")
        assertTrue("left has 3 inner loops (4 walls): ${loops.toList()}", loops[0] >= 3)
        assertTrue("right keeps the print settings' 2 walls: ${loops.toList()}", loops[1] <= 1)
        // 40% switches the left one to lines (one direction per layer); the right keeps grid (two).
        val dirs = infillDirections(out, 50, listOf(97.5f, 137.5f))
        assertTrue("infill directions $dirs", dirs[0].size == 1 && dirs[1].size >= 2)
    }

    /** Device report: three copies of one model, the middle one changed. Each copy gets its own -l. */
    @Test fun duplicatesWithOneChanged() {
        val work = File(System.getenv("WORK") ?: "${System.getProperty("user.home")}/mobileslicer-build")
        val engine = File(work, "host/bin/CuraEngine")
        val defs = File(work, "src/cura/resources/definitions")
        assumeTrue(engine.canExecute() && defs.isDirectory)
        val dir = File("build/m10-dup").apply { mkdirs() }
        val box = File(dir, "pillar.stl").also { writeBox(it, 12f, 12f, 15f) }
        val own = SettingsResolver.meshOverrides(global, mapOf("wall_line_count" to 4L, "infill_sparse_density" to 40.0))
        val xs = listOf(87.5f, 117.5f, 147.5f)
        val objects = xs.mapIndexed { i, x -> PlacedObject(box, Transform(), x, 115f, if (i == 1) own else emptyMap()) }
        val out = File(dir, "three.gcode")
        val cmd = EngineRunner.buildCommand(engine, defs, global.profile(), objects, out)
        File(dir, "cmd.txt").writeText(cmd.joinToString("\n").let { t -> t.lines().filter { !it.startsWith("machine_") && it.length < 200 }.joinToString("\n") })
        assertEquals(0, ProcessBuilder(cmd).redirectErrorStream(true).redirectOutput(File(dir, "engine.log")).start().waitFor())
        val loops = IntArray(3); val fill = DoubleArray(3)
        var layer = -1; var type = ""; var x = 0.0; var y = 0.0; var e = 0.0
        for (line in out.readLines()) {
            if (line.startsWith(";LAYER:")) { layer = line.substring(7).toInt(); continue }
            if (line.startsWith(";TYPE:")) { type = line.substring(6); continue }
            if (layer != 50 || !(line.startsWith("G0") || line.startsWith("G1"))) continue
            val w = line.split(' ').associate { it.first() to it.drop(1) }
            val nx = w['X']?.toDouble() ?: x; val ny = w['Y']?.toDouble() ?: y
            val side = xs.indices.minBy { Math.abs((x + nx) / 2 - xs[it]) }
            if (line.startsWith("G0 ") && type == "WALL-INNER" && w.containsKey('X')) loops[side]++
            val ne = w['E']?.toDouble()
            if (ne != null && ne > e && type == "FILL") fill[side] += Math.hypot(nx - x, ny - y)
            if (ne != null) e = ne
            x = nx; y = ny
        }
        println("three copies: inner-wall moves ${loops.toList()}")
        assertTrue(loops.toList().toString(), loops[1] >= 3 && loops[0] <= 1 && loops[2] <= 1)
        val dirs = infillDirections(out, 50, xs)
        assertTrue("infill directions $dirs", dirs[1].size == 1 && dirs[0].size >= 2 && dirs[2].size >= 2)
    }

    /** Distinct directions (degrees, mod 180, rounded to 5) of infill moves longer than 3 mm on [layer], per object nearest [xs]. */
    private fun infillDirections(gcode: File, layer: Int, xs: List<Float>): List<Set<Int>> {
        val out = List(xs.size) { mutableSetOf<Int>() }
        var l = -1; var type = ""; var x = 0.0; var y = 0.0; var e = 0.0
        for (line in gcode.readLines()) {
            if (line.startsWith(";LAYER:")) { l = line.substring(7).toInt(); continue }
            if (line.startsWith(";TYPE:")) { type = line.substring(6); continue }
            if (!(line.startsWith("G0") || line.startsWith("G1"))) continue
            val w = line.split(' ').associate { it.first() to it.drop(1) }
            val nx = w['X']?.toDouble() ?: x; val ny = w['Y']?.toDouble() ?: y
            val ne = w['E']?.toDouble()
            if (l == layer && type == "FILL" && ne != null && ne > e && Math.hypot(nx - x, ny - y) > 3) {
                val k = xs.indices.minBy { Math.abs((x + nx) / 2 - xs[it]) }
                val deg = Math.round(Math.toDegrees(Math.atan2(ny - y, nx - x)) / 5).toInt() * 5
                out[k] += ((deg % 180) + 180) % 180
            }
            if (ne != null) e = ne
            x = nx; y = ny
        }
        return out
    }

    private fun writeBox(f: File, sx: Float, sy: Float, sz: Float) {
        val v = listOf(0f, sx).flatMap { x -> listOf(0f, sy).flatMap { y -> listOf(0f, sz).map { z -> floatArrayOf(x, y, z) } } }
        val quads = listOf(intArrayOf(0, 1, 3, 2), intArrayOf(4, 6, 7, 5), intArrayOf(0, 4, 5, 1), intArrayOf(2, 3, 7, 6), intArrayOf(0, 2, 6, 4), intArrayOf(1, 5, 7, 3))
        val tris = quads.flatMap { q -> listOf(intArrayOf(q[0], q[1], q[2]), intArrayOf(q[0], q[2], q[3])) }
        val b = ByteBuffer.allocate(84 + 50 * tris.size).order(ByteOrder.LITTLE_ENDIAN)
        b.position(80); b.putInt(tris.size)
        for (t in tris) { repeat(3) { b.putFloat(0f) }; for (i in t) v[i].forEach { b.putFloat(it) }; b.putShort(0) }
        DataOutputStream(f.outputStream()).use { it.write(b.array()) }
    }
}
