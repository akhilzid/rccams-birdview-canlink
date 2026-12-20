package com.rcc.birdview

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The charging lid by its colour, with what the left mirror camera showed on 20 Dec 2026 (recordings of the charge). */
class LidWatchTest {
    @Test fun theLitLidIsBlueTheShadowedWingAndGreyThingsAreNot() {
        assertTrue("the open lid's patch, as recorded (red 6, green 52, blue 103)", LidWatch.blue(6, 52, 103))
        assertFalse("the wing in shadow with the lid shut (11, 6, 11)", LidWatch.blue(11, 6, 11))
        assertFalse("a hand before the camera (52, 50, 58)", LidWatch.blue(52, 50, 58))
        assertFalse("pale paving", LidWatch.blue(170, 160, 150))
        assertFalse("a red shirt", LidWatch.blue(200, 40, 50))
        assertFalse("green leaves", LidWatch.blue(40, 150, 60))
        assertTrue("the same blue in brighter light", LidWatch.blue(20, 110, 210))
        // outdoors, the same afternoon
        assertTrue("the open lid in the car's own shade (16, 20, 35)", LidWatch.blue(16, 20, 35))
        assertTrue("the lid a hand's width open, pale (48, 56, 68)", LidWatch.blue(48, 56, 68))
        assertFalse("the fence and gravel behind the shut lid (56, 58, 59)", LidWatch.blue(56, 58, 59))
    }

    private fun square(patch: IntArray, round: IntArray): IntArray {
        val n = LidWatch.N; val out = IntArray(n * n * 3)
        for (y in 0 until n) for (x in 0 until n) {
            val dx = ((x + 0.5f) / n * 2f - 1f) * LidWatch.REACH; val dy = ((y + 0.5f) / n * 2f - 1f) * LidWatch.REACH
            val c = if (Math.hypot(dx.toDouble(), dy.toDouble()) <= LidWatch.RADIUS) patch else round
            for (k in 0..2) out[(y * n + x) * 3 + k] = c[k]
        }
        return out
    }

    @Test fun openOnlyWhenThePatchIsBlueAndTheRingIsNot() {
        val blue = intArrayOf(6, 52, 103); val dark = intArrayOf(14, 11, 17); val wall = intArrayOf(120, 100, 90)
        var s = LidWatch.shares(square(blue, wall), LidWatch.N, LidWatch.REACH)
        assertEquals(1f, s[0], 0.01f); assertEquals(0f, s[1], 0.01f); assertTrue("the lid open", LidWatch.open(s[0], s[1]))
        s = LidWatch.shares(square(dark, wall), LidWatch.N, LidWatch.REACH)
        assertFalse("the lid shut", LidWatch.open(s[0], s[1]))
        s = LidWatch.shares(square(blue, blue), LidWatch.N, LidWatch.REACH)
        assertFalse("a blue wall or car beside the wing colours the ring too: not the lid", LidWatch.open(s[0], s[1]))
        s = LidWatch.shares(square(dark, dark), LidWatch.N, LidWatch.REACH)
        assertFalse("in the dark nothing is seen open", LidWatch.open(s[0], s[1]))
        assertTrue("as measured with the lid open: 93 % and 7 %", LidWatch.open(0.93f, 0.07f))
        assertTrue("outdoors, open: 72 % and 15 %", LidWatch.open(0.72f, 0.15f))
        assertTrue("outdoors, a hand's width open: 40 % and 12 %", LidWatch.open(0.40f, 0.12f))
        assertTrue("... and 51 % and 21 %", LidWatch.open(0.51f, 0.21f))
        assertFalse("outdoors, shut: 4 % and 5 %", LidWatch.open(0.04f, 0.05f))
        assertFalse("a bluish shadow over the patch and the ring alike", LidWatch.open(0.6f, 0.5f))
    }
}
