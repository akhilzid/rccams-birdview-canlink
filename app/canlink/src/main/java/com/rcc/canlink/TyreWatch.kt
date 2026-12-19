package com.rcc.canlink

import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Tyre watch, first step (19 Dec 2026): it only keeps a record and warns of nothing.
 *
 * A tyre losing air rolls on a slightly smaller radius and so turns a little more for the same road. Every kilometre of
 * driving, the four wheels' pulse counts are compared, with the same sums as the analysis of the recordings they were found by (not included):
 *   FL/FR and RL/RR   left against right on each axle
 *   front/rear        (FL + FR) against (RL + RR)
 *   diagonal          (FL + RR) against (FR + RL)
 * Each comparison is in % (0 = equal). It moves with bends (the outer wheels roll further) and, at the front, with the
 * motor's pull (drive slip). Both are taken out with what the drives of 18 Dec 2026 showed (11.4 km in 25 m pieces,
 * [NORMAL]). What is left over is the "off": how far that kilometre is from this car's normal. Over a kilometre it varied by
 * 0.014 % (diagonal) to 0.035 % (front/rear). A soft tyre makes its own wheel turn faster, and each corner moves
 * the four comparisons in its own way:
 *   front left  FL/FR up,   front/rear up,   diagonal up
 *   front right FL/FR down, front/rear up,   diagonal down
 *   rear left   RL/RR up,   front/rear down, diagonal down
 *   rear right  RL/RR down, front/rear down, diagonal up
 * How far a real loss of air moves them on this car's 175/65 R14 is not measured yet.
 *
 * Counted only while the second added program's motion messages come without a pause (they carry every value of the
 * counters), the car is in D or S at 20-90 km/h, and the turning rate is known. A kilometre is gathered from such
 * driving however long it takes; the part gathered when the app stops is lost. After new tyres, a tyre change of place or
 * a pressure check, [NORMAL] may need to be learned again.
 */
class TyreWatch(private val history: File?, private val wallClock: () -> Long = System::currentTimeMillis) {
    class Km(val pulses: LongArray, val kmh: Double, val bend: Double, val torque: Double?, val raw: DoubleArray, val off: DoubleArray, val odometerKm: Int?)

    companion object {
        const val KM_PULSES = 47_600.0           // about 1 km a wheel: 86 pulses a turn, about 21 mm each
        const val KMH_PER_RPM = 0.108
        const val TRACK_M = 1.40
        const val TURN_STEP = 0.021              // 2DB: degrees a second a step, left positive
        const val TURN_ZERO = -15                // ... and its value at rest
        const val KMH_MIN = 20.0
        const val KMH_MAX = 90.0
        val NAMES = arrayOf("FL/FR", "RL/RR", "front/rear", "diagonal")
        /** This car's normal, each comparison as: straight-line value %, + factor x bend %, + % per 1000 torque steps (18 Dec 2026). */
        val NORMAL = arrayOf(
            doubleArrayOf(0.054, -0.95, -0.044),
            doubleArrayOf(0.176, -1.02, 0.022),
            doubleArrayOf(-0.449, -0.02, 0.722),
            doubleArrayOf(-0.061, 0.04, -0.031))
        const val HEADER = "time,odometer km,FL pulses,FR pulses,RL pulses,RR pulses,km/h,bend %,torque," +
            "FL/FR %,RL/RR %,front/rear %,diagonal %,FL/FR off %,RL/RR off %,front/rear off %,diagonal off %"

        /** The four comparisons of pulse counts FL, FR, RL, RR, in %. */
        fun ratios(s: LongArray): DoubleArray {
            val (fl, fr, rl, rr) = s.map { it.toDouble() }
            return doubleArrayOf((fl / fr - 1) * 100, (rl / rr - 1) * 100, ((fl + fr) / (rl + rr) - 1) * 100, ((fl + rr) / (fr + rl) - 1) * 100)
        }

        /** How far the comparisons are from this car's normal at that bend and torque. */
        fun off(raw: DoubleArray, bend: Double, torque: Double?): DoubleArray =
            DoubleArray(4) { j -> raw[j] - (NORMAL[j][0] + NORMAL[j][1] * bend + NORMAL[j][2] * (torque ?: 0.0) / 1000) }
    }

    /** Told of every kilometre (after its line is written). */
    var onKm: ((Km) -> Unit)? = null
    var kms = 0; private set

    private var last: LongArray? = null
    private var lastAt = 0L
    private val sum = LongArray(4)
    private var dist = 0.0
    private var bendW = 0.0
    private var kmhW = 0.0
    private var tqW = 0.0
    private var tqDist = 0.0
    private val stamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)

    /** After each motion message (the car's "motion"), with a steady clock in ms. */
    fun motion(car: Car, atMs: Long) {
        val p = car.wheelPulses ?: return
        val prev = last; val gap = atMs - lastAt
        last = p.clone(); lastAt = atMs
        if (prev == null || gap > 500) return                       // a pause in the messages: that piece is not counted
        val d = LongArray(4) { p[it] - prev[it] }
        if (d.any { it < 0 || it > 300 }) return                     // not a step of one message (up to 125 a second)
        if (d.all { it == 0L }) return
        val g = car.selector; if (g != 'D' && g != 'S') return
        val w = car.wheels ?: return
        val turn = car.turnRateRaw ?: return
        val kmh = w.average() * KMH_PER_RPM
        if (kmh < KMH_MIN || kmh > KMH_MAX) return
        val dm = d.average()
        val bend = Math.toRadians((turn - TURN_ZERO) * TURN_STEP) * TRACK_M / (kmh / 3.6) * 100
        for (k in 0 until 4) sum[k] += d[k]
        dist += dm; bendW += bend * dm; kmhW += kmh * dm
        car.torque?.let { tqW += it * dm; tqDist += dm }
        if (dist >= KM_PULSES) done(car.odometerKm)
    }

    private fun done(odometer: Int?) {
        val bend = bendW / dist; val kmh = kmhW / dist
        val tq = if (tqDist > dist / 2) tqW / tqDist else null
        val raw = ratios(sum); val off = off(raw, bend, tq)
        val km = Km(sum.clone(), kmh, bend, tq, raw, off, odometer)
        sum.fill(0); dist = 0.0; bendW = 0.0; kmhW = 0.0; tqW = 0.0; tqDist = 0.0
        kms++
        fun f(x: Double) = String.format(Locale.US, "%+.3f", x)
        L.i("tyres: a km" + (odometer?.let { " at $it km" } ?: "") + String.format(Locale.US, " (%.0f km/h, bend ", kmh) + f(bend) +
            ", torque " + (tq?.let { String.format(Locale.US, "%.0f", it) } ?: "?") + ") | " +
            NAMES.indices.joinToString(" ") { NAMES[it] + " " + f(raw[it]) } + " | from normal " +
            NAMES.indices.joinToString(" ") { NAMES[it] + " " + f(off[it]) } + " (all in percent)")
        history?.let { h ->
            try {
                if (!h.exists()) h.writeText(HEADER + "\n")
                h.appendText(listOf(stamp.format(Date(wallClock())), odometer?.toString() ?: "",
                    km.pulses[0], km.pulses[1], km.pulses[2], km.pulses[3], String.format(Locale.US, "%.1f", kmh),
                    String.format(Locale.US, "%.3f", bend), tq?.let { String.format(Locale.US, "%.0f", it) } ?: "").joinToString(",") + "," +
                    (raw.toList() + off.toList()).joinToString(",") { String.format(Locale.US, "%.4f", it) } + "\n")
            } catch (e: Exception) { L.e("tyres: history not written", e) }
        }
        onKm?.invoke(km)
    }
}
