package com.rcc.canlink

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

/** The rear parking sensors' distances (2C8) and "measuring" (2C6), with bytes as seen on 17 Dec 2026. */
class ParkTest {
    private fun b(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }

    @Test fun distancesAndMeasuring() {
        val car = Car(); val told = ArrayList<String>(); car.onChange = { told.add(it) }
        car.can(0x2C8, b(0xFF, 0xFF, 0xFF, 0xFF, 0x3C, 0, 0, 0))
        assertArrayEquals(intArrayOf(0, 0), car.parkCm)
        car.can(0x2C8, b(0x4D, 0x3F, 0xFF, 0xFF, 0x3C, 0, 0, 0))
        assertArrayEquals(intArrayOf(77, 63), car.parkCm)
        car.can(0x2C8, b(0x4D, 0x3F, 0xFF, 0xFF, 0x3C, 0, 0, 0))          // the same again tells nothing
        assertEquals(2, told.count { it == "parkCm" })
        car.can(0x2C6, b(0x40, 0x04, 0x03, 0x06, 0, 0, 0, 0x10))
        assertEquals(true, car.parkActive)
        car.can(0x2C6, b(0x00, 0x00, 0x00, 0x0A, 0, 0, 0, 0x10))          // in D: still measuring
        assertEquals(true, car.parkActive)
        car.can(0x2C6, b(0x00, 0x00, 0x00, 0x00, 0, 0, 0, 0x10))
        assertEquals(false, car.parkActive)
    }

    @Test fun wantedFromTheAdapter() {
        assertEquals(true, 0x2C8 in Car.WANTED && 0x2C6 in Car.WANTED)
    }
}
