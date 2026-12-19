package com.rcc.canlink

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class AlertTest {
    @Test fun wordsForTheDoors() {
        assertNull(Alert.text(0))
        assertEquals("FRONT RIGHT DOOR OPEN", Alert.text(0x40))
        assertEquals("BOOT OPEN", Alert.text(0x08))
        assertEquals("FRONT RIGHT DOOR   ·   REAR LEFT DOOR   ·   BOOT OPEN", Alert.text(0x40 or 0x20 or 0x08))
        assertNull("bits that are no door say nothing", Alert.text(0x07))
    }

    /** The owner's rule: only when the bird view is not on the screen. */
    @Test fun neverInFrontOfTheBirdView() {
        assertTrue(Alert.show(0x40, "com.flyaudio.launcher"))
        assertTrue("nothing known about the screen: show", Alert.show(0x40, null))
        assertFalse(Alert.show(0x40, "com.rcc.birdview"))
        assertFalse("the virtual-device build of the bird view too", Alert.show(0x40, "com.rcc.birdview.sim"))
        assertTrue("another app whose name only begins alike", Alert.show(0x40, "com.rcc.birdviewer"))
        assertFalse("all shut: nothing to show", Alert.show(0, "com.flyaudio.launcher"))
    }

    /** The climate message, with messages recorded on drives of 16 Dec 2026. */
    @Test fun climateAsTheAdapterReportsIt() {
        fun of(hex: String): Car.Climate {
            val car = Car(); val r = FrameReader { t, d -> car.frame(t, d) }
            r.feed(ByteArray(hex.length / 2) { hex.substring(2 * it, 2 * it + 2).toInt(16).toByte() })
            return car.climate!!
        }
        val running = of("5aa50c3148480000060333000000000008")
        assertTrue(running.on && running.auto && running.ac && running.recirculation)
        assertEquals(3, running.fan); assertEquals("25.5 °C", running.temperature); assertEquals("face", running.air)
        assertEquals("25.5 °C  ·  fan 3  ·  face  ·  AC  ·  recirculation  ·  auto", running.text())
        val other = of("5aa50c3148480000050235000000000008")
        assertEquals("26.5 °C  ·  fan 2  ·  face and feet  ·  AC  ·  recirculation  ·  auto", other.text())
        assertEquals("CLIMATE OFF", of("5aa50c310008000006003100000000007b").text())
    }

    /** A recording played through the same path the serial line takes, at speed. */
    @Test fun aRecordingPlayedThroughThePort() {
        var d: File? = File("").absoluteFile; var f: File? = null
        while (d != null && f == null) { val c = File(d, "stock/samples/adapter-sniff/direct_serial_20261217_1146.bin"); if (c.exists()) f = c; d = d.parentFile }
        org.junit.Assume.assumeTrue("recording not on this disk", f != null)
        val car = Car(); val reader = FrameReader { t, b -> car.frame(t, b) }
        val port = Port(f!!.path, 4_000_000) { b, n -> reader.feed(b, 0, n) }       // far faster than the real line
        port.start()
        val until = System.currentTimeMillis() + 20_000
        while (port.bytesIn < f.length() && System.currentTimeMillis() < until) Thread.sleep(50)
        assertEquals("all bytes read", f.length(), port.bytesIn)
        assertTrue("messages decoded: ${reader.good}", reader.good > 100_000)
        assertEquals("the selector as the car was left", 'R', car.selector)
        assertEquals(21169, car.odometerKm)
        assertFalse("a recording cannot be written to", port.write(FrameReader.sniffer(1)))
    }

    @Test fun inANarrowPlace_manyOpenDoorsAreACount() {
        assertEquals(null, Alert.short(0))
        assertEquals("Front right open", Alert.short(0x40))
        assertEquals("Front right and rear right open", Alert.short(0x50))
        assertEquals("Rear left and boot open", Alert.short(0x28))
        assertEquals("3 doors open", Alert.short(0xD0))
        assertEquals("4 doors open", Alert.short(0xF0))
        assertEquals("2 doors and boot open", Alert.short(0x58))
        assertEquals("4 doors and boot open", Alert.short(0xF8))
        assertEquals("Boot open", Alert.short(0x08))
    }
}
