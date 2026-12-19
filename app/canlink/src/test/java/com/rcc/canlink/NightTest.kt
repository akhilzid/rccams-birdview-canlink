package com.rcc.canlink

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Calendar
import java.util.TimeZone

/** Day or night for the home's night look (Night.kt), and the trip card's sums (TripToday.Sums). */
class NightTest {
    private fun utc(y: Int, mo: Int, d: Int, h: Int, mi: Int) =
        Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply { clear(); set(y, mo - 1, d, h, mi) }.timeInMillis

    @Test fun theSun_isHighAtNoon_andDownAtMidnight() {
        // on the equator at the Greenwich line, at an equinox: overhead at noon, straight below at midnight
        assertTrue(Night.sunHeight(0.0, 0.0, utc(2026, 3, 20, 12, 0)) > 85.0)
        assertTrue(Night.sunHeight(0.0, 0.0, utc(2026, 3, 20, 0, 0)) < -85.0)
        // Paris, midwinter: up at noon (about 18 degrees), down by 17:00 UTC
        assertEquals(17.7, Night.sunHeight(48.85, 2.35, utc(2026, 12, 21, 12, 0)), 1.5)
        assertTrue(Night.sunHeight(48.85, 2.35, utc(2026, 12, 21, 17, 0)) < Night.SUN_DOWN)
    }

    @Test fun lamps_makeNightAfterTwoSeconds_andAFlashDoesNot() {
        val n = Night(); val noon = utc(2026, 3, 20, 12, 0)
        assertFalse(n.isNight(false, 1000, noon))
        assertFalse("just switched on", n.isNight(true, 2000, noon))
        assertFalse("a flash of one second", n.isNight(false, 3000, noon))
        assertFalse(n.isNight(true, 4000, noon))
        assertTrue("on for two seconds", n.isNight(true, 6000, noon)); assertEquals("the lamps", n.why)
        assertFalse("off again: day at once", n.isNight(false, 7000, noon)); assertEquals("", n.why)
    }

    @Test fun withoutAPlace_onlyTheLampsCount_withOne_theSunDoesToo() {
        val n = Night(); val midnight = utc(2026, 3, 20, 0, 0)
        assertFalse("no place known: not night by the clock alone", n.isNight(false, 1000, midnight))
        n.place(0.3, -0.4)
        assertTrue(n.isNight(false, 2000, midnight)); assertEquals("the sun is down", n.why)
        assertFalse(n.isNight(false, 3000, utc(2026, 3, 20, 12, 0)))
    }

    @Test fun theTripsSums_countMovingTimeTopSpeedAndEnergyTakenBack() {
        val s = TripToday.Sums()
        var t = 10_000L; var m = 500L
        s.feed(m, 0f, 0f, 0f, t)                                        // the first reading only sets the start
        repeat(60) { t += 1000; m += 10; s.feed(m, 6f, 0f, 36f, t) }      // a minute at 36 km/h drawing 6 kW
        repeat(30) { t += 1000; m += 5; s.feed(m, -3f, 3f, 18f, t) }      // half a minute slowing, 3 kW taken back
        repeat(30) { t += 1000; s.feed(m, 0.2f, 0f, 0f, t) }              // half a minute standing
        assertEquals(750.0, s.metres, 0.001)
        assertEquals(90.0, s.movingS, 0.01)
        assertEquals(36f, s.topKmh, 0.001f)
        assertEquals(25.0, s.backWh, 0.01)                              // 3 kW for 30 s
        assertEquals(100.0 - 25.0 + 0.2 * 1000 * 30 / 3600, s.wh, 0.01)
        t += 120_000; s.feed(m, 5f, 0f, 250f, t)                        // a gap is not counted, a faulty speed is no top speed
        assertEquals(90.0, s.movingS, 0.01); assertEquals(36f, s.topKmh, 0.001f)
    }
}
