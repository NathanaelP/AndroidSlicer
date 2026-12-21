// SPDX-License-Identifier: AGPL-3.0-or-later
package org.mobileslicer.engine

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.CRC32
import java.util.zip.Deflater
import java.util.zip.DeflaterOutputStream
import kotlin.math.ceil
import kotlin.math.sqrt

/**
 * What the user painted on one object (M10), one byte per triangle of its mesh, in the mesh's
 * triangle order. Null means nothing painted on that layer.
 */
class PaintMaps(val support: ByteArray? = null, val seam: ByteArray? = null, /** Bumped while a stroke changes the arrays in place. */ val version: Int = 0) {
    val isEmpty get() = (support == null || support.all { it == 0.toByte() }) && (seam == null || seam.all { it == 0.toByte() })

    companion object {
        /** [support] values. */
        const val SUPPORT_BLOCK: Byte = 1
        const val SUPPORT_FORCE: Byte = 2
        /** [seam] values: the same numbers CuraEngine's paint texture uses (TextureArea). */
        const val SEAM_PREFER: Byte = 1
        const val SEAM_AVOID: Byte = 2
    }
}

/** An extra shape that changes how the engine treats an object: a support blocker or enforcer (Cura's modifier meshes). */
data class Modifier(val stl: File, val settings: Map<String, String>)

/**
 * Turns painted triangles into what CuraEngine 5.13 reads:
 *
 * - **Seams**: the engine looks for `<mesh>.uv` and `<mesh>.png` next to an STL. The PNG's "Description"
 *   text holds a JSON map of paint features to bit ranges (`{"seam": [0, 1]}`), and each pixel's bits give
 *   0 normal, 1 preferred, 2 avoid. The UV file is a uint32 count and then two floats per triangle
 *   corner. Here each triangle gets its own pixel and all three corners point at its centre.
 * - **Support**: there is no paint feature for support, so painted triangles become thin closed prisms
 *   (the triangle pushed out and in along its normal), sent as an `anti_overhang_mesh` (blocker) or a
 *   `support_mesh` with drop-down (enforcer), as Cura's support blockers are. `meshfix_union_all` makes
 *   the engine merge the overlapping prisms instead of cancelling them.
 */
object PaintExport {
    /** Writes `<base>.png` and `<base>.uv` for [seam] (one value per triangle). */
    fun writeSeamTexture(base: File, seam: ByteArray) {
        val t = seam.size
        val w = maxOf(1, ceil(sqrt(t.toDouble())).toInt())
        val h = maxOf(1, (t + w - 1) / w)
        val pixels = ByteArray(w * h)
        System.arraycopy(seam, 0, pixels, 0, t)
        File(base.path + ".png").writeBytes(grayPng(w, h, pixels, "Description", """{"seam": [0, 1]}"""))
        DataOutputStream(BufferedOutputStream(FileOutputStream(base.path + ".uv"), 1 shl 16)).use { out ->
            val buf = ByteBuffer.allocate(4 + 24).order(ByteOrder.LITTLE_ENDIAN)
            buf.putInt(t * 3); out.write(buf.array(), 0, 4)
            for (i in 0 until t) {
                val u = ((i % w) + 0.5f) / w
                val v = ((i / w) + 0.5f) / h
                buf.clear()
                repeat(3) { buf.putFloat(u); buf.putFloat(v) }
                out.write(buf.array(), 0, 24)
            }
        }
    }

    /**
     * Writes an STL of prisms around the triangles of [stl] whose [labels] equal [value]: each pushed
     * [halfThickness] out and in along its normal (model units). Returns how many triangles were used.
     */
    fun writePrisms(stl: File, labels: ByteArray, value: Byte, halfThickness: Float, out: File): Int {
        val chosen = labels.count { it == value }
        if (chosen == 0) return 0
        val facets = chosen * 8
        BufferedOutputStream(FileOutputStream(out), 1 shl 16).use { o ->
            val head = ByteBuffer.allocate(84).order(ByteOrder.LITTLE_ENDIAN)
            head.position(80); head.putInt(facets)
            o.write(head.array())
            val rec = ByteBuffer.allocate(50 * 8).order(ByteOrder.LITTLE_ENDIAN)
            BufferedInputStream(FileInputStream(stl), 1 shl 16).use { input ->
                input.skipNBytesCompat(84)
                val r = ByteArray(50)
                val tri = ByteBuffer.wrap(r).order(ByteOrder.LITTLE_ENDIAN)
                val p = FloatArray(9)
                for (i in labels.indices) {
                    if (!input.readFully(r)) break
                    if (labels[i] != value) continue
                    for (k in 0 until 9) p[k] = tri.getFloat(12 + 4 * k)
                    val ux = p[3] - p[0]; val uy = p[4] - p[1]; val uz = p[5] - p[2]
                    val vx = p[6] - p[0]; val vy = p[7] - p[1]; val vz = p[8] - p[2]
                    var nx = uy * vz - uz * vy; var ny = uz * vx - ux * vz; var nz = ux * vy - uy * vx
                    val len = sqrt(nx * nx + ny * ny + nz * nz)
                    if (len < 1e-12f) { nx = 0f; ny = 0f; nz = 1f } else { nx /= len; ny /= len; nz /= len }
                    val ox = nx * halfThickness; val oy = ny * halfThickness; val oz = nz * halfThickness
                    // Outer corners a b c (pushed out), inner corners a' b' c' (pushed in).
                    val a = floatArrayOf(p[0] + ox, p[1] + oy, p[2] + oz); val b = floatArrayOf(p[3] + ox, p[4] + oy, p[5] + oz)
                    val c = floatArrayOf(p[6] + ox, p[7] + oy, p[8] + oz)
                    val a2 = floatArrayOf(p[0] - ox, p[1] - oy, p[2] - oz); val b2 = floatArrayOf(p[3] - ox, p[4] - oy, p[5] - oz)
                    val c2 = floatArrayOf(p[6] - ox, p[7] - oy, p[8] - oz)
                    rec.clear()
                    fun facet(x: FloatArray, y: FloatArray, z: FloatArray) {
                        repeat(3) { rec.putFloat(0f) }
                        for (q in arrayOf(x, y, z)) for (k in 0..2) rec.putFloat(q[k])
                        rec.putShort(0)
                    }
                    facet(a, b, c)            // outer face
                    facet(a2, c2, b2)         // inner face, reversed
                    facet(a, a2, b2); facet(a, b2, b)   // side a-b
                    facet(b, b2, c2); facet(b, c2, c)   // side b-c
                    facet(c, c2, a2); facet(c, a2, a)   // side c-a
                    o.write(rec.array(), 0, rec.position())
                }
            }
        }
        return chosen
    }

    /**
     * Gets [o] ready to slice with [paint]: seams as a texture next to a per-object link to its mesh,
     * support as blocker and enforcer meshes. Files go in [dir], named after [tag]. [halfThicknessMm]
     * is the prisms' half thickness on the bed; [scale] is the object's scale, to convert it.
     */
    fun prepare(o: PlacedObject, paint: PaintMaps, dir: File, tag: String, scale: Float, transformedBounds: FloatArray, halfThicknessMm: Float = 0.5f): PlacedObject {
        if (paint.isEmpty) return o
        dir.mkdirs()
        var mesh = o.mesh
        paint.seam?.takeIf { s -> s.any { it != 0.toByte() } }?.let { seam ->
            // The texture is found by the mesh's file name, so each painted object needs its own name.
            val own = File(dir, "$tag.stl")
            own.delete()
            try {
                java.nio.file.Files.createLink(own.toPath(), o.mesh.toPath())
            } catch (e: Exception) {
                o.mesh.copyTo(own, overwrite = true)
            }
            writeSeamTexture(File(dir, tag), seam)
            mesh = own
        }
        val mods = ArrayList<Modifier>()
        val half = halfThicknessMm / scale.coerceAtLeast(1e-6f)
        paint.support?.let { sup ->
            val block = File(dir, "$tag-block.stl")
            if (writePrisms(o.mesh, sup, PaintMaps.SUPPORT_BLOCK, half, block) > 0) mods += Modifier(block, BLOCKER_SETTINGS)
            val force = File(dir, "$tag-force.stl")
            if (writePrisms(o.mesh, sup, PaintMaps.SUPPORT_FORCE, half, force) > 0) mods += Modifier(force, ENFORCER_SETTINGS)
        }
        return o.copy(mesh = mesh, modifiers = o.modifiers + mods, transformedBounds = transformedBounds)
    }

    /** Settings for a blocker made by [writePrisms]. */
    val BLOCKER_SETTINGS = mapOf("anti_overhang_mesh" to "True", "meshfix_union_all" to "True")

    /** Settings for an enforcer made by [writePrisms]: support grown in it and down to the bed. */
    val ENFORCER_SETTINGS = mapOf("support_mesh" to "True", "support_mesh_drop_down" to "True", "meshfix_union_all" to "True")

    /** An 8-bit grayscale PNG with one text chunk. */
    fun grayPng(width: Int, height: Int, pixels: ByteArray, key: String, text: String): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte(), 13, 10, 26, 10))
        fun chunk(type: String, data: ByteArray) {
            val len = ByteBuffer.allocate(4).putInt(data.size).array()
            out.write(len)
            val t = type.toByteArray(Charsets.US_ASCII)
            out.write(t); out.write(data)
            val crc = CRC32().apply { update(t); update(data) }
            out.write(ByteBuffer.allocate(4).putInt(crc.value.toInt()).array())
        }
        chunk("IHDR", ByteBuffer.allocate(13).putInt(width).putInt(height).put(8).put(0).put(0).put(0).put(0).array())
        chunk("tEXt", key.toByteArray(Charsets.ISO_8859_1) + byteArrayOf(0) + text.toByteArray(Charsets.ISO_8859_1))
        val raw = ByteArrayOutputStream()
        DeflaterOutputStream(raw, Deflater(6)).use { z ->
            for (y in 0 until height) {
                z.write(0)  // filter: none
                z.write(pixels, y * width, width)
            }
        }
        chunk("IDAT", raw.toByteArray())
        chunk("IEND", ByteArray(0))
        return out.toByteArray()
    }

    private fun java.io.InputStream.readFully(b: ByteArray): Boolean {
        var n = 0
        while (n < b.size) {
            val r = read(b, n, b.size - n)
            if (r < 0) return false
            n += r
        }
        return true
    }

    private fun java.io.InputStream.skipNBytesCompat(n: Long) {
        var left = n
        while (left > 0) {
            val s = skip(left)
            if (s <= 0) { if (read() < 0) return; left-- } else left -= s
        }
    }
}
