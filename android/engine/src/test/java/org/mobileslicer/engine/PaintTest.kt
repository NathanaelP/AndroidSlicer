// SPDX-License-Identifier: AGPL-3.0-or-later
package org.mobileslicer.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.mobileslicer.engine.settings.SettingsCatalog
import org.mobileslicer.engine.settings.SettingsResolver
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin

/**
 * M10 exit test for painting, through the app's own export and command line with the desktop engine:
 * a painted blocker removes support from the marked area, a painted enforcer adds it, and a painted
 * no-seam area moves the seam. Skipped without the desktop engine.
 */
class PaintTest {
    private val catalog = SettingsCatalog.parse(File("src/main/assets/settings/elegoo_neptune_4pro.json").readText())
    private val work = File(System.getenv("WORK") ?: "${System.getProperty("user.home")}/mobileslicer-build")
    private val engine = File(work, "host/bin/CuraEngine")
    private val defs = File(work, "src/cura/resources/definitions")
    private val dir = File("build/m10-paint").apply { mkdirs() }

    private class Tri(val a: FloatArray, val b: FloatArray, val c: FloatArray)

    private fun quad(p: FloatArray, q: FloatArray, r: FloatArray, s: FloatArray) = listOf(Tri(p, q, r), Tri(p, r, s))
    private fun v(x: Float, y: Float, z: Float) = floatArrayOf(x, y, z)

    private fun box(x0: Float, y0: Float, z0: Float, x1: Float, y1: Float, z1: Float, skipBottom: Boolean = false): List<Tri> {
        val out = ArrayList<Tri>()
        if (!skipBottom) out += quad(v(x0, y0, z0), v(x0, y1, z0), v(x1, y1, z0), v(x1, y0, z0))
        out += quad(v(x0, y0, z1), v(x1, y0, z1), v(x1, y1, z1), v(x0, y1, z1))
        out += quad(v(x0, y0, z0), v(x1, y0, z0), v(x1, y0, z1), v(x0, y0, z1))
        out += quad(v(x0, y1, z0), v(x0, y1, z1), v(x1, y1, z1), v(x1, y1, z0))
        out += quad(v(x0, y0, z0), v(x0, y0, z1), v(x0, y1, z1), v(x0, y1, z0))
        out += quad(v(x1, y0, z0), v(x1, y1, z0), v(x1, y1, z1), v(x1, y0, z1))
        return out
    }

    /** A 10 mm column with a 40 x 10 mm slab on top (z 20-25); the slab's underside in 1 mm squares. */
    private fun tee(): List<Tri> {
        val t = ArrayList<Tri>()
        t += box(-5f, -5f, 0f, 5f, 5f, 20f)
        t += box(-20f, -5f, 20f, 20f, 5f, 25f, skipBottom = true)
        for (i in -20 until 20) for (j in -5 until 5) {
            val x = i.toFloat(); val y = j.toFloat()
            t += quad(v(x, y, 20f), v(x, y + 1, 20f), v(x + 1, y + 1, 20f), v(x + 1, y, 20f))
        }
        return t
    }

    private fun writeStl(f: File, tris: List<Tri>) {
        val b = ByteBuffer.allocate(84 + 50 * tris.size).order(ByteOrder.LITTLE_ENDIAN)
        b.position(80); b.putInt(tris.size)
        for (t in tris) { repeat(3) { b.putFloat(0f) }; for (p in arrayOf(t.a, t.b, t.c)) p.forEach { b.putFloat(it) }; b.putShort(0) }
        f.writeBytes(b.array())
    }

    private fun bounds(tris: List<Tri>, tr: Transform): FloatArray {
        val out = floatArrayOf(Float.MAX_VALUE, Float.MAX_VALUE, Float.MAX_VALUE, -Float.MAX_VALUE, -Float.MAX_VALUE, -Float.MAX_VALUE)
        val q = FloatArray(3)
        for (t in tris) for (p in arrayOf(t.a, t.b, t.c)) {
            tr.apply(p[0], p[1], p[2], q)
            for (k in 0..2) { out[k] = minOf(out[k], q[k]); out[k + 3] = maxOf(out[k + 3], q[k]) }
        }
        return out
    }

    /** Slices [tris] painted with [paint]; returns the G-code. */
    private fun slice(name: String, tris: List<Tri>, paint: PaintMaps, changes: Map<String, Any?>, tr: Transform = Transform()): File {
        val stl = File(dir, "$name-model.stl").also { writeStl(it, tris) }
        val profile = SettingsResolver(catalog, catalog.preset("normal", "pla")!!, changes).profile()
        val placed = PaintExport.prepare(PlacedObject(stl, tr, 117.5f, 115f), paint, File(dir, name), "o1", tr.scale, bounds(tris, tr))
        val out = File(dir, "$name.gcode")
        val cmd = EngineRunner.buildCommand(engine, defs, profile, listOf(placed), out)
        val p = ProcessBuilder(cmd).redirectErrorStream(true).redirectOutput(File(dir, "$name.log")).start()
        assertEquals(0, p.waitFor())
        return out
    }

    /** Support extrusion length by side of the bed centre line (along x, or along y with [alongY]). */
    private fun supportSides(g: File, alongY: Boolean = false): Pair<Double, Double> {
        var a = 0.0; var b = 0.0
        var type = ""; var x = 0.0; var y = 0.0; var e = 0.0
        for (line in g.readLines()) {
            if (line.startsWith(";TYPE:")) { type = line.substring(6); continue }
            if (!(line.startsWith("G0") || line.startsWith("G1"))) continue
            val w = line.split(' ').associate { it.first() to it.drop(1) }
            val nx = w['X']?.toDouble() ?: x; val ny = w['Y']?.toDouble() ?: y
            val ne = w['E']?.toDouble()
            if (ne != null && ne > e && type.startsWith("SUPPORT")) {
                val c = if (alongY) (y + ny) / 2 - 115 else (x + nx) / 2 - 117.5
                val len = Math.hypot(nx - x, ny - y)
                if (c < 0) a += len else b += len
            }
            if (ne != null) e = ne
            x = nx; y = ny
        }
        return a to b
    }

    /** Underside squares of the slab on the left (x < 0), by triangle index. */
    private fun leftUnderside(tris: List<Tri>, value: Byte) = ByteArray(tris.size) { i ->
        val t = tris[i]
        val under = t.a[2] == 20f && t.b[2] == 20f && t.c[2] == 20f
        val cx = (t.a[0] + t.b[0] + t.c[0]) / 3
        if (under && cx < -5f) value else 0
    }

    @Test fun blockerRemovesSupport() {
        assumeTrue(engine.canExecute() && defs.isDirectory)
        val tris = tee()
        val on = mapOf("support_enable" to true, "support_type" to "everywhere")
        val plain = supportSides(slice("plain", tris, PaintMaps(), on))
        val blocked = supportSides(slice("blocked", tris, PaintMaps(support = leftUnderside(tris, PaintMaps.SUPPORT_BLOCK)), on))
        println("support mm left/right: plain $plain, left blocked $blocked")
        assertTrue("both ends supported without paint: $plain", plain.first > 100 && plain.second > 100)
        assertTrue("left blocked: $blocked", blocked.first < 0.05 * plain.first && blocked.second > 0.8 * plain.second)
    }

    @Test fun enforcerAddsSupport() {
        assumeTrue(engine.canExecute() && defs.isDirectory)
        val tris = tee()
        val forced = supportSides(slice("forced", tris, PaintMaps(support = leftUnderside(tris, PaintMaps.SUPPORT_FORCE)), emptyMap()))
        println("support mm left/right with support off, left enforced: $forced")
        assertTrue("support only on the left: $forced", forced.first > 100 && forced.second < 0.05 * forced.first)
    }

    @Test fun blockerFollowsRotationAndScale() {
        assumeTrue(engine.canExecute() && defs.isDirectory)
        val tris = tee()
        // Turned 90 degrees about Z and scaled 1.5: the model's left (x < 0) ends up at the front (y < 0).
        val tr = Transform(rotation = Transform.rotationZ(90f), scale = 1.5f)
        val on = mapOf("support_enable" to true, "support_type" to "everywhere")
        val s = supportSides(slice("turned", tris, PaintMaps(support = leftUnderside(tris, PaintMaps.SUPPORT_BLOCK)), on, tr), alongY = true)
        println("turned and scaled, support mm front/back: $s")
        assertTrue("front blocked, back supported: $s", s.first < 0.05 * s.second && s.second > 100)
    }

    @Test fun avoidSeamMovesTheSeam() {
        assumeTrue(engine.canExecute() && defs.isDirectory)
        val n = 64; val r = 10f; val h = 20f
        val tris = ArrayList<Tri>()
        for (i in 0 until n) {
            val a0 = 2 * Math.PI * i / n; val a1 = 2 * Math.PI * (i + 1) / n
            val p0 = v((r * cos(a0)).toFloat(), (r * sin(a0)).toFloat(), 0f); val p1 = v((r * cos(a1)).toFloat(), (r * sin(a1)).toFloat(), 0f)
            val q0 = v(p0[0], p0[1], h); val q1 = v(p1[0], p1[1], h)
            tris += Tri(p0, p1, q1); tris += Tri(p0, q1, q0)
            tris += Tri(v(0f, 0f, 0f), p1, p0); tris += Tri(v(0f, 0f, h), q0, q1)
        }
        fun seams(g: File): List<Double> {
            val out = ArrayList<Double>(); var last: Pair<Double, Double>? = null
            for (line in g.readLines()) {
                if (line.startsWith("G0") && " X" in line) {
                    val w = line.split(' ').associate { it.first() to it.drop(1) }
                    last = (w['X']!!.toDouble() - 117.5) to (w['Y']?.toDouble() ?: 115.0) - 115
                }
                if (line.startsWith(";TYPE:WALL-OUTER")) last?.let { out += Math.toDegrees(atan2(it.second, it.first)) }
            }
            return out
        }
        val plain = seams(slice("seam-plain", tris, PaintMaps(), emptyMap()))
        val avoidLeft = ByteArray(tris.size) { i -> if ((tris[i].a[0] + tris[i].b[0] + tris[i].c[0]) / 3 < 0) PaintMaps.SEAM_AVOID else 0 }
        val moved = seams(slice("seam-avoid", tris, PaintMaps(seam = avoidLeft), emptyMap()))
        fun left(s: List<Double>) = s.count { Math.abs(it) > 95 }
        println("seams on the left half: plain ${left(plain)} of ${plain.size}, avoided ${left(moved)} of ${moved.size}")
        assertTrue(left(plain) > 0.9 * plain.size)
        assertTrue(left(moved) == 0 && moved.size == plain.size)
    }
}
