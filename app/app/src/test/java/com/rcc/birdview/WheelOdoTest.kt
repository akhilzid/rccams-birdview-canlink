package com.rcc.birdview

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The movement from wheels and steering, run over the roll of 17 Dec 2026 (forward 3.4 m, a pause, back),
 * against the same model in Python (sim/wheelodo.py (not included)), which was tried on the recordings first. The values come in
 * the order and at the times they reached the stereo; the pictures ask for the car's place as they did then.
 */
class WheelOdoTest {
    private fun lines() = javaClass.getResourceAsStream("/wheelodo_roll.txt")!!.bufferedReader().readLines().filter { it.isNotEmpty() && it[0] != '#' }

    @Test fun theRollAsThePythonModelHasIt() {
        val odo = WheelOdo(2400.0, 1214.5)
        var worst = 0.0; var worstTurn = 0.0; var pictures = 0; var furthest = 0.0; var end = 0.0
        for (l in lines()) {
            val c = l.split(',')
            val t = c[1].toDouble()
            when (c[0]) {
                "W" -> odo.wheels(Math.round(t), c[2].toInt(), c[3].toInt())
                "S" -> odo.steering(Math.round(t), c[2].toInt())
                "G" -> odo.reverse(Math.round(t), c[2] == "1")
                "F" -> {
                    val p = odo.pose(t)
                    worst = maxOf(worst, Math.hypot(p[0] - c[2].toDouble(), p[1] - c[3].toDouble())); worstTurn = maxOf(worstTurn, Math.abs(p[2] - c[4].toDouble()))
                    furthest = maxOf(furthest, p[0]); end = p[0]; pictures++
                }
            }
        }
        assertTrue("pictures asked: $pictures", pictures > 500)
        // (the values' arrival times are whole milliseconds here, fractions there: a few mm at most)
        assertTrue("never more than 8 mm from the Python model (was $worst)", worst < 8.0)
        assertTrue("heading as the Python model's (off by $worstTurn rad at most)", worstTurn < 1e-4)
        // the car's middle starts 1214.5 mm ahead of the rear axle; the wheels counted 3.37 m forward and 3.29 m back
        assertEquals("forward by the roll's length", 1214.5 + 3340.0, furthest, 40.0)
        assertEquals("and nearly back to the start", 1214.5 + 250.0, end, 60.0)
    }

    @Test fun aStandingCarStaysWhereItIs() {
        val odo = WheelOdo(2400.0, 1214.5)
        odo.wheels(0, 0, 0); odo.steering(0, 2500)
        val a = odo.pose(1000.0); val b = odo.pose(60_000.0)
        assertEquals(a[0], b[0], 1e-9); assertEquals(a[2], b[2], 1e-9)
    }

    @Test fun whatHasNotArrivedIsCarriedOnAsTheLastValuesSay() {
        // a steady 60 turns a minute, straight: 1.804 m a second from the first moment asked, though the values are 0.4 s old
        val odo = WheelOdo(2400.0, 1214.5)
        odo.steering(0, -13); odo.wheels(0, 60, 60)
        val a = odo.pose(1000.0); val b = odo.pose(2000.0)
        assertEquals(1804.0, b[0] - a[0], 0.5)
        // in reverse the same, backwards
        odo.reverse(2000, true)
        val c = odo.pose(3000.0); val d = odo.pose(4000.0)
        assertEquals(-1804.0, d[0] - c[0], 0.5)
    }

    @Test fun notAskedForSecondsIsAPauseNotAJump() {
        // another view showed for ten seconds while the car drove on: the place does not leap by those ten seconds
        val odo = WheelOdo(2400.0, 1214.5)
        odo.steering(0, -13); odo.wheels(0, 60, 60)
        val a = odo.pose(1000.0); val b = odo.pose(11_000.0)
        assertTrue("moved on by no more than the bridged 0.4 s: ${b[0] - a[0]}", Math.abs(b[0] - a[0]) < 1.0)
        val c = odo.pose(11_040.0)
        assertEquals(1804.0 * 0.040, c[0] - b[0], 0.5)
    }

    @Test fun fullLockRunsTheCircleMeasuredOnTheCar() {
        // steering wheel 540 degrees to the left: the rear axle's middle on a circle of about 3.7 m (17 Dec 2026)
        val odo = WheelOdo(2400.0, 0.0)
        odo.steering(0, 5400); odo.wheels(0, 30, 30)
        val a = odo.pose(1000.0)
        var b = a
        for (k in 1..250) b = odo.pose(1000.0 + 40.0 * k)          // asked picture by picture, as the ground memory does
        val run = 30 * WheelOdo.TYRE_ROUND / 60.0 * 10.0
        val radius = run / Math.abs(b[2] - a[2])
        assertTrue("turned to the left (heading counts to the right): ${b[2] - a[2]}", b[2] < a[2])
        assertEquals(3700.0, radius, 200.0)
    }
}
