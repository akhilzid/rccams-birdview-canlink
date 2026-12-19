package com.rcc.birdview

import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Painting at the settled place (WheelOdo.surePose) against painting at the place carried on to the picture's moment
 * (WheelOdo.pose), on the arrival of 18 Dec 2026 (see WheelOdoPulsesTest). What makes seams in the remembered
 * ground is not how far a painting's place is off, but how much that differs from the painting before it: the "jump".
 */
class WheelOdoSureTest {
    private fun lines() = javaClass.getResourceAsStream("/wheelodo_arrival.txt")!!.bufferedReader().readLines().filter { it.isNotEmpty() && it[0] != '#' }

    private class Jumps(val rms: Double, val worst: Double, val paints: Int)

    /** Every second picture is painted (as the app does). Its place as carried on, against its place once settled. */
    private fun jumps(smoothMs: Double): Jumps {
        val odo = WheelOdo(2400.0, 1214.0); odo.lagMs = 40.0; odo.smoothMs = smoothMs
        val waiting = ArrayDeque<Pair<Double, DoubleArray>>()
        val off = ArrayList<DoubleArray>()           // carried-on place minus settled place, along and across the car (mm)
        var prevT = Double.NaN; var k = 0
        for (l in lines()) {
            val c = l.split(','); val t = c[1].toDouble()
            when (c[0]) {
                "W" -> { odo.wheels(Math.round(t), c[2].toInt(), c[3].toInt()); odo.pulsesHeard(Math.round(t)) }
                "P" -> odo.pulses(Math.round(t), c[2].toLong(), c[3].toLong())
                "S" -> odo.steering(Math.round(t), c[2].toInt())
                "G" -> odo.reverse(Math.round(t), c[2] == "1")
                "F" -> {
                    if (!prevT.isNaN()) odo.move(prevT, t)
                    prevT = t
                    if (k++ % 2 == 0) waiting.addLast(Pair(t, odo.lastMoved() ?: odo.pose(t)))
                    while (waiting.isNotEmpty() && waiting.first().first <= odo.sureUntil) {
                        val (tp, carried) = waiting.removeFirst()
                        val sure = odo.surePose(tp) ?: continue
                        val dx = carried[0] - sure[0]; val dz = carried[1] - sure[1]; val c0 = Math.cos(sure[2]); val s0 = Math.sin(sure[2])
                        off.add(doubleArrayOf(c0 * dx + s0 * dz, -s0 * dx + c0 * dz))
                    }
                }
            }
        }
        var sq = 0.0; var worst = 0.0
        for (i in 1 until off.size) { val j = Math.hypot(off[i][0] - off[i - 1][0], off[i][1] - off[i - 1][1]); sq += j * j; worst = maxOf(worst, j) }
        return Jumps(Math.sqrt(sq / (off.size - 1)), worst, off.size)
    }

    @Test fun settledPlacesDoNotJump() {
        val before = jumps(0.0); val smoothed = jumps(WheelOdo.SMOOTH_MS)
        println("carried on with the last gap's speed: jump %.1f mm rms, worst %.1f mm over %d paintings".format(before.rms, before.worst, before.paints))
        println("carried on with the smoothed speed:   jump %.1f mm rms, worst %.1f mm".format(smoothed.rms, smoothed.worst))
        // settled places jump by nothing against themselves: that is the point of painting with them
        assertTrue(before.paints > 100)
        assertTrue("smoothing the carried-on speed lessens the jump: ${smoothed.rms} vs ${before.rms}", smoothed.rms < before.rms)
    }

    @Test fun surePoseOnlyForSettledMoments() {
        val odo = WheelOdo(2400.0, 0.0); odo.lagMs = 40.0
        odo.wheels(0, 100, 100); odo.steering(0, -13)
        for (t in 0..2000 step 40) { odo.wheels(t.toLong(), 100, 100); odo.pose(t.toDouble()) }
        val until = odo.sureUntil
        assertTrue(until in 1900.0..2000.0)
        assertNull(odo.surePose(until + 50.0))
        val a = odo.surePose(1000.0); val b = odo.surePose(1500.0)
        assertNotNull(a); assertNotNull(b)
        // 100 turns a minute: 3007 mm/s; half a second is about 1.5 m
        val d = Math.hypot(b!![0] - a!![0], b[1] - a[1])
        assertTrue("moved $d mm", Math.abs(d - 1503.0) < 20.0)
    }
}
