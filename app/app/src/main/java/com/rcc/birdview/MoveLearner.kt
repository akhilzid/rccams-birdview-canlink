package com.rcc.birdview

/**
 * Learns, from the pictures, how far off the wheels' movement is (18 Dec 2026: the remembered ground came out in
 * strips each a little shifted against the last, "double vision"; painting only near the car made it worse, so the
 * movement between two paintings does not quite match the picture). For now it only says what it finds (the log);
 * nothing it learns is used.
 *
 * Fed by the ground memory: for every picture, how far the wheels had moved the memory along the car by then
 * (`record`, a running total in mm, minus while going backwards); and for every pair of pictures the pictures
 * themselves measured well, how far they say the car moved along (`measure`). Over a stretch of driving it finds the
 * factor that makes the two agree, and the time offset at which they agree best: the wheels' running total is read
 * at (picture time - offset), offsets from -200 to +200 ms. Plus means the memory moves ahead of the pictures.
 * No Android in it, so that it can be tried in a plain test.
 */
class MoveLearner {
    private val n = 1024
    // the last n pictures' records in the order they came (a ring): picture number, time, wheels' running total
    private val seqs = LongArray(n); private val ts = DoubleArray(n); private val ds = DoubleArray(n)
    private var count = 0; private var head = 0          // records held; where the next goes
    private class M(val ta: Double, val tb: Double, val pic: Double)
    private val window = ArrayList<M>()
    private val shifts = IntArray(21) { -200 + 20 * it }
    // the whole drive: for each offset, the sums of picture x wheels, wheels squared, pictures squared, and wheels moved
    private val allPw = DoubleArray(shifts.size); private val allWw = DoubleArray(shifts.size); private val allPp = DoubleArray(shifts.size)
    private var allMm = 0.0; private var allN = 0

    /** Picture `seq` (they count up) was shown at `tMs`, the wheels having moved the memory `dMm` along in all by then. */
    fun record(seq: Long, tMs: Double, dMm: Double) {
        if (count > 0 && seq <= seqs[idx(count - 1)]) return
        seqs[head] = seq; ts[head] = tMs; ds[head] = dMm
        head = (head + 1) % n; if (count < n) count++
    }
    private fun idx(i: Int) = ((head - count + i) % n + n) % n           // the i-th oldest record

    /** The pictures measured the car `picMm` along from picture `seqA` to `seqB`. */
    fun measure(seqA: Long, seqB: Long, picMm: Double) {
        val a = find(seqA); val b = find(seqB)
        if (a < 0 || b < 0) return
        window.add(M(ts[a], ts[b], picMm))
        if (window.size > 2000) window.removeAt(0)
    }
    private fun find(seq: Long): Int {
        var lo = 0; var hi = count - 1
        while (lo <= hi) { val m = (lo + hi) ushr 1; val v = seqs[idx(m)]; if (v == seq) return idx(m); if (v < seq) lo = m + 1 else hi = m - 1 }
        return -1
    }

    /** The wheels' running total at time `t`, between the pictures' records (NaN outside them). */
    private fun dAt(t: Double): Double {
        if (count < 2 || t < ts[idx(0)] || t > ts[idx(count - 1)]) return Double.NaN
        var lo = 0; var hi = count - 1
        while (hi - lo > 1) { val m = (lo + hi) ushr 1; if (ts[idx(m)] <= t) lo = m else hi = m }
        val ka = idx(lo); val kb = idx(hi)
        val span = ts[kb] - ts[ka]
        return if (span <= 0) ds[ka] else ds[ka] + (ds[kb] - ds[ka]) * (t - ts[ka]) / span
    }

    class Result(val pictures: Int, val metres: Double, val ratio: Double, val shiftMs: Int, val errAt0: Double, val errBest: Double)

    private fun fit(pw: DoubleArray, ww: DoubleArray, pp: DoubleArray, count: Int, metres: Double): Result? {
        var best = -1; var bestErr = Double.MAX_VALUE
        for (i in shifts.indices) {
            if (ww[i] <= 0.0) continue
            val err = pp[i] - pw[i] * pw[i] / ww[i]
            if (err < bestErr) { bestErr = err; best = i }
        }
        if (best < 0) return null
        val i0 = shifts.indexOf(0)
        val e0 = if (ww[i0] > 0) pp[i0] - pw[i0] * pw[i0] / ww[i0] else Double.NaN
        return Result(count, metres, pw[best] / ww[best], shifts[best], Math.sqrt(maxOf(e0, 0.0) / count), Math.sqrt(maxOf(bestErr, 0.0) / count))
    }

    /**
     * The stretch measured since the last call, if there is enough of it (30 pairs, half a metre), else null; the
     * stretch is then started afresh. Its sums are also added to the whole drive's (`drive`).
     */
    fun stretch(): Result? {
        val m = ArrayList(window); window.clear()
        if (m.size < 30) return null
        val pw = DoubleArray(shifts.size); val ww = DoubleArray(shifts.size); val pp = DoubleArray(shifts.size); var moved = 0.0
        for (x in m) {
            for ((i, s) in shifts.withIndex()) {
                val a = dAt(x.ta - s); val b = dAt(x.tb - s)
                if (a.isNaN() || b.isNaN()) continue
                val w = b - a
                pw[i] += x.pic * w; ww[i] += w * w; pp[i] += x.pic * x.pic
            }
            moved += Math.abs(x.pic)
        }
        if (moved < 500.0) return null
        for (i in shifts.indices) { allPw[i] += pw[i]; allWw[i] += ww[i]; allPp[i] += pp[i] }
        allMm += moved; allN += m.size
        return fit(pw, ww, pp, m.size, moved / 1000.0)
    }

    /** The whole drive so far. */
    fun drive(): Result? = if (allN < 30) null else fit(allPw, allWw, allPp, allN, allMm / 1000.0)
}
