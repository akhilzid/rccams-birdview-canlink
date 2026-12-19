package com.rcc.canlink

/**
 * Day or night, for the home's night look (the owner, 19 Dec 2026: "go ahead with the ... night look"): night while the
 * car's park lamps or headlamps have been on for two seconds (a flash of the headlamps is not night), or while the sun
 * is down where the stereo last had a position. The position is held to the whole degree, in memory only: it is not
 * written to a file or to the log.
 */
class Night {
    private var litSince = 0L
    private var lat: Int? = null; private var lon: Int? = null
    /** Why it is night, for the log: "the lamps", "the sun is down", or "" by day. */
    var why = ""; private set

    fun place(latitude: Double, longitude: Double) { lat = Math.round(latitude).toInt(); lon = Math.round(longitude).toInt() }

    /** `lit`: the park lamps or headlamps are on; `nowMs`: a steady clock; `wallMs`: the time of day. */
    fun isNight(lit: Boolean, nowMs: Long, wallMs: Long): Boolean {
        if (!lit) litSince = 0L else if (litSince == 0L) litSince = nowMs
        val la = lat; val lo = lon
        why = when {
            lit && nowMs - litSince >= LAMPS_MS -> "the lamps"
            la != null && lo != null && sunHeight(la.toDouble(), lo.toDouble(), wallMs) < SUN_DOWN -> "the sun is down"
            else -> ""
        }
        return why.isNotEmpty()
    }

    companion object {
        const val LAMPS_MS = 2000L
        const val SUN_DOWN = -4.0          // degrees: a little after sunset, when it is dark enough to matter
        // What the night look does to the home's colours: each colour's share kept (a little less of the blue; with
        // 0.68 / 0.62 / 0.54 the white figures turned beige on the test device).
        val LOOK = floatArrayOf(0.64f, 0f, 0f, 0f, 0f,   0f, 0.62f, 0f, 0f, 0f,   0f, 0f, 0.58f, 0f, 0f,   0f, 0f, 0f, 1f, 0f)

        /** The sun's height above the horizon in degrees, at a place and a time (the usual short formulas; good to a fraction of a degree). */
        fun sunHeight(lat: Double, lon: Double, timeMs: Long): Double {
            val c = java.util.Calendar.getInstance(java.util.TimeZone.getTimeZone("UTC")).apply { timeInMillis = timeMs }
            val hours = c.get(java.util.Calendar.HOUR_OF_DAY) + c.get(java.util.Calendar.MINUTE) / 60.0 + c.get(java.util.Calendar.SECOND) / 3600.0
            val g = 2 * Math.PI / 365.0 * (c.get(java.util.Calendar.DAY_OF_YEAR) - 1 + (hours - 12) / 24)
            val eq = 229.18 * (0.000075 + 0.001868 * Math.cos(g) - 0.032077 * Math.sin(g) - 0.014615 * Math.cos(2 * g) - 0.040849 * Math.sin(2 * g))
            val decl = 0.006918 - 0.399912 * Math.cos(g) + 0.070257 * Math.sin(g) - 0.006758 * Math.cos(2 * g) + 0.000907 * Math.sin(2 * g) - 0.002697 * Math.cos(3 * g) + 0.00148 * Math.sin(3 * g)
            val sunTime = hours * 60 + eq + 4 * lon                      // minutes, by the sun
            val hourAngle = Math.toRadians(sunTime / 4 - 180)
            val la = Math.toRadians(lat)
            return Math.toDegrees(Math.asin((Math.sin(la) * Math.sin(decl) + Math.cos(la) * Math.cos(decl) * Math.cos(hourAngle)).coerceIn(-1.0, 1.0)))
        }
    }
}
