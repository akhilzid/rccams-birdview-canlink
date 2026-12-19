package com.rcc.canlink

import android.content.Context

/**
 * Today's trip for the home screen's trip card (redesign, 18 Dec 2026): distance from the car's metre counter (176,
 * Car.tripMetres) and energy from the power drawn and taken back (Car.drawnRaw / regenRaw, rough units, see Cluster),
 * summed while CAN Link runs and kept per calendar day across restarts. Fed once a second by LinkService.
 * Since 19 Dec 2026 also the time spent moving, the top speed and the energy taken back by itself (the card's second row).
 */
class TripToday(ctx: Context) {
    private val prefs = ctx.getSharedPreferences("trip", Context.MODE_PRIVATE)
    private var day = prefs.getString("day", "") ?: ""
    private val sums = Sums(prefs.getFloat("m", 0f).toDouble(), prefs.getFloat("wh", 0f).toDouble(), prefs.getFloat("back", 0f).toDouble(),
        prefs.getFloat("moving", 0f).toDouble(), prefs.getFloat("top", 0f))
    private var savedAt = 0L

    val metres get() = sums.metres
    val wh get() = sums.wh
    val km get() = sums.metres / 1000.0
    val kwh get() = sums.wh / 1000.0
    /** Wh/km, once there is a kilometre to divide by. */
    val whPerKm get() = if (sums.metres >= 1000.0) sums.wh / km else null
    /** The energy taken back while slowing, kWh (it is already taken off `kwh`). */
    val backKwh get() = sums.backWh / 1000.0
    /** Minutes with the wheels turning. */
    val movingMinutes get() = (sums.movingS / 60.0).toInt()
    val topKmh get() = sums.topKmh

    fun feed(car: Car, nowMs: Long) {
        val today = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US).format(java.util.Date())
        if (today != day) { day = today; sums.clear(); save(nowMs) }
        sums.feed(car.tripMetres, Cluster.kw(car), (car.regenRaw ?: 0) * Cluster.KW_REGEN, Cluster.kmh(car), nowMs)
        if (nowMs - savedAt > 30_000) save(nowMs)
    }

    private fun save(nowMs: Long) {
        savedAt = nowMs
        prefs.edit().putString("day", day).putFloat("m", sums.metres.toFloat()).putFloat("wh", sums.wh.toFloat())
            .putFloat("back", sums.backWh.toFloat()).putFloat("moving", sums.movingS.toFloat()).putFloat("top", sums.topKmh).apply()
    }

    /** The day's sums by themselves (no Android in them, so they can be tried on a computer). */
    class Sums(var metres: Double = 0.0, var wh: Double = 0.0, var backWh: Double = 0.0, var movingS: Double = 0.0, var topKmh: Float = 0f) {
        private var lastMetres = -1L
        private var lastAt = 0L

        fun clear() { metres = 0.0; wh = 0.0; backWh = 0.0; movingS = 0.0; topKmh = 0f }

        /** `counter`: the car's metres; `kw`: power drawn less taken back; `backKw`: taken back alone; `kmh`: by the wheels. */
        fun feed(counter: Long, kw: Float, backKw: Float, kmh: Float, nowMs: Long) {
            if (lastMetres >= 0 && counter >= lastMetres) metres += (counter - lastMetres).toDouble()
            lastMetres = counter
            if (lastAt != 0L) {
                val dt = (nowMs - lastAt) / 3_600_000.0                 // hours
                if (dt in 0.0..0.01) {                                  // (a gap of more than 36 s is not counted)
                    wh += kw * 1000.0 * dt
                    backWh += backKw * 1000.0 * dt
                    if (kmh >= MOVING_KMH) movingS += dt * 3600.0
                }
            }
            // (a wheel reading above anything the car can do is a fault on the line, not a speed)
            if (kmh > topKmh && kmh < 200f) topKmh = kmh
            lastAt = nowMs
        }
        companion object { const val MOVING_KMH = 1f }
    }
}
