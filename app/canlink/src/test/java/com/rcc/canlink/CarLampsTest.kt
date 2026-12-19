package com.rcc.canlink

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Which lamps the car's picture shows lit (CarLamps.of), from the car's own messages. */
class CarLampsTest {
    private fun msg(vararg b: Int) = ByteArray(8) { if (it < b.size) b[it].toByte() else 0 }

    @Test fun anIndicatorCounts_throughTheDarkHalfOfItsFlash_andEndsAfterIt() {
        val c = Car()
        assertFalse(CarLamps.of(c).indicating)
        c.can(0x2D2, msg(0, 0x10))                                   // the right one comes on
        val on = c.rightLitAt
        assertTrue(on != 0L)
        assertEquals(CarLamps(right = true), CarLamps.of(c, on + 100))
        c.can(0x2D2, msg(0, 0x00))                                   // the dark half
        assertTrue("still indicating in the dark half", CarLamps.of(c, on + 500).right)
        assertFalse(CarLamps.of(c, on + 500).left)
        assertFalse("ended", CarLamps.of(c, on + CarLamps.HOLD_MS + 1).right)
        c.can(0x2D2, msg(0, 0x90))                                   // both: hazard
        CarLamps.of(c, c.leftLitAt + 10).let { assertTrue(it.left && it.right) }
    }

    @Test fun theOtherLamps_areAsTheCarSays() {
        val c = Car()
        c.can(0x2D2, msg(0, 0x01, 0x80))                             // park lamps, brake
        c.can(0x2D0, msg(0, 0x40, 0, 0x80))                          // reverse engaged, headlamps
        c.can(0x3B2, msg(0, 0, 0, 0, 0x10))                          // daytime lamps
        assertEquals(CarLamps(park = true, head = true, drl = true, brake = true, reverse = true), CarLamps.of(c, CarLamps.steadyMs() + 5000))
    }

    @Test fun wordsForTryingIt() {
        assertNull(CarLamps.parse("off"))
        assertEquals(CarLamps(left = true, right = true, brake = true), CarLamps.parse("hazard,brake"))
        assertEquals("headlamps are on with the park lamps", CarLamps(park = true, head = true), CarLamps.parse("head"))
    }
}
