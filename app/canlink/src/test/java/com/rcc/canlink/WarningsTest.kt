package com.rcc.canlink

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The home's warning line (Cluster.warnings): the mirrors folded while driving. */
class WarningsTest {
    /** The wheels' message with all four at `rpm` (12 bits each). */
    private fun wheels(rpm: Int) = byteArrayOf((rpm shr 4).toByte(), (((rpm and 0xF) shl 4) or (rpm shr 8)).toByte(), (rpm and 0xFF).toByte(),
        (rpm shr 4).toByte(), (((rpm and 0xF) shl 4) or (rpm shr 8)).toByte(), (rpm and 0xFF).toByte(), 0, 0)

    @Test fun foldedMirrors_warnOnlyFromFifteen_andOnlyWhenKnown() {
        val c = Car()
        c.can(0x174, wheels(150))                                    // 16 km/h
        assertEquals(16.2f, Cluster.kmh(c), 0.1f)
        assertFalse("not known: no warning", "Mirrors folded" in Cluster.warnings(c))
        c.mirrorsFolded = false
        assertFalse("Mirrors folded" in Cluster.warnings(c))
        c.mirrorsFolded = true
        assertTrue("Mirrors folded" in Cluster.warnings(c))
        assertTrue("in the strip's short form too", "Mirrors folded" in Cluster.warnings(c, short = true))
        c.can(0x174, wheels(100))                                    // 11 km/h: out of a tight place, folded on purpose
        assertFalse("Mirrors folded" in Cluster.warnings(c))
    }

    @Test fun anOpenDoor_comesBeforeTheMirrors() {
        val c = Car(); c.mirrorsFolded = true
        c.can(0x174, wheels(200)); c.can(0x3B2, byteArrayOf(0x80.toByte(), 0, 0, 0, 0, 0, 0, 0))
        assertEquals(listOf("Front right open", "Mirrors folded"), Cluster.warnings(c).take(2))
    }
}
