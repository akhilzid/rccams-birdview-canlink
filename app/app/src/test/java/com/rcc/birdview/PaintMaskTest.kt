package com.rcc.birdview

import org.junit.Assert.assertEquals
import org.junit.Test

class PaintMaskTest {
    /** A 40 x 20 table: a body (not seen) in the middle; left half seen by camera 1 (a side), right half by camera 0 (front). */
    private fun table(): ByteArray {
        val w = 40; val h = 20; val b = ByteArray(w * h * 4)
        for (y in 0 until h) for (x in 0 until w) {
            val i = (y * w + x) * 4
            b[i] = 255.toByte(); b[i + 1] = ((if (x < 20) 1 else 0) * 85).toByte(); b[i + 2] = 0
            b[i + 3] = if (y in 8..11 && x in 15..24) 0 else 255.toByte()
        }
        return b
    }

    @Test fun sideCameraKeptAwayFromTheBodyFrontCameraNot() {
        val m = PaintMask.make(table(), 40, 20, 15.0, 45.0)        // 3 points
        fun at(x: Int, y: Int) = m[y * 40 + x].toInt() and 255
        assertEquals(0, at(15, 9))          // the body itself
        assertEquals(0, at(13, 9))          // side camera, 2 points from the body
        assertEquals(255, at(11, 9))        // side camera, 4 points away
        assertEquals(255, at(26, 9))        // front camera, right beside the body
        assertEquals(255, at(0, 0))         // the table's border is not "not seen"
    }

    @Test fun whileTheMirrorsSwingOnlyFrontAndRearPaint() {
        val t = table()                     // left half camera 1 (a side), right half camera 0 (front)
        val ok = PaintMask.make(t, 40, 20, 15.0, 45.0)
        val m = PaintMask.frontRearOnly(ok, t, null, 40, 20, 2)
        fun at(x: Int, y: Int) = m[y * 40 + x].toInt() and 255
        assertEquals(0, at(5, 3))           // a side camera's point
        assertEquals(0, at(21, 3))          // front camera, but 2 points from a side camera's
        assertEquals(255, at(23, 3))        // front camera, clear of the side camera
        assertEquals(0, at(20, 9))          // the body
        // the other state's table gives the right half's last columns to a side camera too: they go as well
        val o = table(); for (y in 0 until 20) for (x in 36 until 40) { o[(y * 40 + x) * 4 + 1] = (3 * 85).toByte() }
        val m2 = PaintMask.frontRearOnly(ok, t, o, 40, 20, 2)
        assertEquals(0, m2[3 * 40 + 37].toInt() and 255)
        assertEquals(0, m2[3 * 40 + 34].toInt() and 255)
        assertEquals(255, m2[3 * 40 + 30].toInt() and 255)
    }

    @Test fun frontCameraLosesTwoRowsBesideTheBodyOthersNone() {
        val b = table()          // left half camera 1, right half camera 0; body rows 8-11, columns 15-24
        // a 40 x 20 table over 600 x 300 mm: ext 300 front, 300 back, 150 to each side; a car of 600 x 300 covers it all
        val n = PaintMask.trimFront(b, 40, 20, doubleArrayOf(300.0, 300.0, 150.0), 600.0, 300.0)
        fun seen(x: Int, y: Int) = (b[(y * 40 + x) * 4 + 3].toInt() and 255) > 127
        assert(!seen(26, 9) && !seen(25, 6)) { "front camera beside the body still seen" }
        assert(seen(27, 9)) { "front camera three points away taken out" }
        assert(seen(13, 9)) { "a side camera's point taken out" }
        assert(n > 0)
    }
}
