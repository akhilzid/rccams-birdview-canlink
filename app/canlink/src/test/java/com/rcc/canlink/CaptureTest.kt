package com.rcc.canlink

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/**
 * The decoder run over the two recordings of the adapter's serial line made on the car on 17 Dec 2026
 * (not included). Each test names what the owner did at the time.
 * Without the recordings the tests are skipped.
 */
class CaptureTest {
    private data class Ev(val at: Double, val name: String, val value: Any?)

    private fun find(name: String): File? {
        var d: File? = File("").absoluteFile
        while (d != null) {
            val f = File(d, "stock/samples/adapter-sniff/$name")
            if (f.exists()) return f
            d = d.parentFile
        }
        return null
    }

    private fun replay(name: String): Pair<Car, List<Ev>> {
        val f = find(name)
        assumeTrue("recording $name not on this disk", f != null)
        val car = Car(); val ev = ArrayList<Ev>()
        car.onChange = { n ->
            val v: Any? = when (n) {
                "locked" -> car.locked; "brake" -> car.brake; "selector" -> car.selector; "lights" -> car.lights
                "handbrake" -> car.handbrake; "driverBelt" -> car.driverBelt; "passengerUnbelted" -> car.passengerUnbelted
                "reverseEngaged" -> car.reverseEngaged; "ownFlags" -> car.ownFlags; "ready" -> car.ready
                "wheels" -> car.wheels!!.max(); "doors" -> car.doors; "ownDoors" -> car.ownDoors
                else -> null
            }
            ev.add(Ev(car.clockMs / 1000.0, n, v))
        }
        val r = FrameReader { t, d -> car.frame(t, d) }
        val bytes = f!!.readBytes()
        var o = 0
        while (o < bytes.size) { val n = minOf(777, bytes.size - o); r.feed(bytes, o, n); o += n }   // in odd pieces, as a serial line gives them
        assertTrue("messages read", r.good > 10000)
        assertTrue("little lost between messages (${r.skipped} bytes of ${bytes.size})", r.skipped < bytes.size / 500)
        return car to ev
    }

    /** How long a signal stayed at `value` each time, in seconds. */
    private fun spans(ev: List<Ev>, name: String, value: Any?): List<Double> {
        val out = ArrayList<Double>(); var since = -1.0
        for (e in ev) if (e.name == name) {
            if (e.value == value) since = e.at else if (since >= 0) { out.add(e.at - since); since = -1.0 }
        }
        return out
    }

    private fun near(x: Double, want: Double, tol: Double = 0.5) = Math.abs(x - want) <= tol

    @Test fun firstSession_lockTwice() {
        val (_, ev) = replay("direct_serial_20261217_1146.bin")
        val locked = spans(ev, "locked", true)
        assertEquals("locked twice: $locked", 2, locked.size)
        assertTrue("4 s, then about 13 s: $locked", near(locked[0], 4.0) && near(locked[1], 12.9))
    }

    @Test fun firstSession_brakeThreeTimes() {
        val (car, ev) = replay("direct_serial_20261217_1146.bin")
        val presses = spans(ev, "brake", true)
        assertTrue("first three presses of about six seconds: $presses", presses.size >= 3 && presses.take(3).all { it in 5.0..7.0 })
        assertEquals("brake released at the end", false, car.brake)
    }

    @Test fun firstSession_gears() {
        val (_, ev) = replay("direct_serial_20261217_1146.bin")
        val seq = ev.filter { it.name == "selector" }.map { it.value as Char }.joinToString("")
        assertTrue("N, R, N, D, S, D, N in that order somewhere in $seq", seq.contains("NRNDSDN"))
        // reverse really engaged while R was selected, and the adapter's own flag agreed
        val rev = spans(ev, "reverseEngaged", true)
        assertTrue("reverse engaged for about 7 s at least once: $rev", rev.any { near(it, 6.8, 0.6) })
        assertTrue("the adapter's own reverse flag seen", ev.any { it.name == "ownFlags" && ((it.value as Int) and 4) != 0 })
    }

    @Test fun firstSession_lampsOnce() {
        val (_, ev) = replay("direct_serial_20261217_1146.bin")
        val on = spans(ev, "lights", true)
        assertEquals("lamps on once: $on", 1, on.size)
        assertTrue("for about 9.5 s: $on", near(on[0], 9.5, 0.7))
    }

    @Test fun firstSession_handbrakeAndDrive() {
        val (car, ev) = replay("direct_serial_20261217_1146.bin")
        val released = spans(ev, "handbrake", false)
        assertTrue("handbrake released for about 4.4 s (the handbrake test) and then for the drive (18.5 s): $released",
            released.size == 2 && near(released[0], 4.4) && near(released[1], 18.5))
        val moving = ev.filter { it.name == "wheels" && (it.value as Int) > 0 }
        assertTrue("wheel speeds seen while the car crept a metre each way", moving.size > 20 && moving.maxOf { it.value as Int } in 10..20)
        assertArrayEquals("standing at the end", intArrayOf(0, 0, 0, 0), car.wheels)
    }

    @Test fun secondSession_beltsAndSeat() {
        val (_, ev) = replay("direct_serial_20261217_1215.bin")
        val buckled = spans(ev, "driverBelt", true)
        assertTrue("driver's belt fastened once for about 5 s: $buckled", buckled.size == 1 && near(buckled[0], 5.2, 0.6))
        val pass = spans(ev, "passengerUnbelted", true)
        assertTrue("passenger warning: 6.4 s (cushion pressed), 5.8 s (sat down until buckling), then long: $pass",
            pass.size >= 3 && near(pass[0], 6.4) && near(pass[1], 5.8) && pass[2] > 30)
    }

    @Test fun secondSession_handbrakeTwice() {
        val (_, ev) = replay("direct_serial_20261217_1215.bin")
        val released = spans(ev, "handbrake", false)
        assertTrue("two releases of 12.4 s and 10.2 s: $released", released.size == 2 && near(released[0], 12.4) && near(released[1], 10.2))
    }

    @Test fun secondSession_clusterValues() {
        val f = find("direct_serial_20261217_1215.bin")
        assumeTrue(f != null)
        // the state at the moment of the owner's cluster photos: well before the charger was plugged in
        val car = Car()
        val r = FrameReader { t, d -> car.frame(t, d) }
        val bytes = f!!.readBytes()
        r.feed(bytes, 0, 6_000_000)
        assertEquals("odometer as on the cluster", 21169, car.odometerKm)
        assertEquals("Wh/km of trip A", 124, car.whPerKmA)
        assertEquals("Wh/km of trip B", 119, car.whPerKmB)
        assertTrue("outside temperature near the cluster's 33: ${car.outsideC}", car.outsideC in 32..35)
        assertTrue("pack voltage at rest: ${car.packVolts}", car.packVolts!! in 328.0f..329.0f)
        assertEquals("version text", "H1H2TA010A-221229", car.adapterVersion)
        assertEquals("ready to drive at that time", true, car.ready)
        // and at the end, on the charger with the ignition switched on again
        r.feed(bytes, 6_000_000, bytes.size - 6_000_000)
        assertTrue("pack voltage higher on the charger: ${car.packVolts}", car.packVolts!! > 333.0f)
        assertEquals("ignition on while charging is not ready to drive", false, car.ready)
        assertEquals("yet the adapter's own flag says ignition", 1, car.ownFlags!! and 1)
    }

    /** The first drive recorded by the app itself (17 Dec 2026, three minutes of turning about, both ways). */
    @Test fun firstDrive_wheelsAndTheirPulses() {
        val f = find("drive_20261217_1516/CL_20261217_151654.bin")
        assumeTrue("the drive's recording is not on this disk", f != null)
        val car = Car()
        var right = 0; var rightAsExpected = 0; var left = 0; var leftAsExpected = 0
        car.onChange = { n ->
            val w = car.wheels; val st = car.steeringRaw
            if (n == "wheels" && w != null && st != null && w.min() > 30) {
                // steering is in tenths of a degree, left positive; the outer wheels run faster, the fronts faster than the rears
                if (st < -4000) { right++; if (w[0] > w[1] && w[2] > w[3] && w[0] > w[2] && w[1] > w[3]) rightAsExpected++ }
                if (st > 4000) { left++; if (w[1] > w[0] && w[3] > w[2] && w[0] > w[2] && w[1] > w[3]) leftAsExpected++ }
            }
        }
        val r = FrameReader { t, d -> car.frame(t, d) }
        val bytes = f!!.readBytes(); r.feed(bytes, 0, bytes.size)
        assertTrue("right turns seen: $rightAsExpected of $right", right > 40 && rightAsExpected > right * 9 / 10)
        assertTrue("left turns seen: $leftAsExpected of $left", left > 40 && leftAsExpected > left * 9 / 10)
        val p = car.wheelPulses!!
        assertArrayEquals("pulses of front left, front right, rear left, rear right", longArrayOf(11393, 11327, 11038, 10941), p)
        assertEquals("the odometer stepped on during the drive", 21170, car.odometerKm)
    }

    /** The charge value against the two cluster readings the owner gave: 55 % at noon, 76 % after the road drive. */
    @Test fun chargeAgainstTheCluster() {
        val noon = find("direct_serial_20261217_1146.bin"); val drive = find("drive_20261217_1541/CL_20261217_152522.bin")
        assumeTrue("the recordings are not on this disk", noon != null && drive != null)
        for ((f, percent) in listOf(noon!! to 55f, drive!! to 76f)) {
            val car = Car(); var told = 0
            car.onChange = { n -> if (n == "chargeRaw") told++ }
            val r = FrameReader { t, d -> car.frame(t, d) }
            val bytes = f.readBytes(); r.feed(bytes, 0, bytes.size)
            assertTrue("${f.name}: ${car.chargePercent} against the cluster's $percent", Math.abs(car.chargePercent!! - percent) < 1.0f)
            assertTrue("${f.name}: not told at every flicker ($told times)", told in 1..40)
        }
    }

    /** The pack's voltage stays in the battery's range on a drive with power taken back (243 is 14 bits; read whole it gave 1150-2800 V). */
    @Test fun packVoltsStayInRangeWhileTakingBack() {
        val drive = find("drive_20261217_1541/CL_20261217_152522.bin")
        assumeTrue("the recording is not on this disk", drive != null)
        val car = Car(); var lo = 1e9f; var hi = 0f; var regen = 0
        car.onChange = { n -> if (n == "packVolts") car.packVolts?.let { lo = minOf(lo, it); hi = maxOf(hi, it) } }
        val r = FrameReader { t, d -> car.frame(t, d); if ((car.regenRaw ?: 0) > 20) regen++ }
        val bytes = drive!!.readBytes(); r.feed(bytes, 0, bytes.size)
        assertTrue("power was taken back on the drive ($regen)", regen > 0)
        assertTrue("pack volts $lo..$hi", lo > 300f && hi < 360f)
    }

    /** The newer readings from made-up messages (bytes as found in the recordings of 17-18 Dec 2026). */
    @Test fun newerReadings() {
        val car = Car()
        fun b(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }
        car.can(0x3C0, b(0x00, 0x05, 0x46, 0x4B, 0x24, 0x6A, 0, 0))
        assertEquals("18:12:42 25/02", car.carClock)
        car.can(0x176, b(0x10, 0x00)); car.can(0x176, b(0x10, 0x64)); car.can(0x176, b(0x00, 0x05))   // +100 m, then a reset
        assertEquals(100L, car.tripMetres)
        car.can(0x113, b(0, 0, 0x83, 0x14)); assertEquals(788, car.torque)
        car.can(0x248, b(0x0C, 0x80, 0, 0, 0x06, 0x80)); assertEquals(200, car.drawnRaw); assertEquals(104, car.acLoadRaw)
        car.can(0x243, b(0, 76, 0, 0x17, 0x59, 0xF0, 0, 0)); assertEquals(93, car.regenRaw); assertEquals(332.0f, car.packVolts!!, 0.01f)
        car.can(0x2D0, b(134, 0, 0, 0x80)); assertEquals(true, car.lampsByAuto)       // (taken for the headlamps until 0.25.0)
        car.can(0x2E2, b(0x86)); assertEquals(true, car.headlamps)
        car.can(0x269, b(0, 0, 0, 0, 0x0C)); assertEquals('R', car.gearEngaged)
        car.can(0x269, b(0, 0, 0, 0, 0x04)); assertEquals('D', car.gearEngaged)
        car.can(0x269, b(0, 0, 0, 0, 0x00)); assertEquals('N', car.gearEngaged)
        car.can(0x244, b(0x40, 0x30, 0x80, 0, 0, 0)); assertEquals(true, car.driveEngaged); assertEquals(true, car.acRunning)
    }

    @Test fun theChargesEndByTheClockToFiveMinutes() {
        val utc = java.util.TimeZone.getTimeZone("UTC")
        val noon = 12 * 3600_000L + 10 * 60_000L                 // 12:10 on the first day
        assertEquals("13:25", EnergyGauge.endClock(noon, 75, utc, true))                  // 1:15 left
        assertEquals("14:50", EnergyGauge.endClock(noon + 3 * 60_000L, 157, utc, true))   // 12:13 + 2:37 = 14:50
        assertEquals("00:05", EnergyGauge.endClock(noon, 713, utc, true))                 // past midnight: 12:10 + 11:53 = 00:03 -> 00:05
        // with the stereo's clock set to 12 hours
        assertEquals("1:25 PM", EnergyGauge.endClock(noon, 75, utc, false))
        assertEquals("12:05 AM", EnergyGauge.endClock(noon, 713, utc, false))
    }

    /** Charging, as read on 20 Dec 2026 (an AC charger, the key at ACC), with the cluster and the car's phone app beside it. */
    @Test fun chargingGunTimeLeftAndTheReadingThatIsNotValid() {
        val car = Car()
        fun b(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }
        Car.PLUG_MS = 0L
        // driving, and taking power back (40 40, as recorded on the drive of 12:54): no gun
        car.can(0x106, b(0x0C, 0x80, 0, 0)); car.can(0x244, b(0x40, 0x30, 0, 0, 0, 0)); assertEquals(false, car.gunIn); assertEquals(true, car.driveEngaged)
        car.can(0x244, b(0x40, 0x40, 0, 0, 0, 0)); assertEquals(false, car.gunIn); assertEquals(false, car.driveEngaged); assertEquals(true, car.takingBack)
        // the gun's own bytes while the car is ready (not seen, a ready car cannot have it in): no gun either
        car.can(0x244, b(0x20, 0x50, 0, 0, 0, 0)); assertEquals(false, car.gunIn)
        // switched off: "taking power back" with the car not ready is no gun
        car.can(0x106, b(0, 0, 0, 0)); car.can(0x244, b(0x40, 0x40, 0, 0, 0, 0)); assertEquals(false, car.gunIn)
        car.can(0x244, b(0x60, 0x00, 0, 0, 0, 0)); assertEquals(false, car.gunIn); assertEquals(false, car.takingBack)
        // the gun put in with the car not ready
        car.can(0x244, b(0x20, 0x50, 0, 0, 0, 0)); assertEquals(true, car.gunIn); assertEquals(false, car.driveEngaged)
        // the key pushed to start with the gun in: 111 byte 0 drops its bit for 3 s (20 Dec 2026, 15:50:47 and 15:51:29)
        car.can(0x111, b(0x20, 0, 0xB8, 0xC0, 0x12, 0xB4, 0x60, 0x20)); assertEquals(0L, car.startRefusedAt)
        car.can(0x111, b(0x00, 0, 0xB8, 0xC0, 0x12, 0xB4, 0x60, 0x20)); assertTrue("a start refused", car.startRefusedAt != 0L)
        assertEquals("Unplug the charger", Cluster.warnings(car).first())
        car.can(0x111, b(0x20, 0, 0xB8, 0xC0, 0x12, 0xB4, 0x60, 0x20))
        car.can(0x245, b(0, 0x10, 0x78, 0x02, 0, 0x62, 0, 0))
        assertEquals(true, car.charging); assertEquals(150, car.chargeLeftMin); assertEquals(0x62, car.chargeRaw)
        // it flickers a quarter hour up and back for minutes: the time between the two is shown
        car.can(0x245, b(0, 0x10, 0xB4, 0x02, 0, 0x62, 0, 0)); assertEquals(157, car.chargeLeftMin)
        car.can(0x245, b(0, 0x10, 0x78, 0x02, 0, 0x62, 0, 0)); assertEquals(157, car.chargeLeftMin)
        car.can(0x245, b(0, 0x10, 0x3C, 0x02, 0, 0x63, 0, 0)); assertEquals(142, car.chargeLeftMin)
        // the limit lowered in the app: ten seconds of the idle pattern, then 45 minutes less
        car.can(0x245, b(0, 0x04, 0x02, 0x02, 0, 0x63, 0, 0)); assertEquals(null, car.chargeLeftMin)
        car.can(0x245, b(0, 0x08, 0x3C, 0x02, 0, 0x63, 0, 0)); assertEquals(75, car.chargeLeftMin)
        // the charge stopped at the charger
        car.can(0x245, b(0, 0x04, 0x02, 0x00, 0x20, 0x63, 0, 0)); assertEquals(false, car.charging); assertEquals(null, car.chargeLeftMin)
        // the gun pulled, the key at ACC: byte 0 bit 6 comes on without the car being ready, and the charge reads FF
        car.can(0x244, b(0x60, 0x00, 0, 0, 0, 0)); assertEquals(false, car.gunIn); assertEquals(false, car.driveEngaged)
        car.can(0x245, b(0, 0x04, 0x02, 0x00, 0x20, 0xFF, 0, 0)); assertEquals(0x63, car.chargeRaw)
        // four hours at the start
        car.can(0x245, b(0, 0x20, 0x00, 0x02, 0, 0x4A, 0, 0)); assertEquals(240, car.chargeLeftMin)
        // the afternoon's charge read 82 in the state byte, not 02: charging all the same
        car.can(0x245, b(0, 0x08, 0x78, 0x82, 0, 0x68, 0, 0)); assertEquals(true, car.charging); assertEquals(90, car.chargeLeftMin)
        car.can(0x245, b(0, 0x04, 0x02, 0x80, 0x20, 0x68, 0, 0)); assertEquals(false, car.charging)
    }

    /** The cluster readings so far: 55 % at 85, 76 % at 111, 37 % at 60, 31 % at 51, 26 % at 45 (the last three on 18 Dec 2026). */
    @Test fun chargeLineFitsTheClusterReadings() {
        for ((raw, percent) in listOf(85 to 55f, 111 to 76f, 60 to 37f, 51 to 31f, 45 to 26f))
            assertTrue("$raw: ${Car.chargePercentOf(raw)} against the cluster's $percent", Math.abs(Car.chargePercentOf(raw) - percent) < 0.5f)
        // never more than the straight line through them near empty, and rising all the way
        assertTrue(Car.chargePercentOf(30) <= 0.7501f * 30 - 7.819f + 0.6f)
        for (r in 1..200) assertTrue(Car.chargePercentOf(r) >= Car.chargePercentOf(r - 1))
    }

    @Test fun commandsAreBuiltAsTheAdapterTakesThem() {
        assertArrayEquals(byteArrayOf(0x5A, 0xA5.toByte(), 3, 0xD0.toByte(), 1, 0, 0, 0xD3.toByte()), FrameReader.sniffer(1))
        assertArrayEquals(byteArrayOf(0x5A, 0xA5.toByte(), 3, 0xD0.toByte(), 0, 0, 0, 0xD2.toByte()), FrameReader.sniffer(0))
        // the request the stereo's Car app sends for a message, checked against what was sent on 16 Dec 2026
        assertArrayEquals(byteArrayOf(0x5A, 0xA5.toByte(), 3, 0x6A, 5, 1, 0x65, 0xD7.toByte()), FrameReader.build(0x6A, 5, 1, 0x65))
    }
}
