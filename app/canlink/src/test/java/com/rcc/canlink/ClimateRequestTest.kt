package com.rcc.canlink

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/** The climate request built from the climate's status, against the panel's own requests recorded on 17-20 Dec 2026. */
class ClimateRequestTest {
    private fun b(hex: String) = ByteArray(hex.length / 2) { hex.substring(2 * it, 2 * it + 2).toInt(16).toByte() }

    @Test fun fanUpIsWhatThePanelAskedFor() {
        // recorded: status 11 80 12 e0 (fan 1, at rest) ... the panel's request 12 80 12 60 00 00 00 00 when fan 2 was pressed
        assertArrayEquals(b("1280126000000000"), ClimateRequest.fanUp(b("118012e001fc8000")))
        assertArrayEquals(b("1380126000000000"), ClimateRequest.fanUp(b("128012e001fc8000")))
        // the other fields kept as they are: direction 2, AUTO off, fresh air, 21 degrees ... (recorded 22 40 12 60)
        assertArrayEquals(b("2340126000000000"), ClimateRequest.fanUp(b("224012e001fc0000")))
        // 27.5 degrees (0x0B), with the charging gun in (recorded 13 80 0b 60 after 12 80 0b e0)
        assertArrayEquals(b("13800b6000000000"), ClimateRequest.fanUp(b("12800be001fc8000")))
        assertNull("no step above 7", ClimateRequest.fanUp(b("178012e001fc8000")))
    }

    @Test fun fanDownAndItsEnd() {
        assertArrayEquals(b("2180126000000000"), ClimateRequest.fanDown(b("228012e001fc8000")))
        assertNull("not below 1", ClimateRequest.fanDown(b("118012e001fc8000")))
    }

    @Test fun refusedWhenItCannotBeSure() {
        val rest = b("118012e001fc8000")
        assertNull(ClimateRequest.refusal(rest, 1, true, 3))
        assertNotNull("the adapter's program too old", ClimateRequest.refusal(rest, 1, true, 2))
        assertNotNull("not ready", ClimateRequest.refusal(rest, 1, false, 3))
        assertNotNull("no status", ClimateRequest.refusal(null, 1, true, 3))
        assertNotNull("a press under way (byte 3 bit 7 clear)", ClimateRequest.refusal(b("1180126007fc8000"), 1, true, 3))
        assertNotNull("the climate off (recorded 13 80 12 20)", ClimateRequest.refusal(b("138012a001fc0000"), 3, true, 3))
        assertNotNull("the adapter's own message says another fan step", ClimateRequest.refusal(rest, 2, true, 3))
    }

    @Test fun theCommandForTheAdapter() {
        val f = FrameReader.build(0xD2, *ClimateRequest.command(b("1280126000000000")))
        assertEquals("5aa50ad201f11280126000000000" + "%02x".format((0x0A + 0xD2 + 0x01 + 0xF1 + 0x12 + 0x80 + 0x12 + 0x60 - 1) and 0xFF),
            f.joinToString("") { "%02x".format(it.toInt() and 0xFF) })
    }
}
