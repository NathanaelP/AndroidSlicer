// SPDX-License-Identifier: AGPL-3.0-or-later
package org.mobileslicer.app.scene

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mobileslicer.app.viewport.Vec3
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlin.random.Random

class MeshPainterTest {
    /** A UV sphere of radius 10 around (3, -2, 12), [n] bands. */
    private fun sphere(n: Int): FloatArray {
        val out = ArrayList<Float>()
        fun p(i: Int, j: Int): List<Float> {
            val th = Math.PI * i / n; val ph = 2 * Math.PI * j / (2 * n)
            return listOf((3 + 10 * sin(th) * cos(ph)).toFloat(), (-2 + 10 * sin(th) * sin(ph)).toFloat(), (12 + 10 * cos(th)).toFloat())
        }
        for (i in 0 until n) for (j in 0 until 2 * n) {
            out += p(i, j) + p(i + 1, j) + p(i + 1, j + 1)
            out += p(i, j) + p(i + 1, j + 1) + p(i, j + 1)
        }
        return out.toFloatArray()
    }

    private fun brute(pos: FloatArray, o: Vec3, d: Vec3): Float? {
        var best: Float? = null
        for (t in 0 until pos.size / 9) {
            val b = t * 9
            val a = Vec3(pos[b], pos[b + 1], pos[b + 2])
            val e1 = Vec3(pos[b + 3], pos[b + 4], pos[b + 5]) - a; val e2 = Vec3(pos[b + 6], pos[b + 7], pos[b + 8]) - a
            val p = d.cross(e2); val det = e1.dot(p)
            if (abs(det) < 1e-14f) continue
            val tv = o - a; val u = tv.dot(p) / det
            if (u < 0 || u > 1) continue
            val q = tv.cross(e1); val v = d.dot(q) / det
            if (v < 0 || u + v > 1) continue
            val dist = e2.dot(q) / det
            if (dist > 1e-6f && (best == null || dist < best)) best = dist
        }
        return best
    }

    @Test fun hitsMatchTestingEveryTriangle() {
        val pos = sphere(40)
        val p = MeshPainter(pos)
        val rnd = Random(3)
        var hits = 0
        repeat(300) {
            val o = Vec3(rnd.nextFloat() * 80 - 40, rnd.nextFloat() * 80 - 40, rnd.nextFloat() * 80 - 28)
            val target = Vec3(3 + rnd.nextFloat() * 24 - 12, -2 + rnd.nextFloat() * 24 - 12, 12 + rnd.nextFloat() * 24 - 12)
            val d = (target - o).normalized()
            val want = brute(pos, o, d)
            val got = p.hit(o, d)
            if (want == null) assertNull(got) else {
                hits++
                val dist = (got!!.second - o).length()
                assertEquals(want, dist, 1e-3f)
            }
        }
        assertTrue("enough rays hit: $hits", hits > 100)
    }

    @Test fun brushFindsTrianglesNearAPoint() {
        val pos = sphere(30)
        val p = MeshPainter(pos)
        val c = Vec3(13f, -2f, 12f)  // on the sphere's +x side
        val found = HashSet<Int>()
        p.within(c, 4f) { found += it }
        val want = (0 until pos.size / 9).filter { t ->
            val b = t * 9
            val m = Vec3((pos[b] + pos[b + 3] + pos[b + 6]) / 3, (pos[b + 1] + pos[b + 4] + pos[b + 7]) / 3, (pos[b + 2] + pos[b + 5] + pos[b + 8]) / 3)
            (m - c).length() <= 4f
        }.toSet()
        assertEquals(want, found)
        assertTrue(found.size in 10..400)
    }

    /** The brush as the app uses it, on a T whose slab underside is in 1 mm squares: paint from below the left end. */
    @Test fun brushFromBelowMarksOnlyTheUnderside() {
        val tris = ArrayList<Float>()
        fun quad(a: List<Float>, b: List<Float>, c: List<Float>, d: List<Float>) { tris += a + b + c; tris += a + c + d }
        for (i in -20 until 20) for (j in -5 until 5) {
            val x = i.toFloat(); val y = j.toFloat()
            quad(listOf(x, y, 20f), listOf(x, y + 1, 20f), listOf(x + 1, y + 1, 20f), listOf(x + 1, y, 20f))
        }
        // The slab's top, 5 mm above: must not be painted from below.
        quad(listOf(-20f, -5f, 25f), listOf(20f, -5f, 25f), listOf(20f, 5f, 25f), listOf(-20f, 5f, 25f))
        val pos = tris.toFloatArray()
        val p = MeshPainter(pos)
        val hit = p.hit(Vec3(-12f, 0f, 0f), Vec3(0f, 0f, 1f))!!
        assertEquals(20f, hit.second.z, 1e-4f)
        val painted = ArrayList<Int>()
        p.within(hit.second, 3f) { painted += it }
        assertTrue(painted.size in 30..80)
        for (t in painted) {
            val b = t * 9
            assertEquals(20f, pos[b + 2], 0f)
            assertTrue((pos[b] + pos[b + 3] + pos[b + 6]) / 3 in -15.1f..-8.9f)
        }
    }
}
