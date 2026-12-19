package com.rcc.birdview

import org.junit.Assert.assertEquals
import org.junit.Test

/** The car's distances in cm put into the steps the colours and the gauge go by (bounds from the recordings of 17 Dec 2026). */
class ParkCmTest {
    @Test fun stepsOfCm() {
        assertEquals(0, Guide.parkStepOfCm(0))
        assertEquals(1, Guide.parkStepOfCm(25))
        assertEquals(2, Guide.parkStepOfCm(38))
        assertEquals(3, Guide.parkStepOfCm(47))
        assertEquals(4, Guide.parkStepOfCm(68))
        assertEquals(5, Guide.parkStepOfCm(87))
        assertEquals(6, Guide.parkStepOfCm(118))
    }

    @Test fun stepTableFollowsTheCm() {
        // the arc drawn for a step lies within what that step was seen with
        for (step in 1..6) assertEquals(step, Guide.parkStepOfCm((Guide.PARK_MM[step] / 10).toInt()))
    }
}
