package com.rcc.canlink

import org.junit.Assert.assertEquals
import org.junit.Test

/** The picture shape asked of the phone, and the height the picture then needs (see AaShape). */
class AaShapeTest {
    @Test fun theStockAppsOwnValues_comeOutNearEnough() {
        assertEquals("1.000", AaShape.ratioFor(1280, 720))
        assertEquals("0.900", AaShape.ratioFor(1280, 800))       // the stock app writes 0.895
        assertEquals(0.93, AaShape.ratioFor(1024, 600).toDouble(), 0.04)
    }

    @Test fun theHomesOwnArea() {
        // with the stereo's bottom bar showing: 590 high
        assertEquals("0.915", AaShape.wanted(true, false))
        assertEquals(590.0, AaShape.heightFor(AaShape.W, 0.915f).toDouble(), 1.0)
        // without it: 650 high, to the screen's edge
        assertEquals(650, AaShape.highMost(true))
        assertEquals("0.831", AaShape.wanted(true, true))
        assertEquals(650.0, AaShape.heightFor(AaShape.W, 0.831f).toDouble(), 1.0)
        assertEquals("a plain picture stays 16:9", 540, AaShape.heightFor(AaShape.W, 1f))
        assertEquals("1", AaShape.wanted(false, true))
    }
}
