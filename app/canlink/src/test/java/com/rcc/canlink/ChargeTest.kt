package com.rcc.canlink

import org.junit.Assert.assertEquals
import org.junit.Test

/** The charge value against the cluster's readings (245 byte 5, see Car.chargeRaw). */
class ChargeTest {
    @Test fun theClustersReadings() {
        for ((raw, percent) in listOf(45 to 26f, 51 to 31f, 60 to 37f, 85 to 55f, 111 to 76f, 140 to 97f))
            assertEquals("value $raw", percent, Car.chargePercentOf(raw), 0.5f)
    }

    @Test fun neverFallsBackAndStopsAtFull() {
        var last = -1f
        for (raw in 0..255) { val p = Car.chargePercentOf(raw); assert(p >= last) { "falls at $raw" }; last = p }
        assertEquals(100f, Car.chargePercentOf(255), 0f)
    }
}
