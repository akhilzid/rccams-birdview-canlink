package com.rcc.birdview

/**
 * Where in the bird view the ground memory may be painted from, beyond what is seen at all: ground seen by a side
 * camera (1 right, 3 left) only from `sideMm` away from the car's body on. Right beside the body the side cameras see
 * the car's own shadow and the sill, which move with the car; in a turn the ground under the car's side edges is last
 * seen there, and was painted with them step after step: a grey streak along the side under the car (the owner, 18 Dec
 * 2026, "the smeared strip along the right edge"). Ground going under the car from the front or back is not touched:
 * there the front and rear cameras' close look is the one wanted (see GroundFill.EDGE_MM).
 *
 * `w8`: the bird view's weight table (per point: first camera's share, first and second camera's number * 85, 255
 * where seen). Returns one byte a point, 255 where painting may be done.
 */
object PaintMask {
    fun make(w8: ByteArray, width: Int, height: Int, mmPerPx: Double, sideMm: Double): ByteArray {
        val n = width * height
        val big = 1 shl 20
        // distance to the nearest point not seen, in thirds of a point (chamfer 3-4); the table's own border is not "not seen"
        val d = IntArray(n) { i -> if ((w8[i * 4 + 3].toInt() and 255) > 127) big else 0 }
        for (y in 0 until height) for (x in 0 until width) {
            val i = y * width + x; var v = d[i]; if (v == 0) continue
            if (x > 0) v = minOf(v, d[i - 1] + 3)
            if (y > 0) { v = minOf(v, d[i - width] + 3); if (x > 0) v = minOf(v, d[i - width - 1] + 4); if (x < width - 1) v = minOf(v, d[i - width + 1] + 4) }
            d[i] = v
        }
        for (y in height - 1 downTo 0) for (x in width - 1 downTo 0) {
            val i = y * width + x; var v = d[i]; if (v == 0) continue
            if (x < width - 1) v = minOf(v, d[i + 1] + 3)
            if (y < height - 1) { v = minOf(v, d[i + width] + 3); if (x < width - 1) v = minOf(v, d[i + width + 1] + 4); if (x > 0) v = minOf(v, d[i + width - 1] + 4) }
            d[i] = v
        }
        val need = sideMm / mmPerPx * 3.0
        val out = ByteArray(n)
        for (i in 0 until n) {
            if (d[i] == 0) continue
            val share = w8[i * 4].toInt() and 255
            val cam = ((if (share >= 128) w8[i * 4 + 1] else w8[i * 4 + 2]).toInt() and 255) / 85
            val side = cam == 1 || cam == 3
            out[i] = if (side && d[i] < need) 0 else 255.toByte()
        }
        return out
    }

    /**
     * Where painting may go on while the mirrors swing: where `ok` (from `make`) allows it and no side camera has any
     * share of the point, by this table and by `other` (the table for the mirrors' other state, if there is one),
     * nor within `margin` points of such a point. The side cameras' pictures are then of mirrors on the move; the
     * front and rear cameras see the ground as ever.
     */
    fun frontRearOnly(ok: ByteArray, w8: ByteArray, other: ByteArray?, width: Int, height: Int, margin: Int = 2): ByteArray {
        val n = width * height
        fun sideAt(t: ByteArray, i: Int): Boolean {
            if ((t[i * 4 + 3].toInt() and 255) <= 127) return false
            val share = t[i * 4].toInt() and 255
            val a = (t[i * 4 + 1].toInt() and 255) / 85; val b = (t[i * 4 + 2].toInt() and 255) / 85
            return ((a == 1 || a == 3) && share > 2) || ((b == 1 || b == 3) && share < 253)
        }
        val side = BooleanArray(n) { i -> sideAt(w8, i) || (other != null && sideAt(other, i)) }
        val out = ByteArray(n)
        for (y in 0 until height) for (x in 0 until width) {
            val i = y * width + x
            if (ok[i].toInt() == 0) continue
            var near = false
            for (dy in -margin..margin) { for (dx in -margin..margin) {
                val yy = y + dy; val xx = x + dx
                if (yy in 0 until height && xx in 0 until width && side[yy * width + xx]) { near = true; break }
            }; if (near) break }
            if (!near) out[i] = 255.toByte()
        }
        return out
    }

    /**
     * The front camera's last two rows of points before the car's body are partly the front bumper's lip: on the bird
     * view they showed as a thin teal line along the car's nose (the owner, 18 Dec 2026). Measured on two pictures, only
     * the front camera has it (the row touching the body clearly teal, the next one a little; rear and side cameras
     * none). Those points are taken as not seen: the remembered ground (or the car's picture) shows there instead.
     * `w8` is changed in place (its fourth byte a point); only near the body (within 300 mm of the car's rectangle).
     */
    /**
     * The box no camera sees round the car's body (bird view points: first row, last row, first column, last column),
     * looked for within 400 mm of the car's rectangle; null if there is none. The bird view's car picture is drawn over
     * it (the owner, 18 Dec 2026): about 15 cm past each bumper and 4 cm past each side, a margin to obstacles.
     */
    fun unseenBox(w8: ByteArray, width: Int, height: Int, ext: DoubleArray, carLength: Double, carWidth: Double): IntArray? {
        var r0 = height; var r1 = -1; var c0 = width; var c1 = -1
        for (y in 0 until height) {
            val x = ext[0] - (y + 0.5) / height * (ext[0] + ext[1])
            if (Math.abs(x) > carLength / 2 + 400) continue
            for (c in 0 until width) {
                val z = (c + 0.5) / width * 2 * ext[2] - ext[2]
                if (Math.abs(z) > carWidth / 2 + 400) continue
                if ((w8[(y * width + c) * 4 + 3].toInt() and 255) > 127) continue
                if (y < r0) r0 = y; if (y > r1) r1 = y; if (c < c0) c0 = c; if (c > c1) c1 = c
            }
        }
        return if (r1 < 0) null else intArrayOf(r0, r1, c0, c1)
    }

    fun trimFront(w8: ByteArray, width: Int, height: Int, ext: DoubleArray, carLength: Double, carWidth: Double, rings: Int = 2): Int {
        val seen = BooleanArray(width * height) { i -> (w8[i * 4 + 3].toInt() and 255) > 127 }
        var trimmed = 0
        for (y in 0 until height) {
            val x = ext[0] - (y + 0.5) / height * (ext[0] + ext[1])
            if (Math.abs(x) > carLength / 2 + 300) continue
            for (c in 0 until width) {
                val i = y * width + c
                if (!seen[i]) continue
                val z = (c + 0.5) / width * 2 * ext[2] - ext[2]
                if (Math.abs(z) > carWidth / 2 + 300) continue
                val share = w8[i * 4].toInt() and 255
                val cam = ((if (share >= 128) w8[i * 4 + 1] else w8[i * 4 + 2]).toInt() and 255) / 85
                if (cam != 0) continue
                var near = false
                for (dy in -rings..rings) { for (dx in -rings..rings) {
                    val yy = y + dy; val xx = c + dx
                    if (yy in 0 until height && xx in 0 until width && !seen[yy * width + xx]) { near = true; break }
                }; if (near) break }
                if (near) { w8[i * 4 + 3] = 0; trimmed++ }
            }
        }
        return trimmed
    }
}
