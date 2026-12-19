package com.rcc.birdview

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The distance from the rear wheels' pulse counters (WheelOdo.pulses), in place of the speed message. */
class WheelOdoPulsesTest {
    private fun lines() = javaClass.getResourceAsStream("/wheelodo_arrival.txt")!!.bufferedReader().readLines().filter { it.isNotEmpty() && it[0] != '#' }

    /** Runs the arrival of 18 Dec 2026; with `counters` false the P lines are left out (the speed message alone). */
    private fun arrival(counters: Boolean): Triple<Double, Double, Boolean> {
        val odo = WheelOdo(2400.0, 0.0)           // the rear axle's middle: its path is what the wheels measure
        odo.lagMs = 40.0
        var prev: DoubleArray? = null; var prevT = 0.0; var forward = 0.0; var reversed = false; var standStart: DoubleArray? = null; var standMove = 0.0
        var counted = false
        for (l in lines()) {
            val c = l.split(','); val t = c[1].toDouble()
            when (c[0]) {
                "W" -> { odo.wheels(Math.round(t), c[2].toInt(), c[3].toInt()); if (counters) odo.pulsesHeard(Math.round(t)) }   // CAN Link's MOTION carries both
                "P" -> if (counters) odo.pulses(Math.round(t), c[2].toLong(), c[3].toLong())
                "S" -> odo.steering(Math.round(t), c[2].toInt())
                "G" -> { odo.reverse(Math.round(t), c[2] == "1"); if (c[2] == "1") reversed = true }
                "F" -> {
                    // forward along the car, signed (the not-yet-told part is carried on and taken back picture by picture)
                    if (prev != null && !reversed) forward += odo.move(prevT, t)[0]
                    val p = odo.pose(t)
                    // standing: from a second after the wheels stopped (54.0 s) until reverse (56.4 s)
                    if (t in 55_200.0..56_300.0) { if (standStart == null) standStart = p else standMove = maxOf(standMove, Math.hypot(p[0] - standStart[0], p[1] - standStart[1])) }
                    if (odo.byPulses) counted = true
                    prev = p; prevT = t
                }
            }
        }
        return Triple(forward, standMove, counted)
    }

    @Test fun theArrivalBeforeTheStopRunsTheCountersDistance() {
        val (byCounters, still, counted) = arrival(true)
        val (bySpeed, _, _) = arrival(false)
        assertTrue("the counters were used", counted)
        // the rear wheels' counters turned about 9970 mm from the extract's start to the stop (bus times, 9828 from the first counter
        // message after the start; the pictures ask a little later and the first 0.2 s go by the speed message)
        assertEquals(9970.0, byCounters, 9970.0 * 0.015)
        assertTrue("standing still after the stop: moved $still mm", still < 5.0)
        // with full-rate values the speed message gives the same within 1 % on this arrival (measured 10011 against 10023)
        assertEquals(byCounters, bySpeed, byCounters * 0.01)
    }

    /** Heading change (to the right, degrees) from the first picture to the stop: by the odometry, and by the rear counters alone. */
    private fun turns(counters: Boolean): Pair<Double, Double> {
        val odo = WheelOdo(2400.0, 0.0); odo.lagMs = 40.0
        var h0 = Double.NaN; var h1 = 0.0; var reversed = false
        var l0 = -1L; var r0 = 0L; var l1 = 0L; var r1 = 0L
        for (l in lines()) {
            val c = l.split(','); val t = c[1].toDouble()
            when (c[0]) {
                "W" -> { odo.wheels(Math.round(t), c[2].toInt(), c[3].toInt()); if (counters) odo.pulsesHeard(Math.round(t)) }
                "P" -> { if (counters) odo.pulses(Math.round(t), c[2].toLong(), c[3].toLong()); if (!reversed) { if (l0 < 0) { l0 = c[2].toLong(); r0 = c[3].toLong() }; l1 = c[2].toLong(); r1 = c[3].toLong() } }
                "S" -> odo.steering(Math.round(t), c[2].toInt())
                "G" -> { odo.reverse(Math.round(t), c[2] == "1"); if (c[2] == "1") reversed = true }
                "F" -> if (!reversed && t < 56_300.0) { val p = odo.pose(t); if (h0.isNaN()) h0 = p[2]; h1 = p[2]}
            }
        }
        val wheels = Math.toDegrees(((l1 - l0) - (r1 - r0)) * WheelOdo.MM_A_PULSE / WheelOdo.REAR_TRACK)
        return Pair(Math.toDegrees(h1 - h0), wheels)
    }

    @Test fun theTurnIntoTheSpotIsKeptToTheWheels() {
        val (blended, wheels) = turns(true)
        val (steering, _) = turns(false)
        // the right turn into the spot: the rear wheels said 91.8 degrees. Blended, the heading followed the wheels within
        // about 1.5 degrees the whole way (traced: 87.5 against 87.5 at 53 s); it ends within two pulses of difference
        // (one pulse is 0.86 degrees), the last half metre at full lock not being driven out before the stop. The
        // steering model alone came out as close on this arrival (91.9).
        assertEquals("blended $blended, wheels $wheels, steering alone $steering", wheels, blended, 2.0)
        assertEquals(wheels, steering, 2.0)
    }

    @Test fun aSteadyTurnASecondIsOneTyreRound() {
        // 86 pulses a second on each rear wheel, told every 100 ms: one turn of the wheel a second
        val odo = WheelOdo(2400.0, 0.0); odo.lagMs = 40.0
        odo.steering(0, -13)
        var n = 0L
        for (k in 0..40) { odo.pulses(k * 100L, n, n); n += if (k % 5 % 2 == 0) 9 else 8 }   // 9, 8, 9, 8, 9: 8.6 a tenth on average
        val a = odo.pose(1500.0); val b = odo.pose(2500.0)
        assertEquals(WheelOdo.TYRE_ROUND, b[0] - a[0], WheelOdo.TYRE_ROUND * 0.02)
        assertTrue(odo.byPulses)
    }

    @Test fun whenTheCountersStopTheCarStands() {
        val odo = WheelOdo(2400.0, 0.0); odo.lagMs = 40.0
        odo.steering(0, -13); odo.wheels(0, 60, 60)
        for (k in 0..10) odo.pulses(k * 100L, k * 9L, k * 9L)
        // the counters do not change after 1 s, though CAN Link goes on telling them (and the speed message, smoothed, would still say 60)
        for (k in 11..50) odo.pulsesHeard(k * 100L)
        val a = odo.pose(2000.0); val b = odo.pose(4000.0)
        assertEquals(a[0], b[0], 1e-6)
    }
}
