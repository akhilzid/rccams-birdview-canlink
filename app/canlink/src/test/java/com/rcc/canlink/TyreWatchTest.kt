package com.rcc.canlink

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/** The tyre watch on made-up motion messages, and (when TYRE_RECORDING names them) on the car's own recordings. */
class TyreWatchTest {
    /** Drives a made-up car: motion messages every 8 ms, each wheel rolling `scale[k]` times the road. */
    private class Drive(val car: Car = Car(), val watch: TyreWatch = TyreWatch(null)) {
        private val roll = DoubleArray(4); private var count = 0; var at = 0L
        init { watch.onKm = { } }

        fun go(seconds: Double, kmh: Double, scale: DoubleArray = doubleArrayOf(1.0, 1.0, 1.0, 1.0), turnDegS: Double = 0.0, gear: Int = 2) {
            val v = kmh / 3.6
            // in a turn the outer wheels roll further: left (FL, RL) by 1 - w T / 2v, right by 1 + w T / 2v (left turns positive)
            val side = Math.toRadians(turnDegS) * TyreWatch.TRACK_M / (2 * v)
            val f = doubleArrayOf(1 - side, 1 + side, 1 - side, 1 + side)
            repeat((seconds / 0.008).toInt()) {
                for (k in 0 until 4) roll[k] += v * 0.008 / 0.021 * scale[k] * f[k]
                send(DoubleArray(4) { k -> kmh / TyreWatch.KMH_PER_RPM * scale[k] * f[k] }, turnDegS, gear)
                at += 8
            }
        }

        /** Messages missing for `ms` while the car rolls on at `kmh`. */
        fun pause(ms: Long, kmh: Double) { for (k in 0 until 4) roll[k] += kmh / 3.6 * ms / 1000 / 0.021; at += ms }

        private fun send(rpmD: DoubleArray, turnDegS: Double, gear: Int) {
            val d = ByteArray(17); d[0] = 4
            var all = 0L
            for (k in 0 until 4) all = all or ((roll[k].toLong() and 0x3FF) shl (10 * k))
            for (i in 0 until 5) d[1 + i] = (all shr (8 * (4 - i))).toByte()
            val r = IntArray(4) { Math.round(rpmD[it]).toInt() }
            d[6] = (r[0] shr 4).toByte(); d[7] = (((r[0] and 15) shl 4) or (r[1] shr 8)).toByte(); d[8] = r[1].toByte()
            d[9] = (r[2] shr 4).toByte(); d[10] = (((r[2] and 15) shl 4) or (r[3] shr 8)).toByte(); d[11] = r[3].toByte()
            val t = Math.round(turnDegS / TyreWatch.TURN_STEP).toInt() + TyreWatch.TURN_ZERO
            d[14] = (t shr 8).toByte(); d[15] = t.toByte()
            d[16] = (gear or ((count++ and 7) shl 5)).toByte()
            car.frame(0xF0, d)
            watch.motion(car, at)
        }
    }

    private fun km(scale: DoubleArray = doubleArrayOf(1.0, 1.0, 1.0, 1.0), turn: Double = 0.0): TyreWatch.Km {
        val dr = Drive(); var got: TyreWatch.Km? = null
        dr.watch.onKm = { got = it }
        dr.go(120.0, 40.0, scale, turn)                  // 1.33 km
        return got!!
    }

    @Test fun equalWheels_areOffByMinusTheNormal() {
        val k = km()
        for (j in 0 until 4) {
            assertEquals(TyreWatch.NAMES[j], 0.0, k.raw[j], 0.005)
            assertEquals(TyreWatch.NAMES[j], -TyreWatch.NORMAL[j][0], k.off[j], 0.005)
        }
        assertEquals(40.0, k.kmh, 0.2)
        assertEquals(0.0, k.bend, 0.01)
    }

    @Test fun softFrontLeft_movesItsOwnThree() {
        val base = km(); val soft = km(doubleArrayOf(1.003, 1.0, 1.0, 1.0))
        val want = doubleArrayOf(0.3, 0.0, 0.15, 0.15)
        for (j in 0 until 4) assertEquals(TyreWatch.NAMES[j], want[j], soft.off[j] - base.off[j], 0.005)
    }

    @Test fun softRearRight_movesItsOwnThree() {
        val base = km(); val soft = km(doubleArrayOf(1.0, 1.0, 1.0, 1.003))
        val want = doubleArrayOf(0.0, -0.3, -0.15, 0.15)
        for (j in 0 until 4) assertEquals(TyreWatch.NAMES[j], want[j], soft.off[j] - base.off[j], 0.005)
    }

    @Test fun aBend_isMeasuredAndTakenOut() {
        val k = km(turn = 2.0)                            // 2 degrees a second at 40 km/h: the outer wheels 0.44 % further
        val bend = Math.toRadians(2.0) * 1.40 / (40 / 3.6) * 100
        assertEquals(bend, k.bend, 0.01)
        assertEquals(-bend, k.raw[0], 0.01)
        // the side comparisons are left near their straight-line value (the normal's bend factor is 0.95 / 1.02, not exactly 1)
        assertEquals(-TyreWatch.NORMAL[0][0], k.off[0], 0.05 * bend + 0.005)
        assertEquals(-TyreWatch.NORMAL[1][0], k.off[1], 0.05 * bend + 0.005)
    }

    @Test fun slowDrivingNeutralAndPauses_areNotCounted() {
        val dr = Drive(); var n = 0
        dr.watch.onKm = { n++ }
        dr.go(300.0, 15.0)                                 // 1.25 km, too slow
        dr.go(100.0, 40.0, gear = 1)                       // 1.1 km in N
        assertEquals(0, n)
        repeat(100) { dr.go(0.4, 40.0); dr.pause(900, 40.0) }   // 1.44 km of road, but only 0.44 km seen without a pause
        assertEquals(0, n)
    }

    @Test fun theHistoryFile_getsAHeaderAndARowAKm() {
        val f = File.createTempFile("tyres", ".csv"); f.delete()
        try {
            val dr = Drive(watch = TyreWatch(f) { 0L })
            dr.go(250.0, 40.0)                             // 2.8 km
            val lines = f.readLines()
            assertEquals(TyreWatch.HEADER, lines[0])
            assertEquals(3, lines.size)
            assertEquals(TyreWatch.HEADER.split(",").size, lines[1].split(",").size)
        } finally { f.delete() }
    }

    /** TYRE_RECORDING=a.bin:b.bin (CAN Link's own recordings with the second added program): every km of them. */
    @Test fun theCarsOwnDrives() {
        val paths = System.getenv("TYRE_RECORDING")?.split(":")?.map { File(it) }?.filter { it.exists() }
        assumeTrue("no recordings named in TYRE_RECORDING", !paths.isNullOrEmpty())
        val all = ArrayList<TyreWatch.Km>()
        for (p in paths!!) {
            val car = Car(); val watch = TyreWatch(null)
            watch.onKm = { all.add(it) }
            car.onChange = { n -> if (n == "motion" && car.clockMs >= 0) watch.motion(car, car.clockMs) }
            val r = FrameReader { t, d -> car.frame(t, d) }
            val b = p.readBytes(); r.feed(b, 0, b.size)
        }
        for (k in all) println("km: %.0f km/h bend %+.2f torque %s | off %s".format(k.kmh, k.bend, k.torque?.let { "%.0f".format(it) } ?: "?",
            k.off.joinToString(" ") { "%+.3f".format(it) }))
        assertTrue("some kms gathered (${all.size})", all.size >= 3)
        for (j in 0 until 4) {
            val m = all.map { Math.abs(it.off[j]) }.average()
            assertTrue("${TyreWatch.NAMES[j]}: the car's own drives stay near its normal (mean off $m)", m < 0.08)
        }
    }
}
