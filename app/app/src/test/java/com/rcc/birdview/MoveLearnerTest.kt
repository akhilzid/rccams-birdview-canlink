package com.rcc.birdview

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test

/** The learner finds a distance factor and a time offset planted in a made-up stop-and-go drive. */
class MoveLearnerTest {
    @Test fun findsThePlantedFactorAndOffset() {
        // true movement: stop and go at parking speed, 25 pictures a second for 20 s
        fun along(t: Double): Double {                     // mm, running total of the true movement at time t (ms)
            var d = 0.0; var x = 0.0
            while (x < t) { val v = 600.0 * Math.max(0.0, Math.sin(x / 1500.0)); d += v * Math.min(20.0, t - x) / 1000.0; x += 20.0 }
            return d
        }
        val learner = MoveLearner()
        val shift = 60.0                                    // the memory's movement 60 ms ahead of the pictures
        val factor = 1.05                                   // the pictures say 5 % more than the wheels
        for (k in 0 until 500) {
            val t = 1000.0 + k * 40.0
            learner.record(k.toLong(), t, along(t + shift) / factor)
            if (k >= 2 && k % 2 == 0) learner.measure(k - 2L, k.toLong(), along(t) - along(t - 80.0))
        }
        val r = learner.stretch()
        assertNotNull(r)
        assertEquals(factor, r!!.ratio, 0.01)
        assertEquals(60, r.shiftMs)
        assertNotNull(learner.drive())
    }

    @Test fun tooLittleSaysNothing() {
        val learner = MoveLearner()
        for (k in 0 until 20) { learner.record(k.toLong(), k * 40.0, k * 10.0); if (k >= 2) learner.measure(k - 2L, k.toLong(), 20.0) }
        assertEquals(null, learner.stretch())
    }
}
