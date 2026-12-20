package com.rcc.birdview

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A roll turned round after the fact must end where the same roll ends when the gear told the truth from the start:
 * the car's place now, and the settled places of the pictures in between.
 */
class WheelOdoTurnedTest {
    private fun drive(told: Boolean, show: Long): Triple<DoubleArray, List<DoubleArray?>, WheelOdo> {
        val odo = WheelOdo(2400.0, 1214.5); odo.lagMs = 40.0
        odo.reverse(0, told); odo.steering(0, 0); odo.wheels(0, 0, 0); odo.pose(0.0)
        var last = odo.pose(500.0)
        val sure = ArrayList<DoubleArray?>()
        var t = 1000L
        while (t <= 9000) {
            // rolling backwards from 1 s on at 37 turns a minute; the steering wheel goes from straight to 200 degrees right between 4 and 6 s
            val rpm = if (t < 3000) (37 * (t - 1000) / 2000).toInt() else 37
            val st = if (t < 4000) 0 else if (t < 6000) (-2000 * (t - 4000) / 2000).toInt() else -2000
            odo.wheels(t, rpm, rpm); odo.steering(t, st)
            if (t == show) odo.picturesShow(t, false)
            last = odo.pose(t.toDouble())
            if (t % 400 == 0L && t >= 3000) sure.add(odo.surePose(t - 200.0))
            t += 40
        }
        return Triple(last, sure, odo)
    }

    @Test fun turnedRoundAfterASecondItEndsWhereTheTruthEnds() {
        val (truth, sureTruth, _) = drive(true, -1)
        val (turned, sureTurned, odo) = drive(false, 2000)
        assertTrue("in reverse now", odo.reversing)
        assertEquals("north", truth[0], turned[0], 15.0); assertEquals("east", truth[1], turned[1], 15.0); assertEquals("heading", truth[2], turned[2], 0.003)
        assertEquals("rolled", truth[3], turned[3], 15.0)
        for (k in sureTruth.indices) {
            val a = sureTruth[k]!!; val b = sureTurned[k]!!
            assertEquals("settled place $k north", a[0], b[0], 15.0); assertEquals("settled place $k east", a[1], b[1], 15.0); assertEquals("settled place $k heading", a[2], b[2], 0.003)
        }
    }
}
