package com.rcc.canlink

import android.content.Context

/**
 * Today's trip for the home screen's trip card (redesign, 18 Dec 2026): distance from the car's metre counter (176,
 * Car.tripMetres) and energy from the power drawn and taken back (Car.drawnRaw / regenRaw, rough units, see Cluster),
 * summed while CAN Link runs and kept per calendar day across restarts. Fed once a second by LinkService.
 */
class TripToday(ctx: Context) {
    private val prefs = ctx.getSharedPreferences("trip", Context.MODE_PRIVATE)
    private var day = prefs.getString("day", "") ?: ""
    var metres = prefs.getFloat("m", 0f).toDouble(); private set
    var wh = prefs.getFloat("wh", 0f).toDouble(); private set
    private var lastMetres = -1L
    private var lastAt = 0L
    private var savedAt = 0L

    val km get() = metres / 1000.0
    val kwh get() = wh / 1000.0
    /** Wh/km, once there is a kilometre to divide by. */
    val whPerKm get() = if (metres >= 1000.0) wh / km else null

    fun feed(car: Car, nowMs: Long) {
        val today = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US).format(java.util.Date())
        if (today != day) { day = today; metres = 0.0; wh = 0.0; save(nowMs) }
        val m = car.tripMetres
        if (lastMetres >= 0 && m >= lastMetres) metres += (m - lastMetres).toDouble()
        lastMetres = m
        if (lastAt != 0L) {
            val dt = (nowMs - lastAt) / 3_600_000.0                     // hours
            if (dt in 0.0..0.01) wh += Cluster.kw(car) * 1000.0 * dt    // (a gap of more than 36 s is not counted)
        }
        lastAt = nowMs
        if (nowMs - savedAt > 30_000) save(nowMs)
    }

    private fun save(nowMs: Long) { savedAt = nowMs; prefs.edit().putString("day", day).putFloat("m", metres.toFloat()).putFloat("wh", wh.toFloat()).apply() }
}
