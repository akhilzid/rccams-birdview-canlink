package com.rcc.birdview

import java.nio.ByteBuffer

/**
 * How the car has moved between two camera pictures, read from the ground itself: the simulator's method
 * (sim/egomotion.py) in the app. A small grey picture of the ground around the car, seen from above (30 mm a
 * point), is laid onto the one before by a few least-squares steps on the brightness, with three unknowns:
 * forward, sideways, turn. Points that disagree with the rest count for less at every step.
 *
 * The picture comes from the graphics chip as red, green, blue, cover bytes, row 0 = furthest ahead of the car.
 */
class EgoMotion(private val n: Int, private val grid: Float, usable: ByteBuffer) {
    val last = FloatArray(3)                   // forward mm, to the right mm, turn to the right rad: the last movement taken
    @Volatile var agree = 0f                   // share of the points that fitted at the last step
    private val use = BooleanArray(n * n)
    // The points worked on: every second one each way. Every third was tried for speed (16 Dec 2026): from one
    // picture to the next it measured as well, but the same parking spot after a break was no longer recognised
    // (fit 0.04 where every second gives 0.66), so it stays at every second.
    private val idx: IntArray
    @Volatile var stepsRun = 0                 // how many least-squares steps the last picture took
    private var prev = FloatArray(n * n); private var cur = FloatArray(n * n)
    private val tmp = FloatArray(n * n)
    private val gx = FloatArray(n * n)
    private var has = false
    private val cx = n / 2f - 0.5f; private val cy = n / 2f - 0.5f
    private val sxI: FloatArray; private val syI: FloatArray
    private val ev: FloatArray; private val jf: FloatArray; private val jr: FloatArray; private val jt: FloatArray; private val scratch: FloatArray

    init {
        for (i in 0 until n * n) use[i] = usable.get(i).toInt() != 0
        val list = ArrayList<Int>()
        for (row in 2 until n - 2 step 2) for (col in 2 until n - 2 step 2) if (use[row * n + col]) list.add(row * n + col)
        idx = list.toIntArray()
        sxI = FloatArray(idx.size); syI = FloatArray(idx.size); ev = FloatArray(idx.size); jf = FloatArray(idx.size); jr = FloatArray(idx.size); jt = FloatArray(idx.size); scratch = FloatArray(idx.size)
    }

    fun reset() { has = false; last.fill(0f); agree = 0f }

    /** The newest picture taken (grey, blurred), for keeping over a switch-off. */
    fun newest(): FloatArray = prev.copyOf()

    /** Takes a kept picture as "the one before": the next step then measures the movement since it was kept. */
    fun startFrom(kept: FloatArray) { System.arraycopy(kept, 0, prev, 0, n * n); has = true; last.fill(0f) }

    private fun highPass(a: FloatArray): FloatArray {
        // the picture minus its own local average (a box of 13 points run twice each way): what is left is the
        // ground's pattern, without a shadow that has moved or a different exposure
        val r = 6
        var src = a.copyOf(); var dst = FloatArray(n * n)
        for (pass in 0 until 2) {
            for (row in 0 until n) { var sum = 0f; val b = row * n
                for (col in -r..r) sum += src[b + col.coerceIn(0, n - 1)]
                for (col in 0 until n) { dst[b + col] = sum / (2 * r + 1); sum += src[b + (col + r + 1).coerceAtMost(n - 1)] - src[b + (col - r).coerceAtLeast(0)] } }
            val t = src; src = dst; dst = t
            for (col in 0 until n) { var sum = 0f
                for (row in -r..r) sum += src[row.coerceIn(0, n - 1) * n + col]
                for (row in 0 until n) { dst[row * n + col] = sum / (2 * r + 1); sum += src[(row + r + 1).coerceAtMost(n - 1) * n + col] - src[(row - r).coerceAtLeast(0) * n + col] } }
            val u = src; src = dst; dst = u
        }
        return FloatArray(n * n) { a[it] - src[it] }
    }

    /**
     * How well a kept picture, laid onto the newest one by `move`, explains it: 1 = the same ground, 0 = nothing in
     * common (sim/egomotion.py `fit`; measured there: the same parking spot 0.73-1.00, other places under 0.2).
     */
    fun fit(kept: FloatArray, move: FloatArray): Float {
        val a = highPass(kept); val b = highPass(prev)
        val c = Math.cos(move[2].toDouble()); val s = Math.sin(move[2].toDouble())
        var ab = 0.0; var aa = 0.0; var bb = 0.0; var m = 0
        for (k in idx.indices) {
            val p = idx[k]; val row = p / n; val col = p - row * n
            val x = ((cy - row) * grid).toDouble(); val z = ((col - cx) * grid).toDouble()
            val mx = (s * x + c * z + move[1]) / grid + cx; val my = cy - (c * x - s * z + move[0]) / grid
            val ix = Math.floor(mx).toInt(); val iy = Math.floor(my).toInt()
            if (ix < 0 || iy < 0 || ix >= n - 1 || iy >= n - 1) continue
            val q = iy * n + ix
            if (!(use[q] && use[q + 1] && use[q + n] && use[q + n + 1])) continue
            val ax = (mx - ix).toFloat(); val ay = (my - iy).toFloat()
            val va = a[q] * (1 - ax) * (1 - ay) + a[q + 1] * ax * (1 - ay) + a[q + n] * (1 - ax) * ay + a[q + n + 1] * ax * ay
            val vb = b[p]
            ab += va * vb; aa += va * va; bb += vb * vb; m++
        }
        if (m < 150 || aa <= 0.0 || bb <= 0.0) return 0f
        return (ab / Math.sqrt(aa * bb)).toFloat()
    }

    private fun median(v: FloatArray, m: Int): Float {
        System.arraycopy(v, 0, scratch, 0, m)
        java.util.Arrays.sort(scratch, 0, m)
        return scratch[m / 2]
    }

    /** Takes the next picture; returns the movement since the one before (zeros for the first). */
    fun step(rgba: ByteArray, steps: Int = 6): FloatArray {
        // grey, then a light blur (1 4 6 4 1 each way)
        var o = 0
        for (i in 0 until n * n) {
            tmp[i] = 0.299f * (rgba[o].toInt() and 255) + 0.587f * (rgba[o + 1].toInt() and 255) + 0.114f * (rgba[o + 2].toInt() and 255)
            o += 4
        }
        for (row in 0 until n) {
            val b = row * n
            for (col in 0 until 2) { val l2 = b; val l1 = b + Math.max(col - 1, 0); gx[b + col] = (tmp[l2] + 4f * tmp[l1] + 6f * tmp[b + col] + 4f * tmp[b + col + 1] + tmp[b + col + 2]) / 16f }
            for (p in b + 2 until b + n - 2) gx[p] = (tmp[p - 2] + 4f * tmp[p - 1] + 6f * tmp[p] + 4f * tmp[p + 1] + tmp[p + 2]) / 16f
            for (col in n - 2 until n) { val r1 = b + Math.min(col + 1, n - 1); val r2 = b + n - 1; gx[b + col] = (tmp[b + col - 2] + 4f * tmp[b + col - 1] + 6f * tmp[b + col] + 4f * tmp[r1] + tmp[r2]) / 16f }
        }
        for (row in 0 until n) {
            val u2 = Math.max(row - 2, 0) * n; val u1 = Math.max(row - 1, 0) * n; val d1 = Math.min(row + 1, n - 1) * n; val d2 = Math.min(row + 2, n - 1) * n; val b = row * n
            for (col in 0 until n) cur[b + col] = (gx[u2 + col] + 4f * gx[u1 + col] + 6f * gx[b + col] + 4f * gx[d1 + col] + gx[d2 + col]) / 16f
        }
        if (!has) { has = true; val t = prev; prev = cur; cur = t; last.fill(0f); stepsRun = 0; return last }
        // slopes of the new picture, at the points worked on
        for (k in idx.indices) {
            val p = idx[k]
            sxI[k] = ((cur[p - n + 1] + 2f * cur[p + 1] + cur[p + n + 1]) - (cur[p - n - 1] + 2f * cur[p - 1] + cur[p + n - 1])) / 8f
            syI[k] = ((cur[p + n - 1] + 2f * cur[p + n] + cur[p + n + 1]) - (cur[p - n - 1] + 2f * cur[p - n] + cur[p - n + 1])) / 8f
        }
        var f = last[0].toDouble(); var r = last[1].toDouble(); var t = last[2].toDouble()
        var share = 0f
        var failed = false
        var ran = 0
        val tol = if (steps > 6) 0.05 else 0.15
        for (step in 0 until steps) {
            ran++
            val c = Math.cos(t); val s = Math.sin(t)
            var m = 0
            for (k in idx.indices) {
                val p = idx[k]; val row = p / n; val col = p - row * n
                val x = ((cy - row) * grid).toDouble(); val z = ((col - cx) * grid).toDouble()
                // a point of the ground seen here now was there before: turned by the car's turn, moved by its movement
                val x0 = c * x - s * z + f; val z0 = s * x + c * z + r
                val mx = z0 / grid + cx; val my = cy - x0 / grid
                val ix = Math.floor(mx).toInt(); val iy = Math.floor(my).toInt()
                if (ix < 0 || iy < 0 || ix >= n - 1 || iy >= n - 1) continue
                val q = iy * n + ix
                if (!(use[q] && use[q + 1] && use[q + n] && use[q + n + 1])) continue
                val ax = (mx - ix).toFloat(); val ay = (my - iy).toFloat()
                val was = prev[q] * (1 - ax) * (1 - ay) + prev[q + 1] * ax * (1 - ay) + prev[q + n] * (1 - ax) * ay + prev[q + n + 1] * ax * ay
                ev[m] = cur[p] - was
                val sx = sxI[k]; val sy = syI[k]
                jf[m] = -sy / grid; jr[m] = sx / grid
                jt[m] = ((sx * (c * x - s * z) + sy * (s * x + c * z)) / grid).toFloat()
                m++
            }
            if (m < 150) { failed = true; break }
            val mid = median(ev, m)
            for (k in 0 until m) { ev[k] -= mid; tmp[k] = Math.abs(ev[k]) }
            val spread = 1.5f * (median(tmp, m) + 0.5f)
            var a00 = 1e-6; var a01 = 0.0; var a02 = 0.0; var a11 = 1e-6; var a12 = 0.0; var a22 = 1e-2
            var b0 = 0.0; var b1 = 0.0; var b2 = 0.0
            var fit = 0
            for (k in 0 until m) {
                val e = ev[k]; val q = e / (2f * spread); val w = 1.0 / (1.0 + q * q)
                if (Math.abs(e) < 2.5f * spread) fit++
                val u = jf[k].toDouble(); val v = jr[k].toDouble(); val o = jt[k].toDouble()
                a00 += w * u * u; a01 += w * u * v; a02 += w * u * o; a11 += w * v * v; a12 += w * v * o; a22 += w * o * o
                b0 += w * u * e; b1 += w * v * e; b2 += w * o * e
            }
            share = fit.toFloat() / m
            // three equations, three unknowns
            val det = a00 * (a11 * a22 - a12 * a12) - a01 * (a01 * a22 - a12 * a02) + a02 * (a01 * a12 - a11 * a02)
            if (Math.abs(det) < 1e-30) { failed = true; break }
            val d0 = (b0 * (a11 * a22 - a12 * a12) - a01 * (b1 * a22 - a12 * b2) + a02 * (b1 * a12 - a11 * b2)) / det
            val d1 = (a00 * (b1 * a22 - a12 * b2) - b0 * (a01 * a22 - a12 * a02) + a02 * (a01 * b2 - b1 * a02)) / det
            val d2 = (a00 * (a11 * b2 - b1 * a12) - a01 * (a01 * b2 - b1 * a02) + b0 * (a01 * a12 - a11 * a02)) / det
            f += d0; r += d1; t += d2
            // settled: to 0.15 mm from one picture to the next (a standing car then takes one or two steps, not all
            // six), to 0.05 mm for the longer look after a break
            if (Math.abs(d0) < tol && Math.abs(d1) < tol && Math.abs(d2) < tol * 4e-4) break
        }
        agree = if (failed) 0f else share
        stepsRun = ran
        // pictures that do not fit one another: assume the car carries on as before
        if (!failed && share >= 0.35f) { last[0] = f.toFloat(); last[1] = r.toFloat(); last[2] = t.toFloat() }
        val sw = prev; prev = cur; cur = sw
        return last
    }
}
