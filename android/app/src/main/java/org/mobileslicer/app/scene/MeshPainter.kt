// SPDX-License-Identifier: AGPL-3.0-or-later
package org.mobileslicer.app.scene

import org.mobileslicer.app.viewport.Vec3
import java.io.BufferedInputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.cbrt
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Fast lookups on one mesh for the paint brush (M10): which triangle a ray hits first, and which
 * triangles lie within a radius of a point. Works in the mesh's own coordinates.
 *
 * Triangles are binned into a uniform grid (each into every cell its bounding box touches, about
 * four per cell on average), so a ray walks only the cells it crosses and a brush checks only the
 * cells it covers. For a 1.7-million-triangle sculpt this holds the corner positions (61 MB) and
 * the grid (about 15 MB) while paint mode is on.
 */
class MeshPainter(private val pos: FloatArray) {
    val triangles = pos.size / 9

    private val minX: Float; private val minY: Float; private val minZ: Float
    private val nx: Int; private val ny: Int; private val nz: Int
    private val cell: Float
    private val cellStart: IntArray
    private val cellTris: IntArray
    private val stamp = IntArray(triangles)
    private var stampValue = 0

    init {
        var x0 = Float.MAX_VALUE; var y0 = Float.MAX_VALUE; var z0 = Float.MAX_VALUE
        var x1 = -Float.MAX_VALUE; var y1 = -Float.MAX_VALUE; var z1 = -Float.MAX_VALUE
        for (i in 0 until triangles * 3) {
            val x = pos[i * 3]; val y = pos[i * 3 + 1]; val z = pos[i * 3 + 2]
            if (x < x0) x0 = x; if (y < y0) y0 = y; if (z < z0) z0 = z
            if (x > x1) x1 = x; if (y > y1) y1 = y; if (z > z1) z1 = z
        }
        if (triangles == 0) { x0 = 0f; y0 = 0f; z0 = 0f; x1 = 1f; y1 = 1f; z1 = 1f }
        val sx = max(x1 - x0, 1e-3f); val sy = max(y1 - y0, 1e-3f); val sz = max(z1 - z0, 1e-3f)
        val targetCells = (triangles / 4).coerceIn(1, 2_000_000).toDouble()
        val c = cbrt(sx.toDouble() * sy * sz / targetCells).toFloat().coerceAtLeast(1e-4f)
        cell = c
        nx = (sx / c).toInt().coerceIn(1, 512) + 1
        ny = (sy / c).toInt().coerceIn(1, 512) + 1
        nz = (sz / c).toInt().coerceIn(1, 512) + 1
        minX = x0; minY = y0; minZ = z0
        // Two passes: count per cell, then fill (CSR layout).
        val counts = IntArray(nx * ny * nz + 1)
        forEachCell { _, idx -> counts[idx + 1]++ }
        for (i in 1 until counts.size) counts[i] += counts[i - 1]
        cellStart = counts
        cellTris = IntArray(counts.last())
        val fill = counts.copyOf()
        forEachCell { t, idx -> cellTris[fill[idx]++] = t }
    }

    private inline fun forEachCell(f: (Int, Int) -> Unit) {
        for (t in 0 until triangles) {
            val b = t * 9
            val ax = min(pos[b], min(pos[b + 3], pos[b + 6])); val bx = max(pos[b], max(pos[b + 3], pos[b + 6]))
            val ay = min(pos[b + 1], min(pos[b + 4], pos[b + 7])); val by = max(pos[b + 1], max(pos[b + 4], pos[b + 7]))
            val az = min(pos[b + 2], min(pos[b + 5], pos[b + 8])); val bz = max(pos[b + 2], max(pos[b + 5], pos[b + 8]))
            for (k in cz(az)..cz(bz)) for (j in cy(ay)..cy(by)) for (i in cx(ax)..cx(bx)) f(t, (k * ny + j) * nx + i)
        }
    }

    private fun cx(x: Float) = ((x - minX) / cell).toInt().coerceIn(0, nx - 1)
    private fun cy(y: Float) = ((y - minY) / cell).toInt().coerceIn(0, ny - 1)
    private fun cz(z: Float) = ((z - minZ) / cell).toInt().coerceIn(0, nz - 1)

    /** The first triangle a ray (origin [o], direction [d], mesh coordinates) hits, and where; null on a miss. */
    fun hit(o: Vec3, d: Vec3): Pair<Int, Vec3>? {
        // Clip the ray to the grid's box.
        val bx1 = minX + nx * cell; val by1 = minY + ny * cell; val bz1 = minZ + nz * cell
        var t0 = 0f; var t1 = Float.MAX_VALUE
        for ((oc, dc, lo, hi) in listOf(Quad(o.x, d.x, minX, bx1), Quad(o.y, d.y, minY, by1), Quad(o.z, d.z, minZ, bz1))) {
            if (abs(dc) < 1e-12f) { if (oc < lo || oc > hi) return null; continue }
            var a = (lo - oc) / dc; var b = (hi - oc) / dc
            if (a > b) { val s = a; a = b; b = s }
            t0 = max(t0, a); t1 = min(t1, b)
            if (t0 > t1) return null
        }
        // 3D DDA through the cells.
        val p = Vec3(o.x + d.x * t0, o.y + d.y * t0, o.z + d.z * t0)
        var i = cx(p.x); var j = cy(p.y); var k = cz(p.z)
        val stepX = if (d.x > 0) 1 else -1; val stepY = if (d.y > 0) 1 else -1; val stepZ = if (d.z > 0) 1 else -1
        fun next(c: Int, step: Int, lo: Float) = lo + (c + (if (step > 0) 1 else 0)) * cell
        var tMaxX = if (abs(d.x) < 1e-12f) Float.MAX_VALUE else (next(i, stepX, minX) - o.x) / d.x
        var tMaxY = if (abs(d.y) < 1e-12f) Float.MAX_VALUE else (next(j, stepY, minY) - o.y) / d.y
        var tMaxZ = if (abs(d.z) < 1e-12f) Float.MAX_VALUE else (next(k, stepZ, minZ) - o.z) / d.z
        val dX = if (abs(d.x) < 1e-12f) Float.MAX_VALUE else cell / abs(d.x)
        val dY = if (abs(d.y) < 1e-12f) Float.MAX_VALUE else cell / abs(d.y)
        val dZ = if (abs(d.z) < 1e-12f) Float.MAX_VALUE else cell / abs(d.z)
        var best = Float.MAX_VALUE; var bestTri = -1
        newStamp()
        while (i in 0 until nx && j in 0 until ny && k in 0 until nz) {
            val idx = (k * ny + j) * nx + i
            for (n in cellStart[idx] until cellStart[idx + 1]) {
                val t = cellTris[n]
                if (stamp[t] == stampValue) continue
                stamp[t] = stampValue
                val dist = intersect(t, o, d)
                if (dist in 1e-6f..best) { best = dist; bestTri = t }
            }
            val cellExit = min(tMaxX, min(tMaxY, tMaxZ))
            if (bestTri >= 0 && best <= cellExit) break
            if (tMaxX < tMaxY && tMaxX < tMaxZ) { i += stepX; tMaxX += dX }
            else if (tMaxY < tMaxZ) { j += stepY; tMaxY += dY }
            else { k += stepZ; tMaxZ += dZ }
        }
        if (bestTri < 0) return null
        return bestTri to Vec3(o.x + d.x * best, o.y + d.y * best, o.z + d.z * best)
    }

    /** Calls [visit] for each triangle whose centre is within [r] of [c] (mesh coordinates). */
    fun within(c: Vec3, r: Float, visit: (Int) -> Unit) {
        val r2 = r * r
        newStamp()
        for (k in cz(c.z - r)..cz(c.z + r)) for (j in cy(c.y - r)..cy(c.y + r)) for (i in cx(c.x - r)..cx(c.x + r)) {
            val idx = (k * ny + j) * nx + i
            for (n in cellStart[idx] until cellStart[idx + 1]) {
                val t = cellTris[n]
                if (stamp[t] == stampValue) continue
                stamp[t] = stampValue
                val b = t * 9
                val mx = (pos[b] + pos[b + 3] + pos[b + 6]) / 3f - c.x
                val my = (pos[b + 1] + pos[b + 4] + pos[b + 7]) / 3f - c.y
                val mz = (pos[b + 2] + pos[b + 5] + pos[b + 8]) / 3f - c.z
                if (mx * mx + my * my + mz * mz <= r2) visit(t)
            }
        }
    }

    private fun newStamp() {
        stampValue++
        if (stampValue == Int.MAX_VALUE) { stamp.fill(0); stampValue = 1 }
    }

    /** Möller-Trumbore: distance along the ray to triangle [t], or a negative number on a miss. */
    private fun intersect(t: Int, o: Vec3, d: Vec3): Float {
        val b = t * 9
        val ax = pos[b]; val ay = pos[b + 1]; val az = pos[b + 2]
        val e1x = pos[b + 3] - ax; val e1y = pos[b + 4] - ay; val e1z = pos[b + 5] - az
        val e2x = pos[b + 6] - ax; val e2y = pos[b + 7] - ay; val e2z = pos[b + 8] - az
        val px = d.y * e2z - d.z * e2y; val py = d.z * e2x - d.x * e2z; val pz = d.x * e2y - d.y * e2x
        val det = e1x * px + e1y * py + e1z * pz
        if (abs(det) < 1e-14f) return -1f
        val inv = 1f / det
        val tx = o.x - ax; val ty = o.y - ay; val tz = o.z - az
        val u = (tx * px + ty * py + tz * pz) * inv
        if (u < 0f || u > 1f) return -1f
        val qx = ty * e1z - tz * e1y; val qy = tz * e1x - tx * e1z; val qz = tx * e1y - ty * e1x
        val v = (d.x * qx + d.y * qy + d.z * qz) * inv
        if (v < 0f || u + v > 1f) return -1f
        return (e2x * qx + e2y * qy + e2z * qz) * inv
    }

    private data class Quad(val o: Float, val d: Float, val lo: Float, val hi: Float)

    companion object {
        /** Reads a binary STL's corner positions. */
        fun load(stl: File): MeshPainter {
            val total = ((stl.length() - 84) / 50).toInt().coerceAtLeast(0)
            val pos = FloatArray(total * 9)
            BufferedInputStream(stl.inputStream(), 1 shl 16).use { input ->
                var skip = 84L
                while (skip > 0) { val s = input.skip(skip); if (s <= 0) break; skip -= s }
                val chunk = 8192
                val record = ByteArray(50 * chunk)
                val buf = ByteBuffer.wrap(record).order(ByteOrder.LITTLE_ENDIAN)
                var t = 0
                while (t < total) {
                    val want = min(chunk, total - t) * 50
                    var read = 0
                    while (read < want) { val n = input.read(record, read, want - read); if (n < 0) break; read += n }
                    val got = read / 50
                    for (i in 0 until got) for (k in 0 until 9) pos[(t + i) * 9 + k] = buf.getFloat(50 * i + 12 + 4 * k)
                    t += got
                    if (got * 50 < want) break
                }
            }
            return MeshPainter(pos)
        }
    }
}

/** Into [obj]'s mesh coordinates: undoes the move onto the bed, then the rotation and scale. */
fun toMeshRay(r: Ray, obj: SceneObject): Ray {
    val m = obj.modelMatrix()
    val s = obj.transform.scale
    val rot = obj.transform.rotation
    fun toLocal(v: Vec3) = Vec3(
        rot[0] * v.x + rot[3] * v.y + rot[6] * v.z,
        rot[1] * v.x + rot[4] * v.y + rot[7] * v.z,
        rot[2] * v.x + rot[5] * v.y + rot[8] * v.z,
    )
    return Ray(toLocal(r.origin - Vec3(m[12], m[13], m[14])) * (1f / s), toLocal(r.dir).normalized())
}
